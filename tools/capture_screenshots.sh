#!/usr/bin/env bash
# Store screenshots on an emulator: main screen, live view, device check.
set -u
PKG=com.quantumbilling.sonarpresence
APK=$(find out -name app-release.apk | head -1)
mkdir -p screenshots
adb install -r "$APK"
adb shell pm grant $PKG android.permission.RECORD_AUDIO
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true
adb shell settings put system screen_off_timeout 600000
adb shell input keyevent KEYCODE_WAKEUP
shot() { sleep "${2:-2}"; adb exec-out screencap -p > "screenshots/$1.png"; echo "saved $1"; }
# Tap the centre of the first view whose text matches (case-insensitive).
# A slow emulator sometimes shows "<app> isn't responding": answer "Wait" first.
tap_text() {
  for i in 1 2 3; do
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null
    adb shell cat /sdcard/ui.xml > ui.xml
    grep -q "isn&apos;t responding\|isn't responding" ui.xml || break
    echo "dismissing ANR dialog"
    b=$(python3 -c "
import re
x=open('ui.xml',encoding='utf-8').read()
m=re.search(r'text=\"Wait\"[^>]*bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"',x)
print((int(m[1])+int(m[3]))//2,(int(m[2])+int(m[4]))//2) if m else print('')")
    [ -n "$b" ] && adb shell input tap $b
    sleep 3
  done
  b=$(python3 - "$1" <<'PY'
import re, sys
xml = open("ui.xml", encoding="utf-8").read()
for m in re.finditer(r'<node [^>]*>', xml):
    n = m.group(0)
    t = re.search(r' text="([^"]*)"', n)
    if t and t.group(1).lower() == sys.argv[1].lower():
        x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n).groups())
        print((x1 + x2) // 2, (y1 + y2) // 2); break
PY
)
  [ -n "$b" ] && adb shell input tap $b && echo "tapped $1" || echo "not found: $1"
}
sleep 20   # let the freshly booted emulator settle (launcher ANRs otherwise)
adb shell am start -W -n $PKG/com.sonarpresence.recorder.MainActivity
sleep 3
tap_text "Sonar Presence" >/dev/null
shot 01_main 2
tap_text "Start live"
shot 02_live 10
tap_text "Stop"
sleep 2
adb shell input swipe 540 1800 540 300 400
adb shell input swipe 540 1800 540 300 400
shot 03_settings 2
tap_text "Check speaker and mic"
shot 04_check 14
# Foreground service demo video for the Play declaration: live detection keeps the
# microphone running with a notification while the user leaves the app.
# (uiautomator cannot dump a constantly redrawing screen, so the Start/Stop
# button is tapped by position: left button under the map, page scrolled to top.)
running() { adb shell dumpsys activity services $PKG | grep -q SonarService; }
live_button() { adb shell input tap 290 985; }
adb shell am start -n $PKG/com.sonarpresence.recorder.MainActivity
sleep 2
adb shell input swipe 540 700 540 2100 300
adb shell input swipe 540 700 540 2100 300
sleep 1
if running; then live_button; sleep 3; fi
running && echo "still running before video"
adb shell "screenrecord --time-limit 40 --bit-rate 4000000 /sdcard/fgs-demo.mp4" &
REC=$!
sleep 3
live_button
sleep 8
running && echo "service running" || echo "service NOT running"
adb shell cmd statusbar expand-notifications
sleep 6
adb shell cmd statusbar collapse
sleep 1
adb shell input keyevent KEYCODE_HOME
sleep 4
adb shell cmd statusbar expand-notifications
sleep 6
adb shell cmd statusbar collapse
adb shell am start -n $PKG/com.sonarpresence.recorder.MainActivity
sleep 4
live_button
sleep 3
running && echo "still running after stop" || echo "stopped"
wait $REC
adb pull /sdcard/fgs-demo.mp4 screenshots/fgs-demo.mp4 || true
adb logcat -d -t 300 | grep -iE "sonar|oboe|AndroidRuntime" | tail -40 > screenshots/logcat.txt || true
ls -la screenshots
