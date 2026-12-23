package main

import (
	"bytes"
	"context"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"testing"
	"time"
)

// Obfuscation masks produced by the app's CpsGen.kt (testdata/cps/*.json:
// jc/jmin/jmax and i1..i5 exactly as Trames writes them).
func cpsMasks(t *testing.T) map[string]map[string]string {
	t.Helper()
	files, err := filepath.Glob("testdata/cps/*.json")
	if err != nil || len(files) == 0 {
		t.Fatal("no testdata/cps")
	}
	out := map[string]map[string]string{}
	for _, f := range files {
		b, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		m := map[string]string{}
		if err := json.Unmarshal(b, &m); err != nil {
			t.Fatalf("%s: %v", f, err)
		}
		out[strings.TrimSuffix(filepath.Base(f), ".json")] = m
	}
	return out
}

func sortedNames(m map[string]map[string]string) []string {
	names := make([]string, 0, len(m))
	for k := range m {
		names = append(names, k)
	}
	sort.Strings(names)
	return names
}

var tagRe = regexp.MustCompile(`<(b 0x([0-9a-fA-F]*)|r (\d+)|rc (\d+)|rd (\d+)|t)>`)

// expected size of a template and its fixed bytes (nil mask entry = random)
func templateShape(t *testing.T, tmpl string) (size int, fixed map[int]byte) {
	fixed = map[int]byte{}
	pos := 0
	for _, m := range tagRe.FindAllStringSubmatchIndex(tmpl, -1) {
		if m[0] != pos {
			t.Fatalf("template gap at %d", pos)
		}
		pos = m[1]
		g := func(i int) string {
			if m[2*i] < 0 {
				return ""
			}
			return tmpl[m[2*i]:m[2*i+1]]
		}
		switch {
		case strings.HasPrefix(g(1), "b "):
			b, err := hex.DecodeString(g(2))
			if err != nil {
				t.Fatal(err)
			}
			for _, x := range b {
				fixed[size] = x
				size++
			}
		case g(3) != "":
			n, _ := strconv.Atoi(g(3))
			size += n
		case g(4) != "":
			n, _ := strconv.Atoi(g(4))
			size += n
		case g(5) != "":
			n, _ := strconv.Atoi(g(5))
			size += n
		default:
			size += 4
		}
	}
	if pos != len(tmpl) {
		t.Fatalf("template tail at %d", pos)
	}
	return
}

