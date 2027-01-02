#!/usr/bin/env bash
# The built APK on an emulator against the real WARP: connect, traffic of
# other apps, a killed core, a lost network, turning off.
#   emulator-test.sh <apk> <folder for screenshots> [<the same as an old test build, and an app that opens magnet links>]
set -uo pipefail
adb() { timeout 240 "$(type -P adb)" "$@"; } # nothing may hang for good
APK="$1"; OUT="$2"; OLD="${3:-}"; MAGNET="${4:-}"; P=app.wm.android; mkdir -p "$OUT"
API="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
bad=0; N=0
say() { echo "[$(date +%T)] $*"; }
ok() { if eval "$2"; then say "ok    $1"; else say "FAIL  $1"; bad=1; fi; }
shot() { N=$((N+1)); adb exec-out screencap -p > "$OUT/$(printf %02d $N)-$1.png"; }
state() { adb shell dumpsys activity service $P/.WmService | tr -d '\r' | sed -n 's/^ *stage=//p' | head -1; }
log() { adb shell dumpsys activity service $P/.WmService | tr -d '\r' | sed -n '/stage=/,$p'; }
chosen() { log | sed -n "s/^ *exit=\([A-Z]*\) .*/\1/p"; } # reads to the end: a pipe cut short counts as a failure here
wait_for() { # stages seconds
  for i in $(seq 1 $(($2 * 2))); do s="$(state)"; for w in $1; do [ "$s" = "$w" ] && return 0; done; sleep 0.4; done
  say "waited for '$1', it is '$(state)'"; return 1
}
trace() { # [site] [seconds]; as the shell user, whose traffic goes through the VPN
  timeout 40 adb shell "(printf 'GET /cdn-cgi/trace HTTP/1.0\r\nHost: ${1:-www.cloudflare.com}\r\n\r\n'; sleep ${2:-4}) | nc ${1:-www.cloudflare.com} 80" 2>&1 | tr -d '\r'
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
reach() { # the same lower on a long page
  for i in 1 2 3 4 5 6; do
    adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml > /tmp/u.xml
    grep -qF "text=\"$1\"" /tmp/u.xml && break
    adb shell input swipe 500 1400 500 700 500; sleep 2
  done
  # at the very edge a tap lands on Android's own buttons
  y="$(tr '>' '\n' < /tmp/u.xml | grep -F "text=\"$1\"" | head -1 | grep -oE '\]\[[0-9]+,[0-9]+' | cut -d, -f2)"
  [ "${y:-0}" -gt 1700 ] && { adb shell input swipe 500 1200 500 800 500; sleep 2; }
  tap "$1"
}
trace_as() { # the same as another app, by its uid (needs root)
  printf '%s\n' "(printf 'GET /cdn-cgi/trace HTTP/1.0\r\nHost: www.cloudflare.com\r\n\r\n'; sleep 4) | nc www.cloudflare.com 80" > /tmp/t.sh
  adb push /tmp/t.sh /data/local/tmp/t.sh >/dev/null; adb shell chmod 755 /data/local/tmp/t.sh
  adb shell su "$1" sh /data/local/tmp/t.sh 2>&1 | tr -d '\r'
}
fate() { echo "----- what Android did to WM"; adb logcat -b all -d | grep -E "am_kill|am_proc_died|am_crash|am_anr|ActivityManager: (Killing|Process|Force)|FATAL EXCEPTION|libc *: Fatal|lowmemorykiller" | grep -E "$P|FATAL" | tail -30 | cut -c1-250; adb logcat -d | grep -E "ActivityTaskManager|WindowManager" | grep -E "$P|HOME" | tail -12 | cut -c1-250; echo "-----"; }
has_tun() { adb shell ip addr | grep -q "10.255.255.1"; }
core() { adb shell ps -A 2>/dev/null | grep -c -E "libusque|libawg" || true; }

adb install -r "$APK" || exit 1
adb shell appops set $P ACTIVATE_VPN allow
# no system questions over the screens the test taps on
adb shell settings put global hide_error_dialogs 1 # "Pixel Launcher isn't responding"
adb shell pm grant $P android.permission.POST_NOTIFICATIONS 2>/dev/null
adb shell dumpsys deviceidle whitelist +$P >/dev/null
RU=0
if [ "$API" -ge 33 ]; then adb shell cmd locale set-app-locales $P --user 0 --locales ru-RU; RU=1; fi
t() { [ $RU = 1 ] && echo "$1" || echo "$2"; }
adb shell am start -W -n $P/.MainActivity; sleep 4
adb shell dumpsys window | grep -q "Application Not Responding" && { adb shell input keyevent BACK; sleep 2; }
shot first
# a fresh emulator is slow at first, and a dump of its screen may fail
for i in 1 2 3 4 5 6; do
  adb shell uiautomator dump /sdcard/u.xml 2>&1 | tail -1; adb shell cat /sdcard/u.xml | grep -q "$(t Подключиться Connect)" && break
  say "not yet: $(adb shell dumpsys window | grep -m1 mCurrentFocus)"
  [ $i = 1 ] && fate
  # once more by hand, as a user would
  [ $i = 3 ] && adb shell am start -W -n $P/.MainActivity; sleep 5
