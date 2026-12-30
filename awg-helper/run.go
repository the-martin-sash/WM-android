package main

import (
	"context"
	"encoding/base64"
	"fmt"
	"net"
	"net/netip"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun/netstack"
)

// Tunnel is one running AmneziaWG device on a userspace stack.
type Tunnel struct {
	dev  *device.Device
	tnet *netstack.Net
}

// appBind hides the type of the default bind. For that one the device listens
// to route changes, which SELinux forbids apps on newer Android versions, and
// the tunnel does not start ("device up: permission denied"). WM reconnects on
// a network change itself.
type appBind struct{ conn.Bind }

func logLevel(s string) int {
	switch strings.ToLower(s) {
	case "verbose", "debug":
		return device.LogLevelVerbose
	case "silent":
		return device.LogLevelSilent
	default:
		return device.LogLevelError
	}
}

// startTunnel brings the device up. bind may be nil (standard UDP bind).
func startTunnel(c *Config, bind conn.Bind) (*Tunnel, error) {
	addrs, err := parseAddrs(c.Addresses)
	if err != nil {
		return nil, err
	}
	if len(addrs) == 0 {
		return nil, fmt.Errorf("no interface address")
	}
	dns, err := parseAddrs(c.DNS)
	if err != nil {
		return nil, err
	}
	if len(dns) == 0 {
		dns = []netip.Addr{netip.MustParseAddr("1.1.1.1")}
	}
	mtu := c.MTU
	if mtu <= 0 {
		mtu = 1280
	}
	tunDev, tnet, err := netstack.CreateNetTUN(addrs, dns, mtu)
	if err != nil {
		return nil, fmt.Errorf("netstack: %w", err)
	}
	if bind == nil {
		bind = appBind{conn.NewDefaultBind()}
	}
	dev := device.NewDevice(tunDev, bind, device.NewLogger(logLevel(c.LogLevel), "awg: "))
	devConf, err := deviceUAPI(c.PrivateKey, c.AWG)
	if err != nil {
		dev.Close()
		return nil, err
	}
	peerConf, err := peerUAPI(c.Peer)
	if err != nil {
		dev.Close()
		return nil, err
	}
	if err := dev.IpcSet(devConf + peerConf); err != nil {
		dev.Close()
		return nil, fmt.Errorf("config rejected: %w", err)
	}
	if err := dev.Up(); err != nil {
		dev.Close()
		return nil, fmt.Errorf("device up: %w", err)
	}
	return &Tunnel{dev: dev, tnet: tnet}, nil
}

func (t *Tunnel) Close() { t.dev.Close() }

const handshakeKey = "last_handshake_time_sec="

func handshakeDone(dev *device.Device) bool {
	conf, err := dev.IpcGet()
	if err != nil {
		return false
	}
	i := strings.Index(conf, handshakeKey)
	if i < 0 {
		return false
	}
	v := i + len(handshakeKey)
	return v < len(conf) && conf[v] != '0'
}

// waitHandshake polls until the peer has completed a handshake.
func waitHandshake(ctx context.Context, dev *device.Device, timeout time.Duration) bool {
	deadline := time.Now().Add(timeout)
	wait := 20 * time.Millisecond
	for time.Now().Before(deadline) {
		if ctx.Err() != nil {
			return false
		}
		if handshakeDone(dev) {
			return true
		}
		time.Sleep(wait)
		if wait < 200*time.Millisecond {
			wait *= 2
		}
	}
	return handshakeDone(dev)
}

func cmdRun(args []string) error {
	path, err := configPath(args, "run")
	if err != nil {
		return err
	}
	var c Config
	if err := readJSON(path, &c); err != nil {
		return err
	}
	if c.Socks.Listen == "" {
		return fmt.Errorf("socks.listen is required")
	}
	// The app deletes the file once we are up; read everything first.
	var bind conn.Bind
	if c.Upstream != nil && c.Upstream.Address != "" {
		b := newSocksBind(c.Upstream.Address, c.Upstream.Username, c.Upstream.Password)
		if c.ClientID != "" {
			id, err := base64.StdEncoding.DecodeString(c.ClientID)
			if err != nil || len(id) != 3 {
				return fmt.Errorf("bad client id")
			}
			copy(b.clientID[:], id)
		}
		bind = b
	}
	t, err := startTunnel(&c, bind)
	if err != nil {
		return err
	}
	defer t.Close()

	timeout := time.Duration(c.HandshakeTimeoutMs) * time.Millisecond
	if timeout <= 0 {
		timeout = 10 * time.Second
	}
	start := time.Now()
	if !waitHandshake(context.Background(), t.dev, timeout) {
		return fmt.Errorf("no handshake with %s within %ds: server unreachable, blocked, or keys/parameters do not match",
			c.Peer.Endpoint, int(timeout.Seconds()))
	}
	fmt.Printf("HANDSHAKE %s %dms\n", c.Peer.Endpoint, time.Since(start).Milliseconds())

	ln, err := net.Listen("tcp", c.Socks.Listen)
	if err != nil {
		return fmt.Errorf("socks listen: %w", err)
	}
	srv := &socksServer{tnet: netstackDialer{t.tnet}, username: c.Socks.Username, password: c.Socks.Password}
	go srv.serve(ln)
	fmt.Printf("READY socks5://%s\n", c.Socks.Listen)

	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGTERM, syscall.SIGINT)
	<-sig
	ln.Close()
	return nil
}
