package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/netip"
	"os"
	"os/signal"
	"sync"
	"syscall"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
)

// ScanConfig is written by the app for "scan". Every target gets a real
// handshake with these keys and parameters: WARP endpoints ignore anything
// else, and only a completed handshake proves the path is open.
// (Approach after vernette/warpscout, MIT.)
type ScanConfig struct {
	PrivateKey    string            `json:"private_key"`
	PeerPublicKey string            `json:"peer_public_key"`
	PresharedKey  string            `json:"preshared_key"`
	Addresses     []string          `json:"addresses"`
	AWG           map[string]string `json:"awg"`
	Targets       []string          `json:"targets"` // ip:port
	Jobs          int               `json:"jobs"`
	TimeoutMs     int               `json:"timeout_ms"`
}

type scanResult struct {
	Endpoint string `json:"endpoint"`
	OK       bool   `json:"ok"`
	RttMs    int64  `json:"rtt_ms,omitempty"`
}

func cmdScan(args []string) error {
	path, err := configPath(args, "scan")
	if err != nil {
		return err
	}
	var c ScanConfig
	if err := readJSON(path, &c); err != nil {
		return err
	}
	jobs := c.Jobs
	if jobs <= 0 {
		jobs = 8
	}
	if jobs > 32 {
		jobs = 32
	}
	timeout := time.Duration(c.TimeoutMs) * time.Millisecond
	if timeout <= 0 {
		timeout = 2500 * time.Millisecond
	}
	addrs := c.Addresses
	if len(addrs) == 0 {
		addrs = []string{"172.16.0.2/32"}
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGTERM, syscall.SIGINT)
	go func() { <-sig; cancel() }()

	targets := make(chan string)
	var outMu sync.Mutex
	emit := func(r scanResult) {
		b, _ := json.Marshal(r)
		outMu.Lock()
		fmt.Println(string(b))
		outMu.Unlock()
	}

	var wg sync.WaitGroup
	var firstErr error
	var errOnce sync.Once
	for w := 0; w < jobs; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			base := &Config{
				PrivateKey: c.PrivateKey,
				Addresses:  addrs,
				MTU:        1280,
				AWG:        c.AWG,
				LogLevel:   "silent",
				// Placeholder peer; replaced per target below.
				Peer: PeerConfig{PublicKey: c.PeerPublicKey, Endpoint: "127.0.0.1:9"},
			}
			t, err := startTunnel(base, newLightBind())
			if err != nil {
				errOnce.Do(func() { firstErr = err })
				for range targets {
				}
				return
			}
			defer t.Close()
			for target := range targets {
				if ctx.Err() != nil {
					continue
				}
				peer, err := peerUAPI(PeerConfig{
					PublicKey:    c.PeerPublicKey,
					PresharedKey: c.PresharedKey,
					Endpoint:     target,
					Keepalive:    "25",
				})
				if err != nil {
					emit(scanResult{Endpoint: target})
					continue
				}
				start := time.Now()
				if err := t.dev.IpcSet(peer); err != nil {
					emit(scanResult{Endpoint: target})
					continue
				}
				if waitHandshake(ctx, t.dev, timeout) {
					emit(scanResult{Endpoint: target, OK: true, RttMs: time.Since(start).Milliseconds()})
				} else {
					emit(scanResult{Endpoint: target})
				}
			}
		}()
	}
	for _, tg := range c.Targets {
		if ctx.Err() != nil {
			break
		}
		targets <- tg
	}
	close(targets)
	wg.Wait()
	if firstErr != nil {
		return firstErr
	}
	fmt.Println(`{"done":true}`)
	return nil
}

// lightBind is a one-socket, one-packet-at-a-time UDP bind. The default bind
// keeps a large receive batch per device, too much memory for a scanner that
// runs many devices at once and moves a handful of packets each.
type lightBind struct {
	mu   sync.Mutex
	conn *net.UDPConn
}

type lightEndpoint struct{ dst netip.AddrPort }

func newLightBind() *lightBind { return &lightBind{} }

func (b *lightBind) Open(port uint16) ([]conn.ReceiveFunc, uint16, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.conn != nil {
		return nil, 0, conn.ErrBindAlreadyOpen
	}
	c, err := net.ListenUDP("udp", &net.UDPAddr{Port: int(port)})
	if err != nil {
		return nil, 0, err
	}
	b.conn = c
	recv := func(bufs [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
		n, addr, err := c.ReadFromUDPAddrPort(bufs[0])
		if err != nil {
			return 0, net.ErrClosed
		}
		sizes[0] = n
		eps[0] = &lightEndpoint{dst: netip.AddrPortFrom(addr.Addr().Unmap(), addr.Port())}
		return 1, nil
	}
	return []conn.ReceiveFunc{recv}, uint16(c.LocalAddr().(*net.UDPAddr).Port), nil
}

func (b *lightBind) Send(bufs [][]byte, ep conn.Endpoint) error {
	b.mu.Lock()
	c := b.conn
	b.mu.Unlock()
	if c == nil {
		return net.ErrClosed
	}
	e, ok := ep.(*lightEndpoint)
	if !ok {
		return conn.ErrWrongEndpointType
	}
	for _, buf := range bufs {
		if _, err := c.WriteToUDPAddrPort(buf, e.dst); err != nil {
			return err
		}
	}
	return nil
}

func (b *lightBind) ParseEndpoint(s string) (conn.Endpoint, error) {
	ap, err := netip.ParseAddrPort(s)
	if err != nil {
		return nil, err
	}
	return &lightEndpoint{dst: netip.AddrPortFrom(ap.Addr().Unmap(), ap.Port())}, nil
}

func (b *lightBind) Close() error {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.conn == nil {
		return nil
	}
	err := b.conn.Close()
	b.conn = nil
	return err
}

func (b *lightBind) SetMark(uint32) error { return nil }
func (b *lightBind) BatchSize() int       { return 1 }

func (e *lightEndpoint) ClearSrc()           {}
func (e *lightEndpoint) SrcToString() string { return "" }
func (e *lightEndpoint) DstToString() string { return e.dst.String() }
func (e *lightEndpoint) DstToBytes() []byte  { b, _ := e.dst.MarshalBinary(); return b }
func (e *lightEndpoint) DstIP() netip.Addr   { return e.dst.Addr() }
func (e *lightEndpoint) SrcIP() netip.Addr   { return netip.Addr{} }
