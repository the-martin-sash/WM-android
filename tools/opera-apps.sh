#!/bin/bash
# Telegram and YouTube, the real apps, through WARP and through Opera.
#   opera-apps.sh <WM apk> <Telegram apk> <folder for screenshots>
WM="$1"; TG="$2"; OUT="$3"; P=app.wm.android; mkdir -p "$OUT"
say() { echo "[$(date +%T)] $*"; }
log() { adb shell dumpsys activity service $P/.WmService | tr -d '\r'; }
state() { log | sed -n 's/^ *stage=\([A-Z]*\).*/\1/p' | head -1; }
shot() { adb exec-out screencap -p > "$OUT/$1.png"; }
tap() { # by the text or the description
  for i in 1 2 3; do
    adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1
    b="$(adb shell cat /sdcard/u.xml | tr '>' '\n' | grep -E "(text|content-desc)=\"($1)\"" | head -1 | grep -oE 'bounds="[^"]*"' | grep -oE '[0-9]+')"
    set -- "$1" $b
    [ -n "$5" ] && { adb shell input tap $((($2 + $4) / 2)) $((($3 + $5) / 2)); return 0; }
    sleep 3
  done; say "no '$1' on the screen"; return 1
}
on() { for i in $(seq 1 "$1"); do [ "$(state)" = ON ] && return 0; sleep 1; done; say "not connected: $(state)"; return 1; }
mt() { # Telegram's first question, from another app on the phone; the answer is 84 bytes or more
  python3 - <<'PY' > /tmp/mt
import struct, sys, time
sys.stdout.buffer.write(b'\xee' * 4 + struct.pack('<iqqiI', 40, 0, int(time.time()) << 32, 20, 0xbe7e8ef1) + bytes(range(16)))
PY
  adb push /tmp/mt /data/local/tmp/mt >/dev/null
  for a in "149.154.167.51 443" "149.154.175.50 443" "149.154.167.91 80" "91.108.56.130 5222"; do
    say "$1: Telegram $a: $(timeout 15 adb shell "(cat /data/local/tmp/mt; sleep 5) | timeout 7 nc $a 2>&1 | wc -c" | tr -d '\r') bytes"
  done
}
page() { adb shell "(printf 'GET $2 HTTP/1.0\r\nHost: $1\r\n\r\n'; sleep 5) | timeout 8 nc $1 80 2>&1 | head -c 200" | tr -d '\r' | head -1; }
apps() {
  say "== $1: $(log | sed -n 's/^ *\(exit=.*\)/\1/p' | head -1)"
  mt "$1"
  for h in www.youtube.com i.ytimg.com youtubei.googleapis.com redirector.googlevideo.com; do say "$1: $h: $(page $h /generate_204)"; done
  adb shell pm clear org.telegram.messenger.web >/dev/null; adb shell am force-stop com.google.android.youtube
  adb shell monkey -p org.telegram.messenger.web -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 10; shot "$1-tg1"
  tap "Start Messaging" && sleep 12; shot "$1-tg2"
  U="$(adb shell dumpsys package org.telegram.messenger.web | tr -d '\r' | grep -m1 -oE '(userId|appId)=[0-9]+' | cut -d= -f2)"
  say "$1: Telegram's connections (01 = open, 02 = being made): $(adb shell cat /proc/net/tcp /proc/net/tcp6 | awk -v u="$U" '$8==u{print $4" "$3}' | sort | uniq -c | tr '\n' ';')"
  adb shell input keyevent HOME
  adb shell am start -a android.intent.action.VIEW -d "https://www.youtube.com/watch?v=aqz-KE-bpKQ" com.google.android.youtube 2>&1 | tail -1; sleep 25; shot "$1-yt-app"
  adb shell input keyevent HOME
  adb shell am start -a android.intent.action.VIEW -d "https://m.youtube.com/watch?v=aqz-KE-bpKQ" com.android.chrome 2>&1 | tail -1; sleep 20; shot "$1-yt-web"
  log | tail -4
  adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 3
}
adb install -r "$WM" || exit 1; adb install -r "$TG" || exit 1
adb root >/dev/null 2>&1; adb wait-for-device; sleep 2
adb shell appops set $P ACTIVATE_VPN allow; adb shell pm grant $P android.permission.POST_NOTIFICATIONS
adb shell pm grant org.telegram.messenger.web android.permission.POST_NOTIFICATIONS 2>/dev/null
adb shell 'echo "chrome --disable-fre --no-default-browser-check --no-first-run" > /data/local/tmp/chrome-command-line'
adb shell settings put global private_dns_mode off
adb shell pm list packages | grep -E "youtube|chrome|telegram"
adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 6
tap "Connect|Подключиться"; on 240 || exit 1; sleep 3
apps warp
tap Opera; sleep 3; on 120; sleep 3
apps opera
adb shell settings put global private_dns_mode opportunistic; sleep 3
apps opera-private-dns
log | tail -40
exit 0
