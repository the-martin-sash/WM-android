#!/usr/bin/env bash
# WARP over IPv6 on a machine without IPv6 (GitHub has none): the first tunnel,
# over IPv4, gives the machine IPv6; the engine then connects through it.
#   live6.sh <folder with the x86_64 programs>
set -uo pipefail
cd "$(dirname "$0")/.."
B="$1"
./gradlew -q :engine:live -Pcores="$B" -Pmode=outer || exit 1
sudo "$B/libusque.so" nativetun -c engine/build/live/outer.json --http2 -s ozon.ru -m 1420 -n warp6 --always-reconnect > /tmp/outer.log 2>&1 &
for i in $(seq 1 20); do ip -6 addr show dev warp6 2>/dev/null | grep -q "scope global" && break; sleep 1; done
sudo sysctl -qw net.ipv6.conf.all.disable_ipv6=0 net.ipv6.conf.warp6.disable_ipv6=0
sudo ip link set warp6 mtu 1420; sudo ip -6 route replace default dev warp6
ip -6 addr show dev warp6; ip -6 route
for i in $(seq 1 10); do curl -6 -sS -m 5 https://www.cloudflare.com/cdn-cgi/trace | grep -E "^(ip|warp|colo)=" && break; sleep 1; done
./gradlew -q :engine:live -Pcores="$B" -Pmode=v6; R=$?
tail -5 /tmp/outer.log
sudo pkill libusque.so
exit $R