done
tap "$(t Подключиться Connect)"; LOGO="$xy"
[ -n "$LOGO" ] || { say "the emulator does not show WM"; exit 1; }
sleep 2; shot account
wait_for SCAN 60 && { sleep 3; shot scan; }
ok "connects on the first tap" 'wait_for ON 200'; sleep 2; shot on
T="$(trace)"; echo "$T" | grep -E '^(HTTP|ip|warp|colo|loc|[Ll]ocation)|rror|nc:'
ok "another app's traffic goes through WARP" 'echo "$T" | grep -q "warp=on"'
trace6() { # over IPv6 only, to an address: names are not the question here
  adb shell "(printf 'GET /cdn-cgi/trace HTTP/1.0\r\nHost: www.cloudflare.com\r\n\r\n'; sleep 4) | nc -6 2606:4700:4700::1111 80" 2>&1 | tr -d '\r'
}
if [ "$API" -ge 30 ]; then
  T6="$(trace6)"; echo "$T6" | grep -E "^(HTTP|ip|warp)|nc:"
  ok "IPv6 of another app goes through WARP" 'echo "$T6" | grep -q "warp=on" && echo "$T6" | grep -qE "^ip=.*:"'
  ok "apps prefer IPv6" 'echo "$T" | grep -qE "^ip=.*:"'
fi
ok "IPv6 works in the tunnel" 'log | grep -q "IPv6 in the tunnel: works"'
for i in $(seq 1 30); do log | grep -q "AmneziaWG account: created" && break; sleep 1; done
ok "makes the spare account through the tunnel" 'log | grep -q "Spare account: created"'
adb exec-out dumpsys notification --noredact | grep -A25 "pkg=$P" | grep -m2 -E "android.title|usesChrono" || true
ok "makes the AmneziaWG account too" 'log | grep -q "AmneziaWG account: created"'
ROOT=0
if adb root >/dev/null 2>&1; then ROOT=1
  adb wait-for-device; sleep 2
  say "killing usque"; adb shell 'kill -9 $(pidof libusque.so)'
  sleep 6
  ok "notices the dead core" 'log | grep -q "Link lost: usque stopped"'
  ok "connects again" 'wait_for ON 60'
  ok "WARP again" 'trace | grep -q "warp=on"'
fi
if [ "$API" -ge 30 ]; then
  say "airplane mode"; adb shell cmd connectivity airplane-mode enable
  ok "sees the lost network" 'wait_for NONET 30'; shot nonet
  ok "the VPN stays up and holds the apps" 'adb shell ip addr | grep -q "10.255.255.1"'
  adb shell cmd connectivity airplane-mode disable
  ok "connects by itself once the network is back" 'wait_for ON 90'
  ok "WARP after the network change" 'trace | grep -q "warp=on"'
fi
log > "$OUT/log.txt"
adb shell input tap $LOGO
sleep 4; shot off
ok "turned off" '[ -z "$(state)" ] || [ "$(state)" = OFF ]'
ok "the VPN interface is gone" '! adb shell ip addr | grep -q "10.255.255.1"'
ok "no core is left" '[ "$(core)" = 0 ]'
tap "$(t Подключиться Connect)"
ok "second connection needs no scan" 'wait_for ON 30'
adb shell input tap $LOGO; sleep 3
# --- IPv6 closed and open again, while connected
if [ "$API" -ge 30 ]; then
  adb shell input tap $LOGO; ok "connects before the IPv6 switch" 'wait_for ON 40'
  tap "$(t Настройки Settings)"; sleep 2; tap "$(t 'IPv6 в туннеле' 'IPv6 in the tunnel')"; sleep 3; shot ipv6-off
  ok "no IPv6 at all when switched off" '! trace6 | grep -q "warp="'
  ok "IPv4 goes on" 'trace | tee /tmp/c | grep -q "warp=on" && ! grep -qE "^ip=.*:" /tmp/c'
  tap "$(t 'IPv6 в туннеле' 'IPv6 in the tunnel')"; sleep 3
  ok "IPv6 is back" 'trace6 | grep -q "warp=on"'
  adb shell input keyevent BACK; sleep 1; adb shell input tap $LOGO; sleep 3
