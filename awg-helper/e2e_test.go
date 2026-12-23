package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun/netstack"
)

// A local AmneziaWG "server" on its own netstack, with an HTTP server and a
// UDP echo inside the tunnel.
type testServer struct {
	dev  *device.Device
	port int
}

func startServer(t *testing.T, serverPriv, clientPub string, awg map[string]string) *testServer {
	t.Helper()
	tunDev, tnet, err := netstack.CreateNetTUN([]netip.Addr{netip.MustParseAddr("10.9.0.1")}, nil, 1280)
	if err != nil {
		t.Fatal(err)
	}
	dev := device.NewDevice(tunDev, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "server: "))
	devConf, err := deviceUAPI(serverPriv, awg)
	if err != nil {
		t.Fatal(err)
	}
	// Probe a free UDP port for the server.
	pc, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := pc.LocalAddr().(*net.UDPAddr).Port
	pc.Close()
	pubHex, _ := keyToHex(clientPub)
	conf := devConf + fmt.Sprintf("listen_port=%d\npublic_key=%s\nallowed_ip=10.9.0.2/32\n", port, pubHex)
	if err := dev.IpcSet(conf); err != nil {
		t.Fatalf("server config: %v", err)
	}
	if err := dev.Up(); err != nil {
		t.Fatal(err)
	}

	ln, err := tnet.ListenTCPAddrPort(netip.MustParseAddrPort("10.9.0.1:80"))
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		_ = http.Serve(ln, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			io.WriteString(w, "HELLO-AWG "+strings.Repeat("x", 100000))
		}))
	}()
	uc, err := tnet.ListenUDPAddrPort(netip.MustParseAddrPort("10.9.0.1:5353"))
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		buf := make([]byte, 2048)
		for {
			n, from, err := uc.ReadFrom(buf)
			if err != nil {
				return
			}
			_, _ = uc.WriteTo(append([]byte("ECHO:"), buf[:n]...), from)
		}
	}()
	t.Cleanup(func() { dev.Close() })
	return &testServer{dev: dev, port: port}
}

// socks5 test client
func socksHandshake(t *testing.T, c net.Conn, user, pass string) {
	t.Helper()
	if user == "" {
		c.Write([]byte{5, 1, 0})
	} else {
		c.Write([]byte{5, 1, 2})
	}
	r := make([]byte, 2)
	if _, err := io.ReadFull(c, r); err != nil {
		t.Fatal(err)
	}
	if user != "" {
		if r[1] != 2 {
			t.Fatalf("auth method %d", r[1])
		}
		b := []byte{1, byte(len(user))}
		b = append(b, user...)
		b = append(b, byte(len(pass)))
		b = append(b, pass...)
		c.Write(b)
		if _, err := io.ReadFull(c, r); err != nil || r[1] != 0 {
			t.Fatalf("auth failed %v %v", r, err)
		}
	}
}

func readReply(t *testing.T, c net.Conn) netip.AddrPort {
	t.Helper()
	h := make([]byte, 3)
	if _, err := io.ReadFull(c, h); err != nil {
		t.Fatal(err)
	}
	if h[1] != 0 {
		t.Fatalf("socks reply %d", h[1])
	}
	host, port, err := readAddr(c)
	if err != nil {
		t.Fatal(err)
	}
	return netip.AddrPortFrom(netip.MustParseAddr(host), port)
}

func httpViaSocks(t *testing.T, socks, user, pass string) string {
	t.Helper()
	c, err := net.DialTimeout("tcp", socks, 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(15 * time.Second))
	socksHandshake(t, c, user, pass)
	req := []byte{5, 1, 0, atypIPv4, 10, 9, 0, 1, 0, 80}
	c.Write(req)
	readReply(t, c)
	fmt.Fprintf(c, "GET / HTTP/1.0\r\nHost: test\r\n\r\n")
	resp, err := http.ReadResponse(bufio.NewReader(c), nil)
	if err != nil {
		t.Fatal(err)
	}
	b, _ := io.ReadAll(resp.Body)
	return string(b)
}

