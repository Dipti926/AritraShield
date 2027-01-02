// Package tun terminates the VpnService's TUN in a userland TCP/IP stack (gVisor via tun2socks)
// and re-dials every flow through the Balancer. Unlike upstream, Android creates the adapter and
// its routes (VpnService.Builder); this side only receives the file descriptor.
package tun

import (
	"context"
	"fmt"
	"net"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip/stack"

	"github.com/xjasonlyu/tun2socks/v2/core"
	"github.com/xjasonlyu/tun2socks/v2/core/device"
	"github.com/xjasonlyu/tun2socks/v2/core/device/fdbased"
	"github.com/xjasonlyu/tun2socks/v2/core/option"
	tlog "github.com/xjasonlyu/tun2socks/v2/log"
	M "github.com/xjasonlyu/tun2socks/v2/metadata"
	"github.com/xjasonlyu/tun2socks/v2/proxy/reject"
	"github.com/xjasonlyu/tun2socks/v2/tunnel"

	"netmerge-android/internal/dnsblock"
	"netmerge-android/internal/engine"
	"netmerge-android/internal/nics"
)

// udpSessionTimeout ends idle UDP sessions sooner than tun2socks' 60s (matches upstream net-merge),
// freeing each idle session's socket, 2 goroutines, and two 64 KB relay buffers.
const udpSessionTimeout = 30 * time.Second

var blockQUIC atomic.Bool

// SetBlockQUIC optionally drops UDP:443 (QUIC/HTTP3) to force clean TCP/HTTP2 fallback.
func SetBlockQUIC(on bool) {
	blockQUIC.Store(on)
	if on {
		engine.RecordEvent("INFO", "QUIC", "UDP:443 blocked — forcing TCP/HTTP2 fallback")
	} else {
		engine.RecordEvent("INFO", "QUIC", "UDP:443 enabled (QUIC/HTTP3 active)")
	}
}

type tunProxy struct{ b *engine.Balancer }

// OwnerFunc, when set, tells which app owns a TCP flow (its uid), or a negative number if unknown.
// Android implements it with ConnectivityManager.getConnectionOwnerUid. Set it before Start.
var OwnerFunc func(proto int, srcIP string, srcPort int, dstIP string, dstPort int) int

// ownerUID is the app that owns the flow, or -1 if that is unknown.
func ownerUID(proto int, m *M.Metadata, dst string) int {
	if own := OwnerFunc; own != nil {
		return own(proto, m.SrcIP.Unmap().String(), int(m.SrcPort), dst, int(m.DstPort))
	}
	return -1
}

// group names the owning app, or nothing if that is unknown.
func group(uid int) string {
	if uid >= 0 {
		return "app:" + strconv.Itoa(uid)
	}
	return ""
}

func (p tunProxy) DialContext(ctx context.Context, m *M.Metadata) (conn net.Conn, err error) {
	defer func() {
		if r := recover(); r != nil {
			msg := fmt.Sprintf("recovered TCP panic: %v", r)
			engine.RecordEvent("ERROR", "TUN", msg)
			conn, err = nil, fmt.Errorf("%s", msg)
		}
	}()
	dst := m.DstIP.Unmap().String()
	// Android's "automatic" Private DNS would move the tunnel's own resolvers to DNS-over-TLS,
	// where ads can't be filtered. Refusing it makes Android stay on plain DNS.
	if m.DstPort == 853 && dnsblock.Global.Enabled() && tunnelResolvers[dst] {
		return nil, errRefused
	}
	uid := ownerUID(6, m, dst)
	links := allowedLinks(uid)
	if links == 0 {
		return nil, errBlocked
	}
	// A device on one of the networks' own subnets (camera, router page, NAS) is only reachable
	// there, so it skips balancing, and works even when that network has no internet.
	if idx := nics.Local(m.DstIP.Unmap()); idx != 0 {
		d := net.Dialer{Control: nics.ForceEgress(idx, m.DstIP.Unmap().Is6()), Timeout: p.b.ConnectTimeout}
		conn, err := d.DialContext(ctx, "tcp", net.JoinHostPort(dst, strconv.Itoa(int(m.DstPort))))
		if err != nil {
			return nil, err
		}
		return &keepReading{Conn: conn}, nil
	}
	conn, err = p.b.DialPinnedGroup(engine.WithLinks(ctx, links), dst, int(m.DstPort), group(uid))
	if err != nil {
		return nil, err
	}
	return &keepReading{Conn: conn}, nil
}