// Every mask works with a plain WireGuard server (it ignores the extra
// packets) and traffic flows.
func TestCpsMasksLocal(t *testing.T) {
	masks := cpsMasks(t)
	for _, name := range sortedNames(masks) {
		awg := masks[name]
		t.Run(name, func(t *testing.T) {
			sPriv, sPub, _ := generateKeyPair()
			cPriv, cPub, _ := generateKeyPair()
			srv := startServer(t, sPriv, cPub, nil)
			cfg := &Config{
				PrivateKey: cPriv, Addresses: []string{"10.9.0.2/32"}, DNS: []string{"10.9.0.1"}, MTU: 1280, AWG: awg,
				Peer: PeerConfig{PublicKey: sPub, Endpoint: fmt.Sprintf("127.0.0.1:%d", srv.port), AllowedIPs: []string{"10.9.0.0/24"}},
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
			if body := httpViaSocks(t, ln.Addr().String(), "u", "p"); len(body) != 10+100000 {
				t.Fatalf("http body len %d", len(body))
			}
		})
	}
}

// What actually leaves the client: I1..I5 in order (with the template's
// fixed bytes and size), then Jc junk packets, then the handshake initiation.
func TestCpsOnWire(t *testing.T) {
	masks := cpsMasks(t)
	for _, name := range sortedNames(masks) {
		awg := masks[name]
		t.Run(name, func(t *testing.T) {
			pc, err := net.ListenPacket("udp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer pc.Close()
			_, sPub, _ := generateKeyPair()
			cPriv, _, _ := generateKeyPair()
			cfg := &Config{
				PrivateKey: cPriv, Addresses: []string{"10.9.0.2/32"}, MTU: 1280, AWG: awg,
				Peer: PeerConfig{PublicKey: sPub, Endpoint: pc.LocalAddr().String(), AllowedIPs: []string{"10.9.0.0/24"}},
			}
			tun, err := startTunnel(cfg, nil)
			if err != nil {
				t.Fatal(err)
			}
			defer tun.Close()

			jc, _ := strconv.Atoi(awg["jc"])
			jmin, _ := strconv.Atoi(awg["jmin"])
			jmax, _ := strconv.Atoi(awg["jmax"])
			var templates []string
			for i := 1; i <= 5; i++ {
				if v := awg[fmt.Sprintf("i%d", i)]; v != "" {
					templates = append(templates, v)
				}
			}
			buf := make([]byte, 65536)
			read := func() []byte {
				pc.SetReadDeadline(time.Now().Add(5 * time.Second))
				n, _, err := pc.ReadFrom(buf)
				if err != nil {
					t.Fatalf("read: %v", err)
				}
				return append([]byte(nil), buf[:n]...)
			}
			for i, tmpl := range templates {
				p := read()
				size, fixed := templateShape(t, tmpl)
				if len(p) != size {
					t.Fatalf("I%d: %d bytes on the wire, want %d", i+1, len(p), size)
				}
				for off, want := range fixed {
					if p[off] != want {
						t.Fatalf("I%d: byte %d = %02x, want %02x", i+1, off, p[off], want)
					}
				}
			}
			for j := 0; j < jc; j++ {
				p := read()
				if len(p) < jmin || len(p) > jmax {
					t.Fatalf("junk %d: %d bytes, want %d..%d", j, len(p), jmin, jmax)
				}
			}
			if p := read(); len(p) != 148 || !bytes.Equal(p[:4], []byte{1, 0, 0, 0}) {
				t.Fatalf("expected the handshake initiation, got %d bytes % x", len(p), p[:min(8, len(p))])
			}
			t.Logf("%d signature packets + %d junk + handshake", len(templates), jc)
		})
	}
}

// Against the real Cloudflare WARP: every mask gets a handshake and traffic.
// Masks run forward and then in reverse with pauses, so a mask Cloudflare
// rejects is told apart from rate limiting of quick reconnects.
func warpLiveMasks(t *testing.T, priv string) {
	masks := cpsMasks(t)
	names := sortedNames(masks)
	try := func(name string) (time.Duration, error) {
		cfg := &Config{
			PrivateKey: priv, Addresses: []string{os.Getenv("WARP_ADDRESS")}, DNS: []string{"1.1.1.1"}, MTU: 1280, AWG: masks[name],
			Peer: PeerConfig{PublicKey: os.Getenv("WARP_PUBLIC_KEY"), Endpoint: os.Getenv("WARP_ENDPOINT"), AllowedIPs: []string{"0.0.0.0/0"}},
		}
		start := time.Now()
		tun, err := startTunnel(cfg, nil)
		if err != nil {
			return 0, err
		}
		defer tun.Close()
		if !waitHandshake(context.Background(), tun.dev, 15*time.Second) {
			return 0, fmt.Errorf("no handshake")
		}
		hs := time.Since(start)
		client := &http.Client{Timeout: 20 * time.Second, Transport: &http.Transport{DialContext: tun.tnet.DialContext}}
		resp, err := client.Get("https://www.cloudflare.com/cdn-cgi/trace")
		if err != nil {
			return hs, err
		}
		b, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if !strings.Contains(string(b), "warp=on") && !strings.Contains(string(b), "warp=plus") {
			return hs, fmt.Errorf("not through WARP")
		}
		return hs, nil
	}
	ok := map[string]int{}
	order := append(append([]string{}, names...), reversed(names)...)
	for i, name := range order {
		time.Sleep(3 * time.Second)
		hs, err := try(name)
		pass := "forward"
		if i >= len(names) {
			pass = "reverse"
		}
		if err != nil {
			t.Logf("%-8s %-11s FAIL %v", pass, name, err)
		} else {
			ok[name]++
			t.Logf("%-8s %-11s ok   handshake %v", pass, name, hs.Round(time.Millisecond))
		}
	}
	for _, name := range names {
		if ok[name] == 0 {
			t.Errorf("%s: no successful connection to WARP in either order", name)
		}
	}
}

func reversed(s []string) []string {
	out := make([]string, len(s))
	for i, v := range s {
		out[len(s)-1-i] = v
	}
	return out
}
