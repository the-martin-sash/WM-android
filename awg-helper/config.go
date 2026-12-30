package main

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"net/netip"
	"sort"
	"strings"

	"golang.org/x/crypto/curve25519"
)

// Config is written by the app (AwgConfig.kt) for "run".
type Config struct {
	PrivateKey string            `json:"private_key"`
	Addresses  []string          `json:"addresses"`
	DNS        []string          `json:"dns"`
	MTU        int               `json:"mtu"`
	AWG        map[string]string `json:"awg"` // UAPI device keys: jc, s1, h1, i1, header_protection_key…
	Peer       PeerConfig        `json:"peer"`
	Socks      SocksConfig       `json:"socks"`
	LogLevel   string            `json:"log_level"` // "error" (default), "verbose", "silent"
	// How long to wait for the first handshake before giving up (ms).
	HandshakeTimeoutMs int `json:"handshake_timeout_ms"`
	// Upstream SOCKS5 proxy for the tunnel's own UDP (chains); nil = direct.
	Upstream *UpstreamConfig `json:"upstream,omitempty"`
	// WARP's client id (three bytes, base64), sent in the reserved bytes of
	// every packet; only with Upstream, "" = zeros.
	ClientID string `json:"client_id"`
}

type UpstreamConfig struct {
	Address  string `json:"address"` // host:port
	Username string `json:"username"`
	Password string `json:"password"`
}

type PeerConfig struct {
	PublicKey    string   `json:"public_key"`
	PresharedKey string   `json:"preshared_key"`
	Endpoint     string   `json:"endpoint"` // ip:port, resolved by the app
	AllowedIPs   []string `json:"allowed_ips"`
	Keepalive    string   `json:"keepalive"` // seconds or range "a-b"; "" = 25
}

type SocksConfig struct {
	Listen   string `json:"listen"` // host:port
	Username string `json:"username"`
	Password string `json:"password"`
}

// Device keys the helper passes through to amneziawg-go. Everything else is
// rejected, so a typo in a config can't silently change the meaning.
var allowedAWGKeys = map[string]bool{
	"jc": true, "jmin": true, "jmax": true,
	"s1": true, "s2": true, "s3": true, "s4": true,
	"h1": true, "h2": true, "h3": true, "h4": true,
	"i1": true, "i2": true, "i3": true, "i4": true, "i5": true,
	"header_protection_key": true, "content_padding_addition": true,
	"rekey_after_time": true, "rekey_timeout": true, "reject_after_time": true,
	"keepalive_timeout": true, "max_handshake_attempts": true,
	"random_trailers": true, "disable_cookies": true,
}

func keyToHex(b64 string) (string, error) {
	s := strings.TrimSpace(b64)
	if len(s) == 64 {
		if _, err := hex.DecodeString(s); err == nil {
			return strings.ToLower(s), nil
		}
	}
	raw, err := base64.StdEncoding.DecodeString(s)
	if err != nil {
		return "", fmt.Errorf("bad key: %w", err)
	}
	if len(raw) != 32 {
		return "", fmt.Errorf("bad key length %d", len(raw))
	}
	return hex.EncodeToString(raw), nil
}

// deviceUAPI renders the device part (private key and AmneziaWG parameters).
func deviceUAPI(privateKey string, awg map[string]string) (string, error) {
	var b strings.Builder
	priv, err := keyToHex(privateKey)
	if err != nil {
		return "", fmt.Errorf("private key: %w", err)
	}
	fmt.Fprintf(&b, "private_key=%s\n", priv)
	keys := make([]string, 0, len(awg))
	for k := range awg {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		v := strings.TrimSpace(awg[k])
		if v == "" {
			continue
		}
		if !allowedAWGKeys[k] {
			return "", fmt.Errorf("unknown AmneziaWG parameter %q", k)
		}
		if strings.ContainsAny(v, "\n\r") {
			return "", fmt.Errorf("bad value for %s", k)
		}
		if k == "header_protection_key" {
			hx, err := keyToHex(v)
			if err != nil {
				return "", fmt.Errorf("header protection key: %w", err)
			}
			v = hx
		}
		fmt.Fprintf(&b, "%s=%s\n", k, v)
	}
	return b.String(), nil
}

// peerUAPI renders the (single) peer, replacing any previous one.
func peerUAPI(p PeerConfig) (string, error) {
	var b strings.Builder
	pub, err := keyToHex(p.PublicKey)
	if err != nil {
		return "", fmt.Errorf("peer public key: %w", err)
	}
	if _, err := netip.ParseAddrPort(p.Endpoint); err != nil {
		return "", fmt.Errorf("endpoint must be ip:port, got %q", p.Endpoint)
	}
	fmt.Fprintf(&b, "replace_peers=true\n")
	fmt.Fprintf(&b, "public_key=%s\n", pub)
	if strings.TrimSpace(p.PresharedKey) != "" {
		psk, err := keyToHex(p.PresharedKey)
		if err != nil {
			return "", fmt.Errorf("preshared key: %w", err)
		}
		fmt.Fprintf(&b, "preshared_key=%s\n", psk)
	}
	fmt.Fprintf(&b, "endpoint=%s\n", p.Endpoint)
	ka := strings.TrimSpace(p.Keepalive)
	if ka == "" || ka == "0" {
		// Keepalive also triggers the first handshake right away, so the app
		// learns at connect time whether the server answers.
		ka = "25"
	}
	fmt.Fprintf(&b, "persistent_keepalive_interval=%s\n", ka)
	allowed := p.AllowedIPs
	if len(allowed) == 0 {
		allowed = []string{"0.0.0.0/0", "::/0"}
	}
	for _, a := range allowed {
		a = strings.TrimSpace(a)
		if a == "" {
			continue
		}
		if _, err := netip.ParsePrefix(a); err != nil {
			return "", fmt.Errorf("bad allowed ip %q", a)
		}
		fmt.Fprintf(&b, "allowed_ip=%s\n", a)
	}
	return b.String(), nil
}

func parseAddrs(list []string) ([]netip.Addr, error) {
	var out []netip.Addr
	for _, s := range list {
		s = strings.TrimSpace(s)
		if s == "" {
			continue
		}
		if strings.Contains(s, "/") {
			p, err := netip.ParsePrefix(s)
			if err != nil {
				return nil, fmt.Errorf("bad address %q", s)
			}
			out = append(out, p.Addr())
			continue
		}
		a, err := netip.ParseAddr(s)
		if err != nil {
			return nil, fmt.Errorf("bad address %q", s)
		}
		out = append(out, a)
	}
	return out, nil
}

func generateKeyPair() (priv, pub string, err error) {
	var k [32]byte
	if _, err = rand.Read(k[:]); err != nil {
		return "", "", err
	}
	k[0] &= 248
	k[31] = (k[31] & 127) | 64
	p, err := curve25519.X25519(k[:], curve25519.Basepoint)
	if err != nil {
		return "", "", err
	}
	return base64.StdEncoding.EncodeToString(k[:]), base64.StdEncoding.EncodeToString(p), nil
}
