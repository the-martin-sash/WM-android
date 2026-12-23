#!/usr/bin/env bash
# The built APK on an emulator against the real WARP: connect, traffic of
# other apps, a killed core, a lost network, turning off.
#   emulator-test.sh <apk> <folder for screenshots>
set -uo pipefail
APK="$1"; OUT="$2"; P=app.wm.android; mkdir -p "$OUT"
API="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
bad=0; N=0
say() { echo "[$(date +%T)] $*"; }
ok() { if eval "$2"; then say "ok    $1"; else say "FAIL  $1"; bad=1; fi; }
shot() { N=$((N+1)); adb exec-out screencap -p > "$OUT/$(printf %02d $N)-$1.png"; }
state() { adb shell dumpsys activity service $P/.WmService | tr -d '\r' | sed -n 's/^ *stage=//p' | head -1; }
log() { adb shell dumpsys activity service $P/.WmService | tr -d '\r' | sed -n '/stage=/,$p'; }
wait_for() { # stages seconds
  for i in $(seq 1 $(($2 * 2))); do s="$(state)"; for w in $1; do [ "$s" = "$w" ] && return 0; done; sleep 0.4; done
  say "waited for '$1', it is '$(state)'"; return 1
}
trace() { # as the shell user, whose traffic goes through the VPN
  adb shell "(printf 'GET /cdn-cgi/trace HTTP/1.0\r\nHost: ${1:-www.cloudflare.com}\r\n\r\n'; sleep ${2:-4}) | nc ${1:-www.cloudflare.com} 80" 2>&1 | tr -d '\r'
}
tap() { # by description or text; only on screens that stand still
  adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml > /tmp/u.xml
  xy="$(python3 -I - "$1" <<'PY'
import re,sys
t=open('/tmp/u.xml',encoding='utf8').read()
for n in re.findall(r'<node[^>]*>',t):
    if f'text="{sys.argv[1]}"' in n or f'content-desc="{sys.argv[1]}"' in n:
        a=list(map(int,re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',n).groups())); print((a[0]+a[2])//2,(a[1]+a[3])//2); break
PY
)"
  [ -n "$xy" ] || { say "no '$1' on the screen"; bad=1; return 1; }
  adb shell input tap $xy
}
trace_as() { # the same as another app, by its uid (needs root)
  printf '%s\n' "(printf 'GET /cdn-cgi/trace HTTP/1.0\r\nHost: www.cloudflare.com\r\n\r\n'; sleep 4) | nc www.cloudflare.com 80" > /tmp/t.sh
  adb push /tmp/t.sh /data/local/tmp/t.sh >/dev/null; adb shell chmod 755 /data/local/tmp/t.sh
  adb shell su "$1" sh /data/local/tmp/t.sh 2>&1 | tr -d '\r'
}
has_tun() { adb shell ip addr | grep -q "10.255.255.1"; }
core() { adb shell ps -A 2>/dev/null | grep -c -E "libusque|libawg" || true; }

adb install -r "$APK" || exit 1
adb shell appops set $P ACTIVATE_VPN allow
# no system questions over the screens the test taps on
adb shell pm grant $P android.permission.POST_NOTIFICATIONS 2>/dev/null
adb shell dumpsys deviceidle whitelist +$P >/dev/null
RU=0
if [ "$API" -ge 33 ]; then adb shell cmd locale set-app-locales $P --user 0 --locales ru-RU; RU=1; fi
t() { [ $RU = 1 ] && echo "$1" || echo "$2"; }
adb shell am start -W -n $P/.MainActivity; sleep 4; shot first
tap "$(t Подключиться Connect)"; LOGO="$xy"
sleep 2; shot account
wait_for SCAN 60 && { sleep 3; shot scan; }
wait_for ON 200
for i in $(seq 1 60); do log | grep -q "AmneziaWG account: created" && break; sleep 1; done
adb root; adb wait-for-device; sleep 2
adb shell input tap $LOGO; sleep 4
tap "$(t Настройки Settings)"; sleep 2; tap "$(t Протокол Protocol)"; sleep 1; tap AmneziaWG; sleep 1
tap "$(t 'Сохранить и проверить' 'Save and check')"; sleep 45; log | grep -v Scan:
# the program by itself, with the app's own user id and as root
U=$(adb shell dumpsys package $P | tr -d '\r' | grep -m1 -oE 'userId=[0-9]+|appId=[0-9]+' | cut -d= -f2)
B=$(adb shell pm path $P | tr -d '\r' | head -1 | sed 's/package://; s/base.apk//')lib/x86_64/libawg.so
adb shell ls -la $B
adb shell $B genkey | head -c 60; echo
adb shell "for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25; do cp /data/data/$P/no_backup/core/wm-*.json /data/local/tmp/ 2>/dev/null; sleep 1; done; ls -la /data/local/tmp"
for f in $(adb shell 'grep -l socks /data/local/tmp/wm-*.json' | tr -d '\r' | head -1); do
  adb shell cat $f | sed 's/"private_key":"[^"]*"/"private_key":"x"/; s/0x[0-9a-f]*/0x/'; echo
  adb shell input tap $LOGO; sleep 4
  adb shell "sed -i 's/\"log_level\":\"error\"/\"log_level\":\"verbose\"/' $f; timeout 12 $B run -c $f 2>&1 | cut -c1-300 | head -60"
done
adb logcat -d | grep -iE "avc|awg|seccomp|SIGSYS" | tail -20
exit 1
