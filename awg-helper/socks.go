package main

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/tun/netstack"
)

// socksServer is a small SOCKS5 server (RFC 1928/1929): CONNECT and
// UDP ASSOCIATE, both carried through the tunnel's network stack.
type socksServer struct {
	tnet     dialer
	username string
	password string
}

// dialer is where the SOCKS server sends traffic: the tunnel's network
// stack (*netstack.Net) or, in tests, the host network.
type dialer interface {
	DialContext(ctx context.Context, network, address string) (net.Conn, error)
	DialUDPAddrPort(laddr, raddr netip.AddrPort) (net.Conn, error)
	LookupContextHost(ctx context.Context, host string) ([]string, error)
}

// netstackDialer adapts *netstack.Net (its UDP dial returns a concrete type).
type netstackDialer struct{ n *netstack.Net }

func (d netstackDialer) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	return d.n.DialContext(ctx, network, address)
}
func (d netstackDialer) DialUDPAddrPort(laddr, raddr netip.AddrPort) (net.Conn, error) {
	c, err := d.n.DialUDPAddrPort(laddr, raddr)
	if err != nil {
		return nil, err
	}
	return c, nil
}
func (d netstackDialer) LookupContextHost(ctx context.Context, host string) ([]string, error) {
	return d.n.LookupContextHost(ctx, host)
}

const (
	socksVer       = 5
	cmdConnect     = 1
	cmdUDPAssoc    = 3
	atypIPv4       = 1
	atypDomain     = 3
	atypIPv6       = 4
	repOK          = 0
	repFail        = 1
	repNetUnreach  = 3
	repHostUnreach = 4
	repRefused     = 5
	repCmdNotSupp  = 7
	repAtypNotSupp = 8
	dialTimeout    = 15 * time.Second
	udpIdle        = 2 * time.Minute
)

func (s *socksServer) serve(ln net.Listener) {
	for {
		c, err := ln.Accept()
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return
			}
			time.Sleep(50 * time.Millisecond)
			continue
		}
		go s.handle(c)
	}
}

func (s *socksServer) handle(c net.Conn) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(30 * time.Second))
	if err := s.negotiate(c); err != nil {
		return
	}
	hdr := make([]byte, 3)
	if _, err := io.ReadFull(c, hdr); err != nil || hdr[0] != socksVer {
		return
	}
	host, port, err := readAddr(c)
	if err != nil {
		writeReply(c, repAtypNotSupp, nil)
		return
	}
	switch hdr[1] {
	case cmdConnect:
		s.connect(c, host, port)
	case cmdUDPAssoc:
		s.udpAssociate(c)
	default:
		writeReply(c, repCmdNotSupp, nil)
	}
}

func (s *socksServer) negotiate(c net.Conn) error {
	h := make([]byte, 2)
	if _, err := io.ReadFull(c, h); err != nil {
		return err
	}
	if h[0] != socksVer {
		return fmt.Errorf("not socks5")
	}
	methods := make([]byte, int(h[1]))
	if _, err := io.ReadFull(c, methods); err != nil {
		return err
	}
	want := byte(0x00)
	if s.username != "" {
		want = 0x02
	}
	offered := false
	for _, m := range methods {
		if m == want {
			offered = true
		}
	}
	if !offered {
		_, _ = c.Write([]byte{socksVer, 0xff})
		return fmt.Errorf("no acceptable method")
	}
	if _, err := c.Write([]byte{socksVer, want}); err != nil {
		return err
	}
	if want != 0x02 {
		return nil
	}
	// RFC 1929
	v := make([]byte, 2)
	if _, err := io.ReadFull(c, v); err != nil {
		return err
	}
	user := make([]byte, int(v[1]))
	if _, err := io.ReadFull(c, user); err != nil {
		return err
	}
	pl := make([]byte, 1)
	if _, err := io.ReadFull(c, pl); err != nil {
		return err
	}
	pass := make([]byte, int(pl[0]))
	if _, err := io.ReadFull(c, pass); err != nil {
		return err
	}
	if string(user) != s.username || string(pass) != s.password {
		_, _ = c.Write([]byte{1, 1})
		return fmt.Errorf("bad credentials")
	}
	_, err := c.Write([]byte{1, 0})
	return err
}