fi
# --- the pause switch
if [ "$API" -ge 30 ]; then
  tap "$(t 'Пауза при обрыве' 'Pause on a lost link')"; PAUSE="$xy"; sleep 1; shot pause-off
  adb shell input tap $LOGO; ok "connects with the pause off" 'wait_for ON 40'
  adb shell cmd connectivity airplane-mode enable; sleep 4
  ok "the apps wait at first" has_tun
  sleep 10; shot direct
  ok "after 10 s they go directly" '! has_tun'
  adb shell input tap $PAUSE; sleep 3; shot paused-again
  ok "the switch works during a drop" has_tun
  adb shell cmd connectivity airplane-mode disable
  ok "connects after it" 'wait_for ON 90'
  for i in 1 2 3; do trace > /tmp/c; grep -q "warp=on" /tmp/c && break; say "request $i: $(head -c 300 /tmp/c)"; log | tail -3; sleep 2; done
  ok "traffic goes through WARP after it" 'grep -q "warp=on" /tmp/c'
  adb shell input tap $LOGO; sleep 3
fi
adb shell dumpsys window | grep mCurrentFocus | grep -q "$P" || { say "WM is not on the screen"; fate; adb shell am start -W -n $P/.MainActivity; sleep 3; }
# --- torrent clients go around the tunnel by themselves
if [ $ROOT = 1 ] && [ "$API" -ge 30 ] && [ -n "$MAGNET" ]; then
  adb install -r "$MAGNET" >/dev/null
  UID_M="$(adb shell dumpsys package app.wm.magnet | tr -d '\r' | grep -m1 -oE '(userId|appId)=[0-9]+' | cut -d= -f2)"
  adb shell input tap $LOGO; ok "connects beside a torrent client" 'wait_for ON 40'; sleep 1; shot main-torrents
  ok "the torrent client goes around the tunnel" 'trace_as $UID_M | tee /tmp/c | grep -q "warp=off"'; grep -E "^(HTTP|warp)|rror" /tmp/c
  ok "the others go through it" 'trace | grep -q "warp=on"'
  tap "$(t Приложения Apps)"; sleep 3; shot apps-torrents
  tap "$(t 'Торренты напрямую' 'Torrents around the tunnel')"; sleep 1; adb shell input keyevent BACK; sleep 4
  ok "with the switch off it goes through the tunnel" 'trace_as $UID_M | grep -q "warp=on"'
  tap "$(t Приложения Apps)"; sleep 3; tap "$(t 'Торренты напрямую' 'Torrents around the tunnel')"; sleep 1; adb shell input keyevent BACK; sleep 2
  adb uninstall app.wm.magnet >/dev/null; adb shell input tap $LOGO; sleep 3
fi
# --- apps, chosen while connected
UID_C="$(adb shell dumpsys package com.android.chrome | tr -d '\r' | grep -m1 -oE 'userId=[0-9]+|appId=[0-9]+' | cut -d= -f2)"
tap "$(t Приложения Apps)"; ROW="$xy"; sleep 2; shot apps-all; adb shell input keyevent BACK; sleep 1
if [ $ROOT = 1 ] && [ -n "$UID_C" ] && [ "$API" -ge 30 ]; then
  say "Chrome is uid $UID_C"
  adb shell input tap $LOGO; ok "connects before the choice of apps" 'wait_for ON 40'
  adb shell input tap $ROW; sleep 3
  tap "$(t 'Все, кроме выбранных' 'All except the chosen ones')"; sleep 3
  tap "$(t 'Найти приложение' 'Find an app')"; sleep 1; adb shell input text chrome; sleep 2
  tap Chrome; sleep 1; shot apps-except
  adb shell input keyevent BACK; sleep 1 # the keyboard
  adb shell input keyevent BACK; sleep 3
  ok "stays connected" '[ "$(state)" = ON ]'
  ok "a chosen app goes around" 'trace_as $UID_C | tee /tmp/c | grep -q "warp=off"'; grep -E "^(HTTP|warp)|rror" /tmp/c
  ok "the others through the tunnel" 'trace | grep -q "warp=on"'
  adb shell input tap $ROW; sleep 3
  tap "$(t 'Только выбранные' 'Only the chosen ones')"; sleep 1; shot apps-only; adb shell input keyevent BACK; sleep 3; shot main-only
  ok "only the chosen app through the tunnel" 'trace_as $UID_C | grep -q "warp=on"'
  ok "the others around it" 'trace | grep -q "warp=off"'
  adb shell input tap $ROW; sleep 3
  tap "$(t 'Все через туннель' 'All through the tunnel')"; sleep 1; adb shell input keyevent BACK; sleep 3
  ok "all through the tunnel again" 'trace | grep -q "warp=on"'
  adb shell input tap $LOGO; sleep 3
