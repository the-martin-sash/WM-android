package main

import (
	"fmt"
	"io"
	"net"
	"net/netip"
	"sync"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
)

// socksBind sends the tunnel's UDP through an upstream SOCKS5 proxy (UDP
// ASSOCIATE, RFC 1928 §7), so AmneziaWG can be a later layer of a chain:
// e.g. Xray first, WARP behind it. The upstream must relay UDP (Xray,
// Hysteria 2, another AmneziaWG); Tor and SSH don't.
type socksBind struct {
	upstream string // host:port
	user     string
	pass     string
	// WARP tells devices behind one address apart by these bytes; zeros = not used.
	clientID [3]byte

	mu    sync.Mutex
	ctl   net.Conn     // TCP control connection; the association lives as long as it does
	udp   *net.UDPConn // our side, "connected" to the relay
	relay netip.AddrPort
}

func newSocksBind(upstream, user, pass string) *socksBind {
	return &socksBind{upstream: upstream, user: user, pass: pass}
}

func (b *socksBind) Open(port uint16) ([]conn.ReceiveFunc, uint16, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.ctl != nil {
		return nil, 0, conn.ErrBindAlreadyOpen
	}
	ctl, err := net.DialTimeout("tcp", b.upstream, 10*time.Second)
	if err != nil {
		return nil, 0, fmt.Errorf("upstream proxy: %w", err)
	}
	_ = ctl.SetDeadline(time.Now().Add(10 * time.Second))
	if err := socksGreet(ctl, b.user, b.pass); err != nil {
		ctl.Close()
		return nil, 0, err
	}
	// UDP ASSOCIATE; we don't know our address as the proxy will see it, so 0.0.0.0:0
	if _, err := ctl.Write([]byte{5, cmdUDPAssoc, 0, atypIPv4, 0, 0, 0, 0, 0, 0}); err != nil {
		ctl.Close()
		return nil, 0, err
	}
	h := make([]byte, 3)
	if _, err := io.ReadFull(ctl, h); err != nil {
		ctl.Close()
		return nil, 0, err
	}
	if h[1] != repOK {
		ctl.Close()
		return nil, 0, fmt.Errorf("upstream proxy refused UDP (reply %d)", h[1])
	}
	host, rport, err := readAddr(ctl)
	if err != nil {
		ctl.Close()
		return nil, 0, err
	}
	_ = ctl.SetDeadline(time.Time{})
	relayIP, err := netip.ParseAddr(host)
	if err != nil || relayIP.IsUnspecified() {
		// "0.0.0.0" means: the address we connected to
		ap, perr := netip.ParseAddrPort(ctl.RemoteAddr().String())
		if perr != nil {
			ctl.Close()
			return nil, 0, fmt.Errorf("bad relay address %q", host)
		}
		relayIP = ap.Addr()
	}
	relay := netip.AddrPortFrom(relayIP.Unmap(), rport)
	udp, err := net.DialUDP("udp", nil, net.UDPAddrFromAddrPort(relay))
	if err != nil {
		ctl.Close()
		return nil, 0, err
	}
	b.ctl, b.udp, b.relay = ctl, udp, relay

	// Closing the control connection ends the association: stop receiving then.
	go func() {
		_, _ = io.Copy(io.Discard, ctl)
		_ = udp.Close()
	}()

	buf := make([]byte, 65535)
	recv := func(bufs [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
		for {
			n, err := udp.Read(buf)
			if err != nil {
				return 0, net.ErrClosed
			}
			if n < 4 || buf[2] != 0 { // fragments are not supported
				continue
			}
			r := &byteReader{b: buf[3:n]}
			src, sport, err := readAddr(r)
			if err != nil {
				continue
			}
			ip, err := netip.ParseAddr(src)
			if err != nil {
				continue
			}
			payload := r.rest()
			if len(payload) > len(bufs[0]) {
				continue
			}
			sizes[0] = copy(bufs[0], payload)
			b.unmark(bufs[0][:sizes[0]])
			eps[0] = &lightEndpoint{dst: netip.AddrPortFrom(ip.Unmap(), sport)}
			return 1, nil
		}
	}
	return []conn.ReceiveFunc{recv}, port, nil
}

func (b *socksBind) Send(bufs [][]byte, ep conn.Endpoint) error {
	b.mu.Lock()
	udp := b.udp
	b.mu.Unlock()
	if udp == nil {
		return net.ErrClosed
	}
	e, ok := ep.(*lightEndpoint)
	if !ok {
		return conn.ErrWrongEndpointType
	}
	hdr := appendAddr([]byte{0, 0, 0}, e.dst)
	for _, buf := range bufs {
		pkt := make([]byte, 0, len(hdr)+len(buf))
		pkt = append(pkt, hdr...)
		pkt = append(pkt, buf...)
		b.mark(pkt[len(hdr):])
		if _, err := udp.Write(pkt); err != nil {
			return err
		}
	}
	return nil
}

// mark puts the client id into the reserved bytes of a plain WireGuard packet
// (type 1 to 4, three zeros). They are not covered by the packet's checks.
func (b *socksBind) mark(p []byte) {
	if b.clientID != [3]byte{} && len(p) >= 4 && p[0] >= 1 && p[0] <= 4 && p[1]|p[2]|p[3] == 0 {
		copy(p[1:4], b.clientID[:])
	}
}

// unmark clears them again: WireGuard reads type and reserved bytes as one number.
func (b *socksBind) unmark(p []byte) {
	if b.clientID != [3]byte{} && len(p) >= 4 && p[0] >= 1 && p[0] <= 4 {
		p[1], p[2], p[3] = 0, 0, 0
	}
}

func (b *socksBind) ParseEndpoint(s string) (conn.Endpoint, error) {
	ap, err := netip.ParseAddrPort(s)
	if err != nil {
		return nil, err
	}
	return &lightEndpoint{dst: netip.AddrPortFrom(ap.Addr().Unmap(), ap.Port())}, nil
}

func (b *socksBind) Close() error {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.ctl != nil {
		_ = b.ctl.Close()
		b.ctl = nil
	}
	if b.udp != nil {
		_ = b.udp.Close()
		b.udp = nil
	}
	return nil
}

func (b *socksBind) SetMark(uint32) error { return nil }
func (b *socksBind) BatchSize() int       { return 1 }

// socksGreet does the SOCKS5 method negotiation (and RFC 1929 login).
func socksGreet(c net.Conn, user, pass string) error {
	method := byte(0)
	if user != "" {
		method = 2
	}
	if _, err := c.Write([]byte{5, 1, method}); err != nil {
		return err
	}
	r := make([]byte, 2)
	if _, err := io.ReadFull(c, r); err != nil {
		return err
	}
	if r[0] != 5 || r[1] != method {
		return fmt.Errorf("upstream proxy: unsupported auth method %d", r[1])
	}
	if method == 2 {
		msg := []byte{1, byte(len(user))}
		msg = append(msg, user...)
		msg = append(msg, byte(len(pass)))
		msg = append(msg, pass...)
		if _, err := c.Write(msg); err != nil {
			return err
		}
		if _, err := io.ReadFull(c, r); err != nil {
			return err
		}
		if r[1] != 0 {
			return fmt.Errorf("upstream proxy: login failed")
		}
	}
	return nil
}