// readAddr reads ATYP, address and port. Domain names are returned as is.
func readAddr(r io.Reader) (string, uint16, error) {
	t := make([]byte, 1)
	if _, err := io.ReadFull(r, t); err != nil {
		return "", 0, err
	}
	var host string
	switch t[0] {
	case atypIPv4:
		b := make([]byte, 4)
		if _, err := io.ReadFull(r, b); err != nil {
			return "", 0, err
		}
		host = netip.AddrFrom4([4]byte(b)).String()
	case atypIPv6:
		b := make([]byte, 16)
		if _, err := io.ReadFull(r, b); err != nil {
			return "", 0, err
		}
		host = netip.AddrFrom16([16]byte(b)).String()
	case atypDomain:
		l := make([]byte, 1)
		if _, err := io.ReadFull(r, l); err != nil {
			return "", 0, err
		}
		b := make([]byte, int(l[0]))
		if _, err := io.ReadFull(r, b); err != nil {
			return "", 0, err
		}
		host = string(b)
	default:
		return "", 0, fmt.Errorf("bad atyp %d", t[0])
	}
	p := make([]byte, 2)
	if _, err := io.ReadFull(r, p); err != nil {
		return "", 0, err
	}
	return host, binary.BigEndian.Uint16(p), nil
}

func appendAddr(b []byte, ap netip.AddrPort) []byte {
	a := ap.Addr().Unmap()
	if a.Is4() {
		b = append(b, atypIPv4)
		v := a.As4()
		b = append(b, v[:]...)
	} else {
		b = append(b, atypIPv6)
		v := a.As16()
		b = append(b, v[:]...)
	}
	return binary.BigEndian.AppendUint16(b, ap.Port())
}

func writeReply(c net.Conn, rep byte, bound *netip.AddrPort) {
	b := []byte{socksVer, rep, 0}
	if bound != nil {
		b = appendAddr(b, *bound)
	} else {
		b = append(b, atypIPv4, 0, 0, 0, 0, 0, 0)
	}
	_, _ = c.Write(b)
}

func dialError(err error) byte {
	msg := err.Error()
	switch {
	case containsAny(msg, "refused"):
		return repRefused
	case containsAny(msg, "no route", "unreachable"):
		return repNetUnreach
	case containsAny(msg, "timeout", "timed out", "no such host", "lookup"):
		return repHostUnreach
	default:
		return repFail
	}
}

func containsAny(s string, subs ...string) bool {
	for _, x := range subs {
		if strings.Contains(s, x) {
			return true
		}
	}
	return false
}

func (s *socksServer) connect(c net.Conn, host string, port uint16) {
	ctx, cancel := context.WithTimeout(context.Background(), dialTimeout)
	defer cancel()
	target := net.JoinHostPort(host, strconv.Itoa(int(port)))
	remote, err := s.tnet.DialContext(ctx, "tcp", target)
	if err != nil {
		writeReply(c, dialError(err), nil)
		return
	}
	defer remote.Close()
	_ = c.SetDeadline(time.Time{})
	writeReply(c, repOK, nil)

	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		_, _ = io.Copy(remote, c)
		closeWrite(remote)
	}()
	go func() {
		defer wg.Done()
		_, _ = io.Copy(c, remote)
		closeWrite(c)
	}()
	wg.Wait()
}

func closeWrite(c net.Conn) {
	if cw, ok := c.(interface{ CloseWrite() error }); ok {
		_ = cw.CloseWrite()
	} else {
		_ = c.SetReadDeadline(time.Now())
	}
}

