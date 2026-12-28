package dnsblock

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// LogEvent represents one DNS query observed inside the VPN tunnel.
type LogEvent struct {
	Domain    string `json:"domain"`
	QueryType string `json:"queryType"`
	Blocked   bool   `json:"blocked"`
	Timestamp int64  `json:"timestamp"`
}

type ruleset struct {
	blocked   map[string]struct{}
	whitelist map[string]struct{}
}

type cacheEntry struct {
	resp      []byte
	expiresAt time.Time
}

// UpstreamOpener opens a protected, NIC-bound UDP PacketConn for DNS forwarding.
// Returns (conn, networkName, error). Passing skipKey excludes a previously failed network.
type UpstreamOpener func(ctx context.Context, isV6 bool, skipKey string) (net.PacketConn, string, error)

// EventLogger records diagnostic events (timeouts, failovers, cache hits, errors).
type EventLogger func(level, tag, message string)

// Filter is a lock-free, atomic in-tunnel DNS ad/tracker blocker with a TTL-respecting cache.
type Filter struct {
	enabled atomic.Bool
	rules   atomic.Pointer[ruleset]

	blockedCount atomic.Int64
	allowedCount atomic.Int64
	cacheHits    atomic.Int64
	failovers    atomic.Int64
	timeouts     atomic.Int64

	logMu sync.Mutex
	logs  []LogEvent

	cacheMu sync.RWMutex
	cache   map[string]cacheEntry

	// Optional hook invoked by the tunnel to record diagnostic messages.
	OnEvent EventLogger
}

const (
	maxBufferedLogs = 200
	maxCacheEntries = 2048
	minCacheTTL     = 10 * time.Second
	maxCacheTTL     = 15 * time.Minute
	dnsFailoverWait = 1500 * time.Millisecond
)

// Global is the shared filter used by the Android TUN proxy and gomobile API.
var Global = New()

func New() *Filter {
	f := &Filter{
		cache: make(map[string]cacheEntry, 256),
	}
	f.rules.Store(&ruleset{
		blocked:   make(map[string]struct{}),
		whitelist: make(map[string]struct{}),
	})
	return f
}

func (f *Filter) emitEvent(level, tag, msg string) {
	if fn := f.OnEvent; fn != nil {
		fn(level, tag, msg)
	}
}

func (f *Filter) SetEnabled(on bool) { f.enabled.Store(on) }
func (f *Filter) Enabled() bool      { return f.enabled.Load() }

// SetDomains replaces the blocked domain set from newline-separated normalized domains.
func (f *Filter) SetDomains(newlineSeparated string) int {
	next := make(map[string]struct{}, 4096)
	for _, line := range strings.Split(newlineSeparated, "\n") {
		d := normalizeDomain(line)
		if d != "" {
			next[d] = struct{}{}
		}
	}
	cur := f.rules.Load()
	f.rules.Store(&ruleset{blocked: next, whitelist: cur.whitelist})
	f.ClearCache()
	return len(next)
}

// SetWhitelist replaces the user whitelist from newline-separated normalized domains.
func (f *Filter) SetWhitelist(newlineSeparated string) {
	next := make(map[string]struct{}, 64)
	for _, line := range strings.Split(newlineSeparated, "\n") {
		d := normalizeDomain(line)
		if d != "" {
			next[d] = struct{}{}
		}
	}
	cur := f.rules.Load()
	f.rules.Store(&ruleset{blocked: cur.blocked, whitelist: next})
	f.ClearCache()
}

func (f *Filter) ClearCache() {
	f.cacheMu.Lock()
	clear(f.cache)
	f.cacheMu.Unlock()
}

