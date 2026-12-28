package dnsblock

import (
	"encoding/binary"
	"encoding/json"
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

// Filter is a lock-free, atomic in-tunnel DNS ad/tracker blocker.
type Filter struct {
	enabled atomic.Bool
	rules   atomic.Pointer[ruleset]

	blockedCount atomic.Int64
	allowedCount atomic.Int64

	logMu sync.Mutex
	logs  []LogEvent
}

const maxBufferedLogs = 200

// Global is the shared filter used by the Android TUN proxy and gomobile API.
var Global = New()

func New() *Filter {
	f := &Filter{}
	f.rules.Store(&ruleset{
		blocked:   make(map[string]struct{}),
		whitelist: make(map[string]struct{}),
	})
	return f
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

func (f *Filter) BlockedCount() int64 { return f.blockedCount.Load() }
func (f *Filter) AllowedCount() int64 { return f.allowedCount.Load() }

func (f *Filter) ResetCounters() {
	f.blockedCount.Store(0)
	f.allowedCount.Store(0)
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

// PacketConn wraps a UDP port-53 PacketConn in a completely race-free way to answer blocked
// ad/tracker queries instantaneously while forwarding allowed queries unaltered.
type PacketConn struct {
	net.PacketConn
	filter    *Filter
	synCh     chan readPacket
	realCh    chan readPacket
	done      chan struct{}
	startOnce sync.Once
	closeOnce sync.Once
}

func WrapPacketConn(base net.PacketConn, filter *Filter) net.PacketConn {
	if filter == nil {
		return base
	}
	return &PacketConn{
		PacketConn: base,
		filter:     filter,
		synCh:      make(chan readPacket, 16),
		realCh:     make(chan readPacket, 16),
		done:       make(chan struct{}),
	}
}

func (c *PacketConn) ensureReader() {
	c.startOnce.Do(func() {
		go func() {
			for {
				buf := make([]byte, 2048)
				n, addr, err := c.PacketConn.ReadFrom(buf)
				if err != nil {
					select {
					case c.realCh <- readPacket{err: err}:
					case <-c.done:
					}
					return
				}
				select {
				case c.realCh <- readPacket{data: buf[:n], addr: addr}:
				case <-c.done:
					return
				}
			}
		}()
	})
}

func (c *PacketConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	if c.filter.Enabled() {
		if pq, ok := parseQuery(p); ok {
			if c.filter.IsBlocked(pq.domain) {
				c.filter.record(pq.domain, pq.qtype, true)
				resp := buildBlockedResponse(p, pq)
				select {
				case c.synCh <- readPacket{data: resp, addr: addr}:
				default:
				}
				return len(p), nil
			}
			c.filter.record(pq.domain, pq.qtype, false)
		}
	}
	return c.PacketConn.WriteTo(p, addr)
}

func (c *PacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	c.ensureReader()
	select {
	case sr := <-c.synCh:
		return copy(p, sr.data), sr.addr, nil
	default:
	}
	select {
	case sr := <-c.synCh:
		return copy(p, sr.data), sr.addr, nil
	case rr := <-c.realCh:
		if rr.err != nil {
			return 0, nil, rr.err
		}
		return copy(p, rr.data), rr.addr, nil
	case <-c.done:
		return 0, nil, net.ErrClosed
	}
}

func (c *PacketConn) Close() error {
	c.closeOnce.Do(func() { close(c.done) })
	return c.PacketConn.Close()
}