// udpAssociate relays datagrams between the client's UDP socket and
// per-destination UDP sockets on the tunnel stack, for as long as the
// control connection stays open.
func (s *socksServer) udpAssociate(c net.Conn) {
	local := c.LocalAddr().(*net.TCPAddr)
	pc, err := net.ListenUDP("udp", &net.UDPAddr{IP: local.IP, Port: 0})
	if err != nil {
		writeReply(c, repFail, nil)
		return
	}
	defer pc.Close()
	bound := pc.LocalAddr().(*net.UDPAddr).AddrPort()
	writeReply(c, repOK, &bound)
	_ = c.SetDeadline(time.Time{})

	clientIP, _ := netip.ParseAddr(c.RemoteAddr().(*net.TCPAddr).IP.String())
	clientIP = clientIP.Unmap()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	// The association ends when the control connection closes.
	go func() {
		_, _ = io.Copy(io.Discard, c)
		cancel()
		_ = pc.Close()
	}()

	var (
		mu       sync.Mutex
		client   netip.AddrPort
		sessions = map[netip.AddrPort]net.Conn{}
	)
	defer func() {
		mu.Lock()
		for _, sc := range sessions {
			_ = sc.Close()
		}
		mu.Unlock()
	}()

	buf := make([]byte, 65535)
	for {
		n, from, err := pc.ReadFromUDPAddrPort(buf)
		if err != nil {
			return
		}
		if from.Addr().Unmap() != clientIP {
			continue // only the client that opened the association
		}
		if n < 4 || buf[0] != 0 || buf[1] != 0 || buf[2] != 0 {
			continue // fragmentation is not supported
		}
		r := &byteReader{b: buf[3:n]}
		host, port, err := readAddr(r)
		if err != nil {
			continue
		}
		payload := r.rest()
		dst, err := s.resolve(ctx, host, port)
		if err != nil {
			continue
		}
		mu.Lock()
		client = from
		sc := sessions[dst]
		mu.Unlock()
		if sc == nil {
			uc, err := s.tnet.DialUDPAddrPort(netip.AddrPort{}, dst)
			if err != nil {
				continue
			}
			sc = uc
			mu.Lock()
			sessions[dst] = sc
			mu.Unlock()
			go func(dst netip.AddrPort, sc net.Conn) {
				rb := make([]byte, 65535)
				hdr := appendAddr([]byte{0, 0, 0}, dst)
				for {
					_ = sc.SetReadDeadline(time.Now().Add(udpIdle))
					m, err := sc.Read(rb)
					if err != nil {
						mu.Lock()
						delete(sessions, dst)
						mu.Unlock()
						_ = sc.Close()
						return
					}
					out := make([]byte, 0, len(hdr)+m)
					out = append(out, hdr...)
					out = append(out, rb[:m]...)
					mu.Lock()
					to := client
					mu.Unlock()
					_, _ = pc.WriteToUDPAddrPort(out, to)
				}
			}(dst, sc)
		}
		_, _ = sc.Write(payload)
	}
}

func (s *socksServer) resolve(ctx context.Context, host string, port uint16) (netip.AddrPort, error) {
	if a, err := netip.ParseAddr(host); err == nil {
		return netip.AddrPortFrom(a.Unmap(), port), nil
	}
	lctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	addrs, err := s.tnet.LookupContextHost(lctx, host)
	if err != nil || len(addrs) == 0 {
		return netip.AddrPort{}, fmt.Errorf("resolve %s: %v", host, err)
	}
	var fallback netip.Addr
	for _, a := range addrs {
		ip, err := netip.ParseAddr(a)
		if err != nil {
			continue
		}
		if ip.Is4() {
			return netip.AddrPortFrom(ip, port), nil
		}
		if !fallback.IsValid() {
			fallback = ip
		}
	}
	if !fallback.IsValid() {
		return netip.AddrPort{}, fmt.Errorf("resolve %s: no address", host)
	}
	return netip.AddrPortFrom(fallback, port), nil
}

type byteReader struct {
	b []byte
	i int
}

func (r *byteReader) Read(p []byte) (int, error) {
	if r.i >= len(r.b) {
		return 0, io.EOF
	}
	n := copy(p, r.b[r.i:])
	r.i += n
	return n, nil
}

func (r *byteReader) rest() []byte { return r.b[r.i:] }