func (f *Filter) getCached(domain string, qtype uint16, txID uint16) ([]byte, bool) {
	key := cacheKey(domain, qtype)
	now := time.Now()
	f.cacheMu.RLock()
	ent, ok := f.cache[key]
	f.cacheMu.RUnlock()
	if !ok {
		return nil, false
	}
	if now.After(ent.expiresAt) {
		f.cacheMu.Lock()
		delete(f.cache, key)
		f.cacheMu.Unlock()
		return nil, false
	}
	if len(ent.resp) < 12 {
		return nil, false
	}
	out := make([]byte, len(ent.resp))
	copy(out, ent.resp)
	binary.BigEndian.PutUint16(out[0:2], txID)
	f.cacheHits.Add(1)
	return out, true
}

func (f *Filter) putCached(domain string, qtype uint16, resp []byte) {
	if len(resp) < 12 {
		return
	}
	rcode := resp[3] & 0x0F
	// Only cache NOERROR (0) and NXDOMAIN (3); skip SERVFAIL/REFUSED/etc.
	if rcode != 0 && rcode != 3 {
		return
	}
	ttl := extractMinTTL(resp)
	if ttl < minCacheTTL {
		if rcode == 3 {
			ttl = 30 * time.Second
		} else {
			return
		}
	}
	if ttl > maxCacheTTL {
		ttl = maxCacheTTL
	}
	stored := make([]byte, len(resp))
	copy(stored, resp)
	key := cacheKey(domain, qtype)
	now := time.Now()

	f.cacheMu.Lock()
	if len(f.cache) >= maxCacheEntries {
		// Evict expired entries first, then a quick sweep so memory stays bounded.
		for k, v := range f.cache {
			if now.After(v.expiresAt) {
				delete(f.cache, k)
			}
		}
		if len(f.cache) >= maxCacheEntries {
			removed := 0
			for k := range f.cache {
				delete(f.cache, k)
				removed++
				if removed >= maxCacheEntries/4 {
					break
				}
			}
		}
	}
	f.cache[key] = cacheEntry{resp: stored, expiresAt: now.Add(ttl)}
	f.cacheMu.Unlock()
}

func cacheKey(domain string, qtype uint16) string {
	return domain + "|" + qtypeString(qtype)
}

func extractMinTTL(msg []byte) time.Duration {
	if len(msg) < 12 {
		return 0
	}
	qd := int(binary.BigEndian.Uint16(msg[4:6]))
	an := int(binary.BigEndian.Uint16(msg[6:8]))
	ns := int(binary.BigEndian.Uint16(msg[8:10]))
	if an == 0 && ns == 0 {
		return 0
	}
	off := 12
	for i := 0; i < qd; i++ {
		next, ok := skipName(msg, off)
		if !ok || next+4 > len(msg) {
			return 0
		}
		off = next + 4
	}
	found := false
	var minSec uint32
	records := an
	if records == 0 {
		records = ns
	}
	for i := 0; i < records; i++ {
		next, ok := skipName(msg, off)
		if !ok || next+10 > len(msg) {
			break
		}
		ttl := binary.BigEndian.Uint32(msg[next+4 : next+8])
		rdlen := int(binary.BigEndian.Uint16(msg[next+8 : next+10]))
		off = next + 10 + rdlen
		if off > len(msg) {
			break
		}
		if !found || ttl < minSec {
			minSec = ttl
			found = true
		}
	}
	if !found {
		return 0
	}
	return time.Duration(minSec) * time.Second
}

func skipName(msg []byte, off int) (int, bool) {
	for steps := 0; steps < 64 && off < len(msg); steps++ {
		l := int(msg[off])
		if l == 0 {
			return off + 1, true
		}
		if l&0xC0 == 0xC0 {
			if off+1 >= len(msg) {
				return 0, false
			}
			return off + 2, true
		}
		off += 1 + l
	}
	return 0, false
}

