package dnsblock

import (
	"encoding/binary"
	"net"
	"testing"
	"time"
)

func makeDnsQuery(txID uint16, domain string, qtype uint16) []byte {
	pkt := make([]byte, 12)
	binary.BigEndian.PutUint16(pkt[0:2], txID)
	binary.BigEndian.PutUint16(pkt[2:4], 0x0100) // RD=1
	binary.BigEndian.PutUint16(pkt[4:6], 1)      // QDCOUNT=1
	start := 0
	for i := 0; i <= len(domain); i++ {
		if i == len(domain) || domain[i] == '.' {
			label := domain[start:i]
			pkt = append(pkt, byte(len(label)))
			pkt = append(pkt, label...)
			start = i + 1
		}
	}
	pkt = append(pkt, 0)
	tail := make([]byte, 4)
	binary.BigEndian.PutUint16(tail[0:2], qtype)
	binary.BigEndian.PutUint16(tail[2:4], 1) // IN
	return append(pkt, tail...)
}

func TestFilterMatchingAndWhitelist(t *testing.T) {
	f := New()
	f.SetEnabled(true)
	f.SetDomains("doubleclick.net\nadservice.google.com\n")
	f.SetWhitelist("safe.doubleclick.net\n")

	if !f.IsBlocked("googleads.g.doubleclick.net") {
		t.Fatal("expected subdomain of doubleclick.net to be blocked")
	}
	if f.IsBlocked("safe.doubleclick.net") {
		t.Fatal("expected whitelisted domain to be allowed")
	}
	if f.IsBlocked("fast.com") {
		t.Fatal("expected normal domain to be allowed")
	}

	f.SetEnabled(false)
	if f.IsBlocked("adservice.google.com") {
		t.Fatal("expected disabled filter to allow all domains")
	}
}

func TestWrapPacketConnSyntheticBlock(t *testing.T) {
	client, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()

	f := New()
	f.SetEnabled(true)
	f.SetDomains("pagead2.googlesyndication.com")

	wrapped := WrapPacketConn(client, f)
	defer wrapped.Close()

	q := makeDnsQuery(0x1234, "pagead2.googlesyndication.com", 1)
	dst := &net.UDPAddr{IP: net.ParseIP("1.1.1.1"), Port: 53}
	if _, err := wrapped.WriteTo(q, dst); err != nil {
		t.Fatal(err)
	}

	_ = wrapped.SetReadDeadline(time.Now().Add(time.Second))
	buf := make([]byte, 512)
	n, _, err := wrapped.ReadFrom(buf)
	if err != nil {
		t.Fatalf("expected synthetic blocked reply, got error: %v", err)
	}
	if n < 16 {
		t.Fatalf("reply too short: %d", n)
	}
	if got := binary.BigEndian.Uint16(buf[0:2]); got != 0x1234 {
		t.Fatalf("txID mismatch: %x", got)
	}
	if ancount := binary.BigEndian.Uint16(buf[6:8]); ancount != 1 {
		t.Fatalf("expected 1 answer record, got %d", ancount)
	}
	// Last 4 bytes must be 0.0.0.0
	for i := n - 4; i < n; i++ {
		if buf[i] != 0 {
			t.Fatalf("expected 0.0.0.0 answer, got %v", buf[n-4:n])
		}
	}
	if f.BlockedCount() != 1 {
		t.Fatalf("expected blockedCount=1, got %d", f.BlockedCount())
	}
}

func TestCacheAndDeadlineSurvival(t *testing.T) {
	f := New()
	f.SetEnabled(false)

	q := makeDnsQuery(0x2222, "example.com", 1)
	pq, ok := parseQuery(q)
	if !ok {
		t.Fatal("failed to parse query")
	}
	// Synthesize a valid NOERROR A response with TTL=60s
	resp := buildBlockedResponse(q, pq)
	f.putCached(pq.domain, pq.qtype, resp)

	// Hit cache with a different txID
	cached, hit := f.getCached("example.com", 1, 0xABCD)
	if !hit {
		t.Fatal("expected cache hit")
	}
	if got := binary.BigEndian.Uint16(cached[0:2]); got != 0xABCD {
		t.Fatalf("expected rewritten txID 0xABCD, got %x", got)
	}
	if f.CacheHits() != 1 {
		t.Fatalf("expected cacheHits=1, got %d", f.CacheHits())
	}

	// Ensure a ReadFrom deadline timeout does NOT kill subsequent reads!
	wrapped := WrapPacketConnWithFailover(nil, f, nil, false)
	defer wrapped.Close()
	_ = wrapped.SetReadDeadline(time.Now().Add(20 * time.Millisecond))
	buf := make([]byte, 512)
	if _, _, err := wrapped.ReadFrom(buf); err == nil {
		t.Fatal("expected timeout error")
	}
	_ = wrapped.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := wrapped.WriteTo(makeDnsQuery(0x3333, "example.com", 1), &net.UDPAddr{IP: net.ParseIP("1.1.1.1"), Port: 53}); err != nil {
		t.Fatalf("WriteTo after timeout failed: %v", err)
	}
	n, _, err := wrapped.ReadFrom(buf)
	if err != nil || n < 12 {
		t.Fatalf("expected cached response after prior timeout, got n=%d err=%v", n, err)
	}
	if got := binary.BigEndian.Uint16(buf[0:2]); got != 0x3333 {
		t.Fatalf("expected txID 0x3333, got %x", got)
	}
}

func TestWrapPacketConnNilBaseLocalAddrAndLifecycle(t *testing.T) {
	f := New()
	f.SetEnabled(true)
	f.SetDomains("ads.example.net")

	for _, isV6 := range []bool{false, true} {
		pc := WrapPacketConnWithFailover(nil, f, nil, isV6)
		addr := pc.LocalAddr()
		if addr == nil || addr.String() == "" {
			t.Fatalf("isV6=%v: expected non-nil LocalAddr(), got %v", isV6, addr)
		}
		if err := pc.SetDeadline(time.Now().Add(time.Second)); err != nil {
			t.Fatalf("SetDeadline failed: %v", err)
		}
		if err := pc.SetWriteDeadline(time.Now().Add(time.Second)); err != nil {
			t.Fatalf("SetWriteDeadline failed: %v", err)
		}
		q := makeDnsQuery(0x4444, "ads.example.net", 1)
		if _, err := pc.WriteTo(q, &net.UDPAddr{IP: net.ParseIP("1.1.1.1"), Port: 53}); err != nil {
			t.Fatalf("WriteTo failed: %v", err)
		}
		buf := make([]byte, 512)
		n, _, err := pc.ReadFrom(buf)
		if err != nil || n < 12 {
			t.Fatalf("ReadFrom failed: n=%d err=%v", n, err)
		}
		if err := pc.Close(); err != nil {
			t.Fatalf("Close failed: %v", err)
		}
	}
}