func udpViaSocks(t *testing.T, socks, user, pass string) string {
	t.Helper()
	c, err := net.DialTimeout("tcp", socks, 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(15 * time.Second))
	socksHandshake(t, c, user, pass)
	c.Write([]byte{5, 3, 0, atypIPv4, 0, 0, 0, 0, 0, 0})
	relay := readReply(t, c)
	u, err := net.DialUDP("udp", nil, net.UDPAddrFromAddrPort(relay))
	if err != nil {
		t.Fatal(err)
	}
	defer u.Close()
	pkt := []byte{0, 0, 0, atypIPv4, 10, 9, 0, 1}
	pkt = binary.BigEndian.AppendUint16(pkt, 5353)
	pkt = append(pkt, "ping-udp"...)
	u.SetDeadline(time.Now().Add(10 * time.Second))
	for i := 0; i < 3; i++ {
		u.Write(pkt)
		buf := make([]byte, 2048)
		n, err := u.Read(buf)
		if err == nil && n > 10 {
			return string(buf[10:n])
		}
	}
	t.Fatal("no UDP reply")
	return ""
}

func randKey() string {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return base64.StdEncoding.EncodeToString(b)
}

// A QUIC Initial (SNI apteka.ru) produced by the app's QuicInitial.kt.
func quicI1() string {
	b, err := os.ReadFile("testdata/quic_i1.txt")
	if err != nil {
		panic(err)
	}
	return strings.TrimSpace(string(b))
}

func jsonMarshal(v any) ([]byte, error) { return json.Marshal(v) }

func captureStdout(t *testing.T, fn func()) string {
	t.Helper()
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	old := os.Stdout
	os.Stdout = w
	done := make(chan string)
	go func() {
		b, _ := io.ReadAll(r)
		done <- string(b)
	}()
	fn()
	w.Close()
	os.Stdout = old
	return <-done
}

func TestAmneziaWGVersions(t *testing.T) {
	hpk := randKey()
	cases := []struct {
		name   string
		server map[string]string // must match on both sides
		client map[string]string // client-only extras (junk, I-packets)
	}{
		{"wireguard", nil, nil},
		{"awg1.0",
			map[string]string{"s1": "15", "s2": "68", "h1": "1234567", "h2": "2345678", "h3": "3456789", "h4": "4567890"},
			map[string]string{"jc": "4", "jmin": "40", "jmax": "70"}},
		{"awg1.5",
			map[string]string{"s1": "15", "s2": "68", "h1": "1234567", "h2": "2345678", "h3": "3456789", "h4": "4567890"},
			map[string]string{"jc": "4", "jmin": "40", "jmax": "70",
				"i1": "<b 0xc2000000011f><r 20><t>", "i2": "<rc 10><rd 5>"}},
		{"awg2.0",
			map[string]string{"s1": "15", "s2": "68", "s3": "20", "s4": "8",
				"h1": "100000-200000", "h2": "300000-400000", "h3": "500000-600000", "h4": "700000-800000"},
			map[string]string{"jc": "5", "jmin": "30", "jmax": "90"}},
		{"awg1.5-quic-initial", nil,
			map[string]string{"jc": "9", "jmin": "248", "jmax": "489", "i1": quicI1()}},
		{"awg3",
			map[string]string{"s1": "16", "s2": "16", "s3": "16", "s4": "16",
				"h1": "100000-200000", "h2": "300000-400000", "h3": "500000-600000", "h4": "700000-800000",
				"header_protection_key": hpk, "random_trailers": "true", "content_padding_addition": "0-32"},
			map[string]string{"jc": "3", "jmin": "20", "jmax": "60", "disable_cookies": "true"}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			sPriv, sPub, _ := generateKeyPair()
			cPriv, cPub, _ := generateKeyPair()
			srv := startServer(t, sPriv, cPub, tc.server)
			awg := map[string]string{}
			for k, v := range tc.server {
				awg[k] = v
			}
			for k, v := range tc.client {
				awg[k] = v
			}
			cfg := &Config{
				PrivateKey: cPriv,
				Addresses:  []string{"10.9.0.2/32"},
				DNS:        []string{"10.9.0.1"},
				MTU:        1280,
				AWG:        awg,
				Peer: PeerConfig{
					PublicKey:  sPub,
					Endpoint:   fmt.Sprintf("127.0.0.1:%d", srv.port),
					AllowedIPs: []string{"10.9.0.0/24"},
				},
			}
			tun, err := startTunnel(cfg, nil)
			if err != nil {
				t.Fatal(err)
			}
			defer tun.Close()
			if !waitHandshake(context.Background(), tun.dev, 8*time.Second) {
				t.Fatal("no handshake")
			}
			ln, err := net.Listen("tcp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer ln.Close()
			s := &socksServer{tnet: netstackDialer{tun.tnet}, username: "u", password: "p"}
			go s.serve(ln)

			body := httpViaSocks(t, ln.Addr().String(), "u", "p")
			if !strings.HasPrefix(body, "HELLO-AWG ") || len(body) != 10+100000 {
				t.Fatalf("http body len %d", len(body))
			}
			if got := udpViaSocks(t, ln.Addr().String(), "u", "p"); got != "ECHO:ping-udp" {
				t.Fatalf("udp got %q", got)
			}
		})
	}
}