// IsBlocked returns true when adblocking is enabled and domain (or any parent suffix) matches
// the blocklist without being overridden by the whitelist.
func (f *Filter) IsBlocked(rawDomain string) bool {
	if !f.enabled.Load() {
		return false
	}
	domain := normalizeDomain(rawDomain)
	if domain == "" {
		return false
	}
	r := f.rules.Load()
	if r == nil || len(r.blocked) == 0 {
		return false
	}
	candidate := domain
	for candidate != "" {
		if _, ok := r.whitelist[candidate]; ok {
			return false
		}
		if _, ok := r.blocked[candidate]; ok {
			return true
		}
		dot := strings.IndexByte(candidate, '.')
		if dot < 0 || dot == len(candidate)-1 {
			break
		}
		candidate = candidate[dot+1:]
	}
	return false
}

func (f *Filter) BlockedCount() int64   { return f.blockedCount.Load() }
func (f *Filter) AllowedCount() int64   { return f.allowedCount.Load() }
func (f *Filter) CacheHits() int64      { return f.cacheHits.Load() }
func (f *Filter) FailoverCount() int64  { return f.failovers.Load() }
func (f *Filter) TimeoutCount() int64   { return f.timeouts.Load() }

func (f *Filter) ResetCounters() {
	f.blockedCount.Store(0)
	f.allowedCount.Store(0)
	f.cacheHits.Store(0)
	f.failovers.Store(0)
	f.timeouts.Store(0)
}

func (f *Filter) record(domain string, qtype uint16, blocked bool) {
	if blocked {
		f.blockedCount.Add(1)
	} else {
		f.allowedCount.Add(1)
	}
	ev := LogEvent{
		Domain:    domain,
		QueryType: qtypeString(qtype),
		Blocked:   blocked,
		Timestamp: time.Now().UnixMilli(),
	}
	f.logMu.Lock()
	if len(f.logs) >= maxBufferedLogs {
		copy(f.logs, f.logs[1:])
		f.logs[len(f.logs)-1] = ev
	} else {
		f.logs = append(f.logs, ev)
	}
	f.logMu.Unlock()
}

// DrainLogsJSON returns buffered DNS query events as a JSON array and clears the buffer.
func (f *Filter) DrainLogsJSON() string {
	f.logMu.Lock()
	if len(f.logs) == 0 {
		f.logMu.Unlock()
		return "[]"
	}
	batch := f.logs
	f.logs = nil
	f.logMu.Unlock()
	b, _ := json.Marshal(batch)
	return string(b)
}

func normalizeDomain(raw string) string {
	d := strings.TrimSpace(strings.ToLower(raw))
	d = strings.TrimSuffix(d, ".")
	if d == "" || len(d) > 253 || d == "localhost" || !strings.ContainsRune(d, '.') {
		return ""
	}
	return d
}

func qtypeString(qtype uint16) string {
	switch qtype {
	case 1:
		return "A"
	case 28:
		return "AAAA"
	case 5:
		return "CNAME"
	case 12:
		return "PTR"
	case 15:
		return "MX"
	case 16:
		return "TXT"
	case 33:
		return "SRV"
	case 65:
		return "HTTPS"
	default:
		return "OTHER"
	}
}

type parsedQuery struct {
	txID        uint16
	domain      string
	qtype       uint16
	questionEnd int
}

func parseQuery(pkt []byte) (parsedQuery, bool) {
	if len(pkt) < 12 {
		return parsedQuery{}, false
	}
	if pkt[2]&0x80 != 0 {
		return parsedQuery{}, false
	}
	txID := binary.BigEndian.Uint16(pkt[0:2])
	pos := 12
	var sb strings.Builder
	sb.Grow(32)
	for pos < len(pkt) {
		l := int(pkt[pos])
		if l == 0 {
			pos++
			break
		}
		if l&0xC0 != 0 {
			return parsedQuery{}, false
		}
		pos++
		if pos+l > len(pkt) {
			return parsedQuery{}, false
		}
		if sb.Len() > 0 {
			sb.WriteByte('.')
		}
		sb.Write(pkt[pos : pos+l])
		pos += l
	}
	if sb.Len() == 0 || pos+4 > len(pkt) {
		return parsedQuery{}, false
	}
	qtype := binary.BigEndian.Uint16(pkt[pos : pos+2])
	return parsedQuery{
		txID:        txID,
		domain:      strings.ToLower(sb.String()),
		qtype:       qtype,
		questionEnd: pos + 4,
	}, true
}

