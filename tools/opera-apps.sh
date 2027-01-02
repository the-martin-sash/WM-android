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
big() { # bytes in 12 s, over plain HTTP
  adb shell "(printf 'GET $2 HTTP/1.0\r\nHost: $1\r\n\r\n'; sleep 12) | timeout 13 nc $1 80 2>/dev/null | wc -c" | tr -d '\r'
}
rx() { log >/dev/null; adb shell cat /proc/net/dev | tr -d '\r' | awk '/tun/{print $2}' | head -1; }
see() { adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml | tr '>' '\n' | grep -oE '(text|content-desc)="[^"]{3,}"' | sort -u | head -40 | tr '\n' ';'; }
web() { # the page in Chrome, as a person would open it
  adb shell am start -a android.intent.action.VIEW -d "'$2'" com.android.chrome >/dev/null 2>&1; sleep 12
  for b in "Use without an account" "No thanks" "Got it"; do adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml | grep -q "\"$b\"" && { tap "$b"; sleep 6; }; done
  adb shell am start -a android.intent.action.VIEW -d "'$2'" com.android.chrome >/dev/null 2>&1; sleep 15
  adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml | grep -qi "reject all" && { tap "Reject all|Reject all.*"; sleep 10; }
  shot "$1-$3-1"; a="$(rx)"; adb shell input tap 540 560; sleep 20; b="$(rx)"; shot "$1-$3-2"
  say "$1: $3: $(((b - a) / 1024)) KB in 20 s; on the screen: $(see)"
}
apps() {
  say "== $1: $(log | sed -n 's/^ *\(exit=.*\)/\1/p' | head -1)"
  mt "$1"
  for h in www.youtube.com i.ytimg.com youtubei.googleapis.com redirector.googlevideo.com; do say "$1: $h: $(page $h /generate_204)"; done
  # a large file from Google's own servers, and one from elsewhere
  for u in "dl.google.com /android/repository/platform-tools-latest-linux.zip" "speedtest.tele2.net /10MB.zip"; do
    say "$1: $u: $(big $u)"
  done
  web "$1" "https://m.youtube.com/watch?v=aqz-KE-bpKQ" watch
  web "$1" "https://www.youtube.com/embed/aqz-KE-bpKQ?autoplay=1&mute=1" embed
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
tap "Settings|Настройки"; sleep 2; adb shell input swipe 500 1600 500 500 400; sleep 2; tap "Opera mode|Режим Opera"; sleep 1
adb shell input keyevent BACK; sleep 2; tap Opera; sleep 3; on 150; sleep 3
apps opera
log | tail -40
exit 0