// hostDialer: a SOCKS server that sends traffic out of the host itself,
// standing in for an upstream chain layer (Xray etc.).
type hostDialer struct{}

func (hostDialer) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	var d net.Dialer
	return d.DialContext(ctx, network, address)
}
func (hostDialer) DialUDPAddrPort(laddr, raddr netip.AddrPort) (net.Conn, error) {
	return net.DialUDP("udp", nil, net.UDPAddrFromAddrPort(raddr))
}
func (hostDialer) LookupContextHost(ctx context.Context, host string) ([]string, error) {
	return net.DefaultResolver.LookupHost(ctx, host)
}

// AmneziaWG behind an upstream SOCKS5 proxy (UDP ASSOCIATE): the chain case.
func TestThroughUpstreamSocks(t *testing.T) {
	sPriv, sPub, _ := generateKeyPair()
	cPriv, cPub, _ := generateKeyPair()
	awgParams := map[string]string{"s1": "15", "s2": "68", "h1": "1234567", "h2": "2345678", "h3": "3456789", "h4": "4567890"}
	srv := startServer(t, sPriv, cPub, awgParams)

	upLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer upLn.Close()
	go (&socksServer{tnet: hostDialer{}, username: "up", password: "pw"}).serve(upLn)

	awg := map[string]string{"jc": "3", "jmin": "40", "jmax": "70"}
	for k, v := range awgParams {
		awg[k] = v
	}
	cfg := &Config{
		PrivateKey: cPriv, Addresses: []string{"10.9.0.2/32"}, DNS: []string{"10.9.0.1"}, MTU: 1280, AWG: awg,
		Peer: PeerConfig{PublicKey: sPub, Endpoint: fmt.Sprintf("127.0.0.1:%d", srv.port), AllowedIPs: []string{"10.9.0.0/24"}},
	}
	tun, err := startTunnel(cfg, newSocksBind(upLn.Addr().String(), "up", "pw"))
	if err != nil {
		t.Fatal(err)
	}
	defer tun.Close()
	if !waitHandshake(context.Background(), tun.dev, 8*time.Second) {
		t.Fatal("no handshake through the upstream proxy")
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go (&socksServer{tnet: netstackDialer{tun.tnet}}).serve(ln)
	body := httpViaSocks(t, ln.Addr().String(), "", "")
	if !strings.HasPrefix(body, "HELLO-AWG ") || len(body) != 10+100000 {
		t.Fatalf("http body len %d", len(body))
	}
	if got := udpViaSocks(t, ln.Addr().String(), "", ""); got != "ECHO:ping-udp" {
		t.Fatalf("udp got %q", got)
	}
}

func TestWrongParametersFail(t *testing.T) {
	sPriv, sPub, _ := generateKeyPair()
	cPriv, cPub, _ := generateKeyPair()
	srv := startServer(t, sPriv, cPub, map[string]string{"s1": "15", "h1": "1234567", "h2": "2345678", "h3": "3456789", "h4": "4567890"})
	cfg := &Config{
		PrivateKey: cPriv, Addresses: []string{"10.9.0.2/32"},
		Peer: PeerConfig{PublicKey: sPub, Endpoint: fmt.Sprintf("127.0.0.1:%d", srv.port)},
	}
	tun, err := startTunnel(cfg, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tun.Close()
	if waitHandshake(context.Background(), tun.dev, 3*time.Second) {
		t.Fatal("handshake must fail when H/S parameters differ")
	}
}

func TestScanLocal(t *testing.T) {
	sPriv, sPub, _ := generateKeyPair()
	cPriv, cPub, _ := generateKeyPair()
	srv := startServer(t, sPriv, cPub, nil)
	cfg := ScanConfig{
		PrivateKey: cPriv, PeerPublicKey: sPub, Addresses: []string{"10.9.0.2/32"},
		AWG:     map[string]string{"jc": "4", "jmin": "40", "jmax": "70"},
		Targets: []string{fmt.Sprintf("127.0.0.1:%d", srv.port), "127.0.0.1:9", "127.0.0.1:1"},
		Jobs:    2, TimeoutMs: 2000,
	}
	f, _ := os.CreateTemp(t.TempDir(), "scan*.json")
	b, _ := jsonMarshal(cfg)
	f.Write(b)
	f.Close()
	out := captureStdout(t, func() {
		if err := cmdScan([]string{"-c", f.Name()}); err != nil {
			t.Fatal(err)
		}
	})
	if !strings.Contains(out, fmt.Sprintf(`"endpoint":"127.0.0.1:%d","ok":true`, srv.port)) {
		t.Fatalf("expected success line, got:\n%s", out)
	}
	if strings.Count(out, `"ok":false`) != 2 || !strings.Contains(out, `{"done":true}`) {
		t.Fatalf("unexpected scan output:\n%s", out)
	}
}

func TestDeviceUAPIRejectsUnknownKeys(t *testing.T) {
	priv, _, _ := generateKeyPair()
	if _, err := deviceUAPI(priv, map[string]string{"listen_port": "1"}); err == nil {
		t.Fatal("unknown key accepted")
	}
	if _, err := deviceUAPI(priv, map[string]string{"jc": "4\nlisten_port=1"}); err == nil {
		t.Fatal("newline accepted")
	}
}

// Live check against Cloudflare WARP, run in CI with a wgcf profile:
// WARP_PRIVATE_KEY, WARP_PUBLIC_KEY, WARP_ADDRESS (v4), WARP_ENDPOINT (ip:port).
func TestWarpLive(t *testing.T) {
	priv := os.Getenv("WARP_PRIVATE_KEY")
	if priv == "" {
		t.Skip("no WARP credentials")
	}
	// The same obfuscation Trames' "QUIC" preset generates
	awg := map[string]string{"jc": "9", "jmin": "248", "jmax": "489", "i1": quicI1()}
	cfg := &Config{
		PrivateKey: priv,
		Addresses:  []string{os.Getenv("WARP_ADDRESS")},
		DNS:        []string{"1.1.1.1"},
		MTU:        1280,
		AWG:        awg,
		Peer:       PeerConfig{PublicKey: os.Getenv("WARP_PUBLIC_KEY"), Endpoint: os.Getenv("WARP_ENDPOINT"), AllowedIPs: []string{"0.0.0.0/0"}},
	}
	tun, err := startTunnel(cfg, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tun.Close()
	if !waitHandshake(context.Background(), tun.dev, 10*time.Second) {
		t.Fatal("no handshake with WARP")
	}
	client := &http.Client{Timeout: 20 * time.Second, Transport: &http.Transport{DialContext: tun.tnet.DialContext}}
	resp, err := client.Get("https://www.cloudflare.com/cdn-cgi/trace")
	if err != nil {
		t.Fatal(err)
	}
	b, _ := io.ReadAll(resp.Body)
	t.Logf("trace:\n%s", b)
	if !strings.Contains(string(b), "warp=on") && !strings.Contains(string(b), "warp=plus") {
		t.Fatal("not going through WARP")
	}
	tun.Close()
	warpLiveMasks(t, priv)
}