func buildBlockedResponse(query []byte, pq parsedQuery) []byte {
	qsec := query[12:pq.questionEnd]
	isA := pq.qtype == 1
	isAAAA := pq.qtype == 28
	includeAnswer := isA || isAAAA
	answerLen := 0
	if includeAnswer {
		if isA {
			answerLen = 12 + 4
		} else {
			answerLen = 12 + 16
		}
	}
	out := make([]byte, 12+len(qsec)+answerLen)
	binary.BigEndian.PutUint16(out[0:2], pq.txID)
	binary.BigEndian.PutUint16(out[2:4], 0x8180) // QR=1, RD=1, RA=1, NOERROR
	binary.BigEndian.PutUint16(out[4:6], 1)      // QDCOUNT
	if includeAnswer {
		binary.BigEndian.PutUint16(out[6:8], 1) // ANCOUNT
	}
	copy(out[12:], qsec)
	if includeAnswer {
		off := 12 + len(qsec)
		binary.BigEndian.PutUint16(out[off:off+2], 0xC00C) // pointer to QNAME
		binary.BigEndian.PutUint16(out[off+2:off+4], pq.qtype)
		binary.BigEndian.PutUint16(out[off+4:off+6], 1)  // IN
		binary.BigEndian.PutUint32(out[off+6:off+10], 60) // TTL 60s
		if isA {
			binary.BigEndian.PutUint16(out[off+10:off+12], 4)
		} else {
			binary.BigEndian.PutUint16(out[off+10:off+12], 16)
		}
	}
	return out
}

type readPacket struct {
	data []byte
	addr net.Addr
	err  error
}

// PacketConn wraps a UDP port-53 PacketConn with:
// 1. Instant AdBlock response (0.0.0.0 / ::) when enabled.
// 2. TTL-respecting in-memory DNS cache.
// 3. Per-query resilient upstream forwarding with instant failover (>1.5s timeout)
//    so a single deadline expiration NEVER kills the DNS socket!
type PacketConn struct {
	net.PacketConn
	filter *Filter
	opener UpstreamOpener
	isV6   bool

	ctx       context.Context
	cancel    context.CancelFunc
	respCh    chan readPacket
	done      chan struct{}
	deadline  atomic.Int64 // unix nanos, 0 = none
	closed    atomic.Bool
	closeOnce sync.Once
	wg        sync.WaitGroup
}

// LocalAddr prevents nil-pointer dereference crashes in tun2socks when PacketConn wraps a nil base.
func (c *PacketConn) LocalAddr() net.Addr {
	if c.PacketConn != nil {
		if addr := c.PacketConn.LocalAddr(); addr != nil {
			return addr
		}
	}
	if c.isV6 {
		return &net.UDPAddr{IP: net.IPv6loopback, Port: 53}
	}
	return &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 53}
}

func WrapPacketConn(base net.PacketConn, filter *Filter) net.PacketConn {
	return WrapPacketConnWithFailover(base, filter, nil, false)
}

func WrapPacketConnWithFailover(base net.PacketConn, filter *Filter, opener UpstreamOpener, isV6 bool) net.PacketConn {
	if filter == nil {
		return base
	}
	ctx, cancel := context.WithCancel(context.Background())
	return &PacketConn{
		PacketConn: base,
		filter:     filter,
		opener:     opener,
		isV6:       isV6,
		ctx:        ctx,
		cancel:     cancel,
		respCh:     make(chan readPacket, 32),
		done:       make(chan struct{}),
	}
}

func (c *PacketConn) enqueue(rp readPacket) {
	if c.closed.Load() {
		return
	}
	select {
	case c.respCh <- rp:
	case <-c.done:
	default:
	}
}