fi
# --- MASQUE blocked altogether
block() { for n in 162.159.198.0/24 162.159.199.0/24; do adb shell iptables -w "$1" OUTPUT -d $n -j DROP; done; }
if [ $ROOT = 1 ] && [ "$API" -ge 30 ]; then
  log > "$OUT/log.txt"
  block -I
  adb shell input tap $LOGO; T0=$(date +%s)
  ok "falls back to AmneziaWG" 'wait_for ON 240 && log | grep "Connected:" | tail -1 | grep -q AmneziaWG'
  say "it took $(($(date +%s) - T0)) s"; sleep 1; shot awg
  ok "traffic goes through WARP over AmneziaWG" 'trace | grep -q "warp=on"'
  log | grep -vE "Scan: "; adb shell input tap $LOGO; sleep 3; adb shell input tap $LOGO
  ok "the next time AmneziaWG is the first" 'wait_for ON 30'
  [ "$(state)" = ON ] || { log | grep -v "Scan: " | tail -12; wait_for ON 240; }
  block -D
  adb shell input keyevent HOME; sleep 2; adb shell am start -n $P/.MainActivity >/dev/null
  for i in $(seq 1 40); do log | grep "Connected:" | tail -1 | grep -q "HTTP/" && break; sleep 1; done
  ok "returns to MASQUE once it is open" 'log | grep "Connected:" | tail -1 | grep -q "HTTP/" && wait_for ON 20'
  ok "traffic after the return" 'trace | grep -q "warp=on"'
  adb shell input tap $LOGO; sleep 3
fi
# --- mobile data that lets nothing through: the advice comes at once, and HTTP/3 is first after data off and on
if [ $ROOT = 1 ] && [ "$API" -ge 30 ]; then
  screen() { adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml; }
  adb shell svc wifi disable; sleep 6
  adb shell input tap $LOGO; ok "connects on mobile data" 'wait_for ON 200'; adb shell input tap $LOGO; sleep 3
  block -I
  adb shell input tap $LOGO; sleep 3; shot mobile-known; sleep 13; shot mobile-stuck
  # the logo moves, and a dump needs a screen that stands still: the button is where the picture shows it
  adb shell svc data disable; ok "mobile data off in the middle of it" 'wait_for NONET 30'; sleep 1; shot mobile-back
  ok "asks to turn mobile data on again" 'screen | grep -qE "включите мобильные данные обратно|turn mobile data on again"'
  adb shell svc data enable
  ok "AmneziaWG on stuck mobile data" 'wait_for ON 240'
  log | grep -E "HTTP/|AmneziaWG|Mobile" | tail -12
  adb shell svc data disable; ok "sees that mobile data is off" 'wait_for NONET 30'; sleep 1; shot mobile-off
  block -D; adb shell svc data enable
  ok "connects when it is on again" 'wait_for ON 90'
  ok "over HTTP/3 at once" 'log | grep "Connected:" | tail -1 | grep -q "HTTP/3" && log | grep "Mobile data is new" >/dev/null'
  log | tail -8
  adb shell input tap $LOGO; sleep 3; adb shell svc wifi enable; sleep 8
