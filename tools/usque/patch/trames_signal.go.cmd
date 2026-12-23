// Trames patches for usque's command package (see build-core.sh).
package cmd

import (
	"context"
	"log"
	"net"
	"net/netip"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/Diniboy1123/usque/api"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

// On SIGTERM / SIGINT close the MASQUE session (QUIC CONNECTION_CLOSE /
// TLS close) before exiting.
func init() {
	ch := make(chan os.Signal, 1)
	signal.Notify(ch, syscall.SIGTERM, syscall.SIGINT)
	go func() {
		<-ch
		log.Println("Closing MASQUE session")
		done := make(chan struct{})
		go func() { api.CloseActive(); close(done) }()
		select {
		case <-done:
		case <-time.After(800 * time.Millisecond):
		}
		os.Exit(0)
	}()
}

// Trames patch: open the SOCKS5 UDP relay's upstream sockets on the tunnel's
// own address. Bound to the unspecified address the netstack finds no route
// ("network is unreachable") and every relayed datagram is lost.
func tramesListenUDP(tn *netstack.Net, locals []netip.Addr) func(ctx context.Context, network string) (net.PacketConn, error) {
	return func(ctx context.Context, network string) (net.PacketConn, error) {
		want6 := network == "udp6"
		for _, a := range locals {
			if a.Is6() == want6 {
				return tn.ListenUDPAddrPort(netip.AddrPortFrom(a, 0))
			}
		}
		if want6 {
			return tn.ListenUDPAddrPort(netip.AddrPortFrom(netip.IPv6Unspecified(), 0))
		}
		return tn.ListenUDPAddrPort(netip.AddrPortFrom(netip.IPv4Unspecified(), 0))
	}
}