func (c *PacketConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	if c.closed.Load() {
		return 0, net.ErrClosed
	}
	pq, ok := parseQuery(p)
	if ok && c.filter.Enabled() && c.filter.IsBlocked(pq.domain) {
		c.filter.record(pq.domain, pq.qtype, true)
		c.enqueue(readPacket{data: buildBlockedResponse(p, pq), addr: addr})
		return len(p), nil
	}
	if ok {
		if cached, hit := c.filter.getCached(pq.domain, pq.qtype, pq.txID); hit {
			c.filter.record(pq.domain, pq.qtype, false)
			c.enqueue(readPacket{data: cached, addr: addr})
			return len(p), nil
		}
		c.filter.record(pq.domain, pq.qtype, false)
	}

	// Copy packet payload so each async DNS exchange owns its own buffer cleanly.
	query := make([]byte, len(p))
	copy(query, p)

	c.wg.Add(1)
	go func() {
		defer c.wg.Done()
		defer func() {
			if r := recover(); r != nil {
				c.filter.emitEvent("ERROR", "DNS", fmt.Sprintf("recovered panic: %v", r))
			}
		}()
		c.resolveWithFailover(query, pq, ok, addr)
	}()
	return len(p), nil
}

func (c *PacketConn) resolveWithFailover(query []byte, pq parsedQuery, parsed bool, addr net.Addr) {
	// Attempt 1: send on the primary bound PacketConn when opener is nil, or open healthiest link.
	if c.opener == nil {
		if c.PacketConn == nil {
			return
		}
		resp, err := exchangeSingle(c.PacketConn, query, addr, dnsFailoverWait)
		if err == nil {
			if parsed {
				c.filter.putCached(pq.domain, pq.qtype, resp)
			}
			c.enqueue(readPacket{data: resp, addr: addr})
		}
		return
	}

	var firstKey string
	parentCtx := c.ctx
	if parentCtx == nil {
		parentCtx = context.Background()
	}
	ctx, cancel := context.WithTimeout(parentCtx, 2*dnsFailoverWait+500*time.Millisecond)
	defer cancel()

	// Primary try (healthiest / lowest-latency network)
	pc1, name1, err := c.opener(ctx, c.isV6, "")
	if err == nil {
		firstKey = name1
		resp, qerr := exchangeSingle(pc1, query, addr, dnsFailoverWait)
		pc1.Close()
		if qerr == nil {
			if parsed {
				c.filter.putCached(pq.domain, pq.qtype, resp)
			}
			c.enqueue(readPacket{data: resp, addr: addr})
			return
		}
		if errors.Is(qerr, context.DeadlineExceeded) || isTimeout(qerr) {
			c.filter.timeouts.Add(1)
			c.filter.emitEvent("WARN", "DNS", "Timeout on "+name1+" for "+pq.domain+" — failing over")
		}
	}

	if ctx.Err() != nil {
		return
	}

	// Failover try (secondary healthy network, or alternate DNS server 1.1.1.1/8.8.8.8 on same link)
	pc2, name2, err2 := c.opener(ctx, c.isV6, firstKey)
	if err2 != nil {
		// Retry on primary with public fallback DNS if no secondary network is up.
		pc2, name2, err2 = c.opener(ctx, c.isV6, "")
	}
	if err2 != nil {
		c.filter.emitEvent("ERROR", "DNS", "No upstream for "+pq.domain)
		return
	}
	defer pc2.Close()

	fallbackAddr := addr
	if name2 == firstKey {
		fallbackAddr = alternateDNS(addr, c.isV6)
	}
	resp, qerr := exchangeSingle(pc2, query, fallbackAddr, dnsFailoverWait)
	if qerr != nil && name2 != firstKey && ctx.Err() == nil {
		// Secondary network might block the original DNS IP; try alternate public resolver quickly.
		altAddr := alternateDNS(addr, c.isV6)
		resp, qerr = exchangeSingle(pc2, query, altAddr, dnsFailoverWait)
	}
	if qerr != nil {
		if isTimeout(qerr) {
			c.filter.timeouts.Add(1)
		}
		c.filter.emitEvent("ERROR", "DNS", "Failover failed on "+name2+" for "+pq.domain)
		return
	}
	c.filter.failovers.Add(1)
	if name2 != firstKey && firstKey != "" {
		c.filter.emitEvent("INFO", "DNS", "Recovered "+pq.domain+" via "+name2)
	}
	if parsed {
		c.filter.putCached(pq.domain, pq.qtype, resp)
	}
	c.enqueue(readPacket{data: resp, addr: addr})
}