func (p tunProxy) DialUDP(m *M.Metadata) (pc net.PacketConn, err error) {
	defer func() {
		if r := recover(); r != nil {
			msg := fmt.Sprintf("recovered UDP panic: %v", r)
			engine.RecordEvent("ERROR", "TUN", msg)
			pc, err = nil, fmt.Errorf("%s", msg)
		}
	}()
	d := m.DstIP.Unmap()
	// Looking up the owner costs a call into Android, so only do it when the answer matters.
	uid := -1
	if hasRules() || m.DstPort == 443 {
		uid = ownerUID(17, m, d.String())
	}
	links := allowedLinks(uid)
	if links == 0 {
		return nil, errBlocked
	}
	ctx := engine.WithLinks(context.Background(), links)
	f := engine.Fam4
	if d.Is6() {
		f = engine.Fam6
	}
	if idx := nics.Local(d); idx != 0 {
		network := "udp4"
		if d.Is6() {
			network = "udp6"
		}
		lc := net.ListenConfig{Control: nics.ForceEgress(idx, d.Is6())}
		return lc.ListenPacket(context.Background(), network, ":0")
	}
	// Optional QUIC (UDP:443) drop so YouTube/Chrome fall back cleanly to TCP/HTTP2 if unstable.
	if m.DstPort == 443 && blockQUIC.Load() {
		return nil, net.ErrClosed
	}
	// Always route plain DNS (UDP:53) through the resilient cache + 1.5s dual-network failover wrapper
	// (AdBlock activates inside only when enabled; DoT TCP:853 passes through untouched).
	if m.DstPort == 53 {
		isV6 := d.Is6()
		return dnsblock.WrapPacketConnWithFailover(nil, dnsblock.Global, p.b.OpenDNSUpstream, isV6), nil
	}
	// UDP to port 443 is QUIC, where one socket can carry a whole download. It has to count in the
	// balancing like a TCP connection, or such downloads pile onto one network by chance.
	if m.DstPort == 443 {
		return p.b.ListenUDPFlow(ctx, f, group(uid), d.String())
	}
	return p.b.ListenUDP(ctx, f)
}

// Tun owns the stack built on the VPN's file descriptor.
type Tun struct {
	mu  sync.Mutex
	dev device.Device
	stk *stack.Stack
}

// Start takes ownership of fd (it is closed by Stop).
func (t *Tun) Start(b *engine.Balancer, fd, mtu int) error {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.teardown()
	if lvl, e := tlog.ParseLevel("error"); e == nil {
		tlog.SetLogger(tlog.Must(tlog.NewLeveled(lvl)))
	}
	tunnel.T().SetUDPTimeout(udpSessionTimeout)
	dev, err := fdbased.Open(strconv.Itoa(fd), uint32(mtu), 0)
	if err != nil {
		return err
	}
	stk, err := core.CreateStack(&core.Config{
		LinkEndpoint:     dev,
		TransportHandler: tunnel.T(),
		Options:          []option.Option{option.WithTCPModerateReceiveBuffer(true)},
	})
	if err != nil {
		dev.Close()
		return err
	}
	installForwarders(stk, b.V6Allowed)
	tunnel.T().SetProxy(tunProxy{b})
	t.dev, t.stk = dev, stk
	return nil
}

func (t *Tun) Stop() {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.teardown()
}

func (t *Tun) teardown() {
	tunnel.T().SetProxy(&reject.Reject{})
	if t.dev != nil {
		t.dev.Close()
	}
	if t.stk != nil {
		done := make(chan struct{})
		go func() { t.stk.Close(); t.stk.Wait(); close(done) }()
		select {
		case <-done:
		case <-time.After(5 * time.Second):
		}
	}
	t.dev, t.stk = nil, nil
}