fi
# --- the scanner by hand
tap_first() { adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml > /tmp/u.xml
  name="$(grep -oE 'text="[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+:[0-9]+"' /tmp/u.xml | head -1 | cut -d'"' -f2)"; [ -n "$name" ] && tap "$name"; }
tap "$(t Настройки Settings)"; sleep 2; tap "$(t Сканер Scanner)"; sleep 2; shot scanner
tap HTTP/2; sleep 1; tap "$(t Начать Start)"; sleep 22; shot scanner-h2
tap AmneziaWG; sleep 1; tap "$(t Начать Start)"; sleep 20; shot scanner-awg
ok "the scanner finds AmneziaWG addresses" tap_first; sleep 1
tap "$(t 'Подключиться через этот' 'Connect through this one')"
ok "connects through the chosen address" 'wait_for ON 120 && log | grep "Connected:" | tail -1 | grep -qF "AmneziaWG $name"'; log | grep -v "Scan: " | tail -20; sleep 1; shot awg-manual
tap "$(t Настройки Settings)"; sleep 2; shot settings-manual
tap "$(t 'Адрес и порт' 'Address and port')"; sleep 1; shot address; adb shell input keyevent BACK; sleep 1
tap "$(t Протокол Protocol)"; sleep 1; shot protocol; adb shell input keyevent BACK; sleep 1
tap "$(t 'Сканировать заново' 'Scan again')"; sleep 5
ok "a new scan returns to the automatic choice" 'wait_for ON 90 && log | grep "Connected:" | tail -1 | grep -q "HTTP/3"'
adb shell input tap $LOGO; sleep 3
# --- the tile
if [ "$API" -ge 30 ]; then
  adb shell cmd statusbar add-tile $P/.WmTile; sleep 1; adb shell cmd statusbar expand-settings; sleep 3
  adb shell cmd statusbar click-tile $P/.WmTile
  ok "the tile connects" 'wait_for ON 40'; sleep 2; shot tile
  adb shell cmd statusbar click-tile $P/.WmTile; sleep 4
  ok "the tile turns off" '[ -z "$(state)" ] || [ "$(state)" = OFF ]'
  adb shell cmd statusbar collapse; sleep 2
fi
tap "$(t Настройки Settings)"; sleep 2; shot settings
tap SNI; sleep 2; shot sni; adb shell input keyevent BACK; sleep 1
tap "$(t 'Обмен ключами' 'Key exchange')"; sleep 2; shot keys
tap "$(t 'Постквантовый X25519MLKEM768' 'Post-quantum X25519MLKEM768')"; sleep 1
tap "$(t 'Сохранить и проверить' 'Save and check')"
ok "connects with the post-quantum exchange" 'wait_for ON 60'; sleep 1; shot pq
adb shell input tap $LOGO; sleep 3
# --- WARP+ key and new versions
tap "$(t Настройки Settings)"; sleep 2; reach "$(t 'Ключ WARP+' 'WARP+ key')"; sleep 2
adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1
adb shell input tap $(adb shell cat /sdcard/u.xml | grep -oE '<node[^>]*class="android.widget.EditText"[^>]*>' | sed -E 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/' | awk '{print int(($1+$3)/2), int(($2+$4)/2)}'); sleep 2
adb shell input text aaaaaaaa-bbbbbbbb-cccccccc; sleep 2
tap "$(t 'Проверить и включить' 'Check and use')"; sleep 12; shot license
adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1
ok "a wrong WARP+ key is refused" 'adb shell cat /sdcard/u.xml | grep -qE "не принял этот ключ|did not take this key"'
adb shell dumpsys input_method | grep -q "mInputShown=true" && { adb shell input keyevent BACK; sleep 1; }
adb shell input keyevent BACK; sleep 1; reach "$(t 'Проверить новую версию' 'Check for a new version')"; sleep 8; shot updates
adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1
ok "looks for a new version" 'adb shell cat /sdcard/u.xml | grep -qE "самая новая версия|Есть новая версия|newest version|There is a new version"'
reach "$(t 'О приложении' About)"; sleep 2; shot about
adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1
ok "the About page names the developer" 'adb shell cat /sdcard/u.xml | grep -q the_martin'
tap "$(t 'Поддержать через CloudTips' 'Support through CloudTips')"; sleep 4
shot donate
adb logcat -d | grep "START u0.*VIEW" | tail -1 | cut -c1-250 | tee /tmp/view.txt # the browser may put its own first page in front
ok "the donation button opens the page" 'grep -q "dat=https://pay.cloudtips.ru/" /tmp/view.txt'
adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 2
adb shell input keyevent BACK; sleep 1
adb shell input keyevent BACK; sleep 1
tap "$(t Подключиться Connect)"; wait_for ON 60; log > "$OUT/log2.txt"
adb logcat -d > "$OUT/logcat.txt"
ok "no crash" '! grep -A15 "FATAL EXCEPTION" "$OUT/logcat.txt" | grep "$P"'
# --- update of the app and start with the phone
adb install -r "$APK" >/dev/null
ok "comes back after an update of the app" 'wait_for ON 60'
# --- an account as a file
adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 3
tap "$(t Настройки Settings)"; sleep 2; reach "$(t 'Поделиться аккаунтом' 'Share an account')"; sleep 2; shot share
tap "$(t 'Создать и отправить' 'Create and send')"
for i in $(seq 1 20); do log | grep -q "Account to share: created" && break; sleep 1; done; sleep 3; shot share-send
ok "makes an account to share" 'log | grep -q "Account to share: created"'
ok "Android asks what to send it with" 'adb shell dumpsys activity activities | grep -qiE "ResumedActivity.*(chooser|resolver)"'
adb shell input keyevent BACK; sleep 2; shot share-made
# the same file, as another phone would open it
take() { adb shell am start -W -a android.intent.action.VIEW -t application/json -d content://$P.files/share/WM-account.json -n $P/.MainActivity >/dev/null; sleep 3; }
take; shot take; tap "$(t Отменить Cancel)"; sleep 2
ok "nothing is loaded without a yes" '! log | grep -q "loaded from a file"'
take; tap "$(t Загрузить Load)"; sleep 3
ok "the account from the file connects" 'log | grep -q "loaded from a file" && wait_for ON 90'
take; tap "$(t Загрузить Load)"; sleep 2
ok "the same file changes nothing" '[ "$(log | grep -c "loaded from a file")" = 1 ]'
ok "no crash with files" '! adb logcat -d | grep -A15 "FATAL EXCEPTION" | grep "$P"'
adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 3; adb shell input tap $LOGO; sleep 4
if [ "$API" -ge 30 ]; then
  tap "$(t Настройки Settings)"; sleep 2
  tap "$(t 'Подключать при включении телефона' 'Connect when the phone starts')"; sleep 1; shot autostart
  adb shell appops get $P ACTIVATE_VPN
  # as the power menu does it; "adb reboot" skips the shutdown, and Android loses what it has not written yet
  say "restarting the phone"; adb shell svc power reboot; sleep 25; adb wait-for-device
  for i in $(seq 1 90); do [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 2; done
  ok "connects after the phone has started" 'wait_for ON 150'
  [ "$(state)" = ON ] || { adb shell appops get $P | head; adb shell dumpsys package $P | grep -E "stopped=|BOOT"; adb logcat -d | grep -E "app\.wm|WmService|BOOT_COMPLETED" | cut -c1-250 | tail -40; }
  for i in 1 2 3 4; do trace > /tmp/boot; grep -q "warp=on" /tmp/boot && break; say "request $i after the start: $(head -c 200 /tmp/boot)"; sleep 4; done
  ok "traffic goes through WARP then" 'grep -q "warp=on" /tmp/boot'; log | tail -4
fi
# --- other ways out to the internet
where() { trace "" 6 | sed -n 's/^loc=//p'; }
udp() { # bytes of the answer to a DNS question asked over UDP by another app
  [ "$API" -ge 30 ] || { echo 0; return; }
  # nc does not end by itself here; what has come by then is counted
  timeout 12 adb shell "(printf '\\022\\064\\001\\000\\000\\001\\000\\000\\000\\000\\000\\000\\007example\\003com\\000\\000\\001\\000\\001'; sleep 3) | timeout 5 nc -u 9.9.9.9 53 | wc -c" 2>/dev/null | tr -d '\r '
}
go_out() { tap "$1"; sleep 2; } # a part of the switch on the main screen; the tunnel is renewed at once
adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 3
[ "$(state)" = ON ] || adb shell input tap $LOGO
wait_for ON 90; sleep 2; HOME_="$(where)"; say "at home: $HOME_, UDP: $(udp)"
shot exit-home
go_out "$(t 'WARP в квадрате' 'WARP squared')"
ok "WARP inside WARP connects" 'wait_for ON 120'; sleep 6; shot on-warp
W="$(where)"; say "sites see $W"
ok "the country is another one" '[ -n "$W" ] && [ "$W" != "$HOME_" ]'
[ "$API" -ge 30 ] && ok "UDP goes through it" '[ "$(udp)" -gt 30 ]'
if [ $ROOT = 1 ]; then
  # the exit is either AmneziaWG's program or the usque that was started with WM_VIA
  adb shell 'su 0 sh -c "for p in \$(pidof libawg.so) \$(grep -l WM_VIA /proc/[0-9]*/environ 2>/dev/null | cut -d/ -f3); do kill -9 \$p; done"'; sleep 3
  ok "a killed exit comes back" 'wait_for ON 90'; sleep 2
  ok "still abroad" '[ -n "$(where)" ] && [ "$(where)" != "$HOME_" ]'
fi
# WARP²: the Opera mode is gone; an exit country can be chosen
tap "$(t Настройки Settings)"; sleep 2
adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1
ok "the Opera mode is gone from settings" '! adb shell cat /sdcard/u.xml | grep -qE "Режим Opera|Opera mode"'
adb shell input keyevent BACK; sleep 2
tap "$(t 'Страна выхода' 'Exit country')"; sleep 2; shot warp2-country
tap "$(t Германия Germany)"; sleep 3  # picking applies and closes the sheet
ok "connects with a chosen country" 'wait_for ON 150 && [ "$(chosen)" = WARP ]'; sleep 4; say "chose DE, sites see $(where)"; log | grep "gateways:" | tail -2
tap "$(t 'Страна выхода' 'Exit country')"; sleep 2; tap "$(t Автоматически Automatically)"; sleep 3
ok "back to automatic country" 'wait_for ON 120 && [ "$(chosen)" = WARP ]'

# --- help, and Tor: a button from the settings, its country, the offer when WARP is blocked
page() { adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml; }
tap "$(t Справка Help)"; sleep 2; shot help
ok "help opens" 'page | grep -qE "Какое подключение выбрать|Which connection to choose"'
adb shell input keyevent BACK; sleep 2
ok "no Tor button at first" '! page | grep -q "text=\"Tor\""'
tap "$(t Настройки Settings)"; sleep 2; reach "$(t 'Режим Tor' 'Tor mode')"; sleep 1; shot tor-setting
ok "no Psiphon in the settings" '! page | grep -q "Psiphon"'
adb shell input keyevent BACK; sleep 2
ok "a Tor button appears" 'page | grep -q "text=\"Tor\""'; shot main-tor
tap "$(t Настройки Settings)"; sleep 2; reach "$(t 'Режим Tor' 'Tor mode')"; sleep 1; adb shell input keyevent BACK; sleep 2
ok "and goes away" '! page | grep -q "text=\"Tor\""'
go_out WARP; wait_for ON 60
if [ $ROOT = 1 ]; then
  adb shell input tap $LOGO; sleep 3
  # everything WARP needs is closed: MASQUE and AmneziaWG; Tor's own ways stay open
  # Cloudflare's addresses for WARP; over IPv6 nothing at all
  NETS="162.159.192.0/22 162.159.196.0/22 188.114.96.0/22"
  for n in $NETS; do adb shell iptables -w -I OUTPUT -d $n -j DROP; done; adb shell ip6tables -w -I OUTPUT -j DROP
  # the logo moves here, and a dump needs a screen that stands still
  adb shell settings put global animator_duration_scale 0; sleep 1; adb shell am force-stop $P; timeout 30 adb shell am start -n $P/.MainActivity >/dev/null; sleep 6
  adb shell input tap $LOGO; sleep 66; shot tor-offer
  ok "a minute without WARP brings the offer of Tor" '[ "$(state)" != ON ] && page | grep -qE "Попробовать через Tor|Try Tor"'
  ok "the notification has it too" 'adb shell dumpsys notification --noredact | grep -qE "попробовать через Tor|to try Tor"'
  reach "$(t 'Попробовать через Tor' 'Try Tor')"; sleep 4; shot tor-try
  ok "the offer chooses Tor" '[ "$(chosen)" = TOR ]'
  adb shell settings put global animator_duration_scale 1
  T0=$(date +%s)
  # volunteers' proxies: how long it takes is not up to WM, so this one is only told
  if wait_for ON 420; then
    say "Tor connects after $(($(date +%s) - T0)) s"; sleep 8; shot on-tor
    O="$(trace "" 20)"; echo "$O" | grep -E "^(HTTP|ip|loc|warp)|nc:"
    ok "another app goes through Tor" 'echo "$O" | grep -q "^loc=T1"'
    [ "$API" -ge 30 ] && ok "UDP does not leave past Tor" '[ "$(udp)" -lt 13 ]'
    tap "$(t 'Страна выхода' 'Exit country')"; sleep 2; shot tor-country
    tap "$(t Германия Germany)"; ok "Tor with a chosen country" 'sleep 3; wait_for ON 240'; sleep 8; shot on-tor-de; say "$(log | grep "exit=")"
  else say "Tor did not connect here"; fi
  log | grep "Tor" | tail -14 | cut -c1-230
  for n in $NETS; do adb shell iptables -w -D OUTPUT -d $n -j DROP; done; adb shell ip6tables -w -D OUTPUT -j DROP
  adb shell input tap $LOGO; sleep 4
  ok "no Tor is left behind" '[ -z "$(adb shell pidof libtor.so)" ] && [ -z "$(adb shell pidof libsnowflake.so)" ]'
  go_out WARP; adb shell input tap $LOGO
fi
# the exit may come back in the very second of the tap: then the button is gone, and the switch is there
wait_for ON 60; [ "$(chosen)" = CLOUDFLARE ] || go_out WARP
ok "back to Cloudflare" 'wait_for ON 60 && [ "$(chosen)" = CLOUDFLARE ]'; sleep 2
ok "at home again" '[ "$(where)" = "$HOME_" ]'
[ "$API" -ge 30 ] && ok "IPv6 is back" 'trace6 | grep -q "warp=on"'
log | tail -25
# --- WM updates itself from the newest test build on GitHub
look() { adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml; }
if [ -n "$OLD" ]; then
  NEWEST="$(curl -fsS "https://api.github.com/repos/the-martin-sash/WM-android/releases?per_page=30" -H "Authorization: Bearer ${GH_TOKEN:-}" | python3 -c '
import json,sys
print(max(((int(r["tag_name"][5:]), r["name"]) for r in json.load(sys.stdin) if r["tag_name"].startswith("test-")), default=(0,""))[1])')"
  MINE="$(adb shell dumpsys package $P | tr -d '\r' | sed -n 's/^ *versionName=//p' | head -1)"
  say "newest on GitHub: $NEWEST; here $MINE"
  adb install -r "$OLD" >/dev/null; sleep 5
  adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 3
  [ "$(state)" = ON ] || adb shell input tap $LOGO
  ok "the old build connects" 'wait_for ON 90'
  tap "$(t Настройки Settings)"; sleep 2
  reach "$(t 'Проверить новую версию' 'Check for a new version')"; sleep 12
  adb shell input keyevent BACK; sleep 2; shot update-main
  NAME="$(look | grep -oE 'text="(Вышла версия [^"]*|Version [^"]* is out)"' | head -1 | cut -d'"' -f2)"
  ok "the main screen tells about it: $NAME" '[ -n "$NAME" ]'
  tap "$NAME"; sleep 2; shot update-offer
  was="$(adb shell dumpsys package $P | tr -d '\r' | grep -m1 lastUpdateTime)"
  [ "$API" -ge 26 ] || adb shell settings put secure install_non_market_apps 1
  tap "$(t Обновить Update)"; sleep 2
  if [ "$API" -ge 26 ]; then
    shot update-allow
    ok "asks for the permission first" 'look | grep -qE "Нужно разрешение Android|Android needs your permission"'
    tap "$(t 'Открыть настройки Android' 'Open Android settings')"; sleep 3; shot update-android
    adb shell appops set $P REQUEST_INSTALL_PACKAGES allow; sleep 1; adb shell input keyevent BACK; sleep 1
  fi
  shot update-loading; asked=0; end=
  for i in $(seq 1 60); do
    [ "$(adb shell dumpsys package $P | tr -d '\r' | grep -m1 lastUpdateTime)" != "$was" ] && { end=installed; break; }
    look > /tmp/s.xml
    grep -qE "не прошёл проверку|did not pass the check" /tmp/s.xml && { end=refused; break; }
    grep -qE "Не удалось скачать|download failed|не установил|did not install" /tmp/s.xml && { end=failed; break; }
    if grep -qE 'package="com[^"]*packageinstaller"' /tmp/s.xml; then
      [ $asked = 0 ] && { asked=1; say "Android asks"; shot update-ask; }
      b="$(python3 -I - <<'PY'
import re
t=open('/tmp/s.xml',encoding='utf8').read()
for n in re.findall(r'<node[^>]*>',t):
    if re.search(r'text="(update|install|next|обновить|установить)"',n,re.I) and 'clickable="true"' in n:
        a=list(map(int,re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',n).groups())); print((a[0]+a[2])//2,(a[1]+a[3])//2); break
PY
)"
      [ -n "$b" ] && adb shell input tap $b
    fi
    sleep 1
  done
  say "the end: $end, Android asked: $asked"; sleep 2; shot update-end
  case "$NEWEST" in
    "WM $MINE "*)
      ok "WM has replaced itself" '[ "$end" = installed ]'
      ok "it connects by itself after that" 'wait_for ON 90'
      ok "traffic goes through WARP after the update" 'trace | grep -q "warp=on"'
      sleep 2; adb shell cmd statusbar expand-notifications 2>/dev/null; sleep 2; shot update-done; adb shell cmd statusbar collapse 2>/dev/null
      log | tail -5;;
    *) ok "a build with an older version is refused" '[ "$end" = refused ]'; log | grep "Update:";;
  esac
  adb logcat -d > "$OUT/logcat2.txt"
  ok "no crash in the update" '! grep -A15 "FATAL EXCEPTION" "$OUT/logcat2.txt" | grep "$P"'
fi
fate
echo "----- WM log"; cat "$OUT/log2.txt"
# small copies in the job log
if python3 -c 'import PIL' 2>/dev/null || pip install -q --break-system-packages pillow; then python3 - "$OUT" <<'PY'
import base64,glob,io,sys
from PIL import Image
for f in sorted(glob.glob(sys.argv[1]+'/*.png')):
    try: i=Image.open(f).convert('RGB')
    except Exception as e: print('bad',f,e); continue
    i.thumbnail((420,900)); b=io.BytesIO(); i.save(b,'JPEG',quality=70)
    print('IMG',f.split('/')[-1],base64.b64encode(b.getvalue()).decode())
PY
fi
[ $bad = 0 ] && say "all passed" || say "something failed"
exit $bad