func alternateDNS(orig net.Addr, isV6 bool) net.Addr {
	if isV6 {
		if ua, ok := orig.(*net.UDPAddr); ok && ua.IP.String() == "2606:4700:4700::1111" {
			return &net.UDPAddr{IP: net.ParseIP("2001:4860:4860::8888"), Port: 53}
		}
		return &net.UDPAddr{IP: net.ParseIP("2606:4700:4700::1111"), Port: 53}
	}
	if ua, ok := orig.(*net.UDPAddr); ok && ua.IP.String() == "1.1.1.1" {
		return &net.UDPAddr{IP: net.ParseIP("8.8.8.8"), Port: 53}
	}
	return &net.UDPAddr{IP: net.ParseIP("1.1.1.1"), Port: 53}
}

func exchangeSingle(pc net.PacketConn, query []byte, addr net.Addr, timeout time.Duration) ([]byte, error) {
	_ = pc.SetDeadline(time.Now().Add(timeout))
	if _, err := pc.WriteTo(query, addr); err != nil {
		return nil, err
	}
	buf := make([]byte, 2048)
	n, _, err := pc.ReadFrom(buf)
	if err != nil {
		return nil, err
	}
	return buf[:n], nil
}

func isTimeout(err error) bool {
	var ne net.Error
	return errors.As(err, &ne) && ne.Timeout()
}

func (c *PacketConn) SetDeadline(t time.Time) error {
	c.SetReadDeadline(t)
	return nil
}

func (c *PacketConn) SetReadDeadline(t time.Time) error {
	if t.IsZero() {
		c.deadline.Store(0)
	} else {
		c.deadline.Store(t.UnixNano())
	}
	return nil
}

func (c *PacketConn) SetWriteDeadline(t time.Time) error { return nil }

func (c *PacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	if c.closed.Load() {
		return 0, nil, net.ErrClosed
	}
	dl := c.deadline.Load()
	if dl == 0 {
		select {
		case rp := <-c.respCh:
			if rp.err != nil {
				return 0, nil, rp.err
			}
			return copy(p, rp.data), rp.addr, nil
		case <-c.done:
			return 0, nil, net.ErrClosed
		}
	}
	rem := time.Until(time.Unix(0, dl))
	if rem <= 0 {
		return 0, nil, timeoutErr{}
	}
	timer := time.NewTimer(rem)
	defer timer.Stop()
	select {
	case rp := <-c.respCh:
		if rp.err != nil {
			return 0, nil, rp.err
		}
		return copy(p, rp.data), rp.addr, nil
	case <-timer.C:
		return 0, nil, timeoutErr{}
	case <-c.done:
		return 0, nil, net.ErrClosed
	}
}

func (c *PacketConn) Close() error {
	c.closeOnce.Do(func() {
		c.closed.Store(true)
		if c.cancel != nil {
			c.cancel()
		}
		close(c.done)
	})
	if c.PacketConn != nil {
		return c.PacketConn.Close()
	}
	return nil
}

type timeoutErr struct{}

func (timeoutErr) Error() string   { return "i/o timeout" }
func (timeoutErr) Timeout() bool   { return true }
func (timeoutErr) Temporary() bool { return true }
