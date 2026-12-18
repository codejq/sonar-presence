#!/usr/bin/env bash
# Emulator run (manual workflow, "screenshots" ticked): walks through every screen,
# saves screenshots, tests the built-in web server over adb, and records a short
# foreground-service video for the Play declaration. Not a substitute for a real phone:
# the emulator microphone hears no real echoes.
set -u
PKG=com.quantumbilling.sonarpresence
# The debug APK is debuggable, so run-as can read the browser-access PIN below.
APK=$(find out -name app-debug.apk | head -1)
[ -n "$APK" ] || APK=$(find out -name app-release.apk | head -1)
mkdir -p screenshots
REPORT=screenshots/report.txt
: > "$REPORT"
note() { echo "$*" | tee -a "$REPORT"; }
adb install -r "$APK"
adb shell pm grant $PKG android.permission.RECORD_AUDIO
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true
adb shell settings put system screen_off_timeout 600000
adb shell input keyevent KEYCODE_WAKEUP
shot() { sleep "${2:-2}"; adb exec-out screencap -p > "screenshots/$1.png"; echo "saved $1"; }

dump_ui() {
  for i in 1 2 3; do
    adb shell rm -f /sdcard/ui.xml
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
    adb shell cat /sdcard/ui.xml > ui.xml
    # A slow emulator sometimes shows "<app> isn't responding": answer "Wait" first.
    grep -q "isn&apos;t responding\|isn't responding" ui.xml || return 0
    echo "dismissing ANR dialog"
    b=$(python3 - wait <<'PY'
import re, sys
x = open("ui.xml", encoding="utf-8").read()
m = re.search(r'text="Wait"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', x)
print((int(m[1]) + int(m[3])) // 2, (int(m[2]) + int(m[4])) // 2) if m else print("")
PY
)
    [ -n "$b" ] && adb shell input tap $b
    sleep 3
  done
}
# find <mode> <value>: centre of the first node whose text equals / starts with the value,
# or whose resource id ends with it. Modes: text, prefix, id.
find_node() {
  python3 - "$1" "$2" <<'PY'
import html, re, sys
mode, want = sys.argv[1], sys.argv[2].lower()
xml = open("ui.xml", encoding="utf-8").read()
for m in re.finditer(r'<node [^>]*>', xml):
    n = m.group(0)
    t = html.unescape((re.search(r' text="([^"]*)"', n) or [None, ""])[1]).lower()
    rid = (re.search(r' resource-id="([^"]*)"', n) or [None, ""])[1]
    ok = (mode == "text" and t == want) or (mode == "prefix" and t.startswith(want)) or \
         (mode == "id" and rid.endswith(":id/" + sys.argv[2]))
    if ok:
        x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n).groups())
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
PY
}
tap() {   # tap <mode> <value>, retrying while the screen settles
  for try in 1 2 3; do
    dump_ui
    b=$(find_node "$1" "$2")
    if [ -n "$b" ]; then adb shell input tap $b; echo "tapped $2"; sleep 1; return 0; fi
    sleep 2
  done
  note "NOT FOUND: $1 '$2'"
}
scroll_down() { adb shell input swipe 540 1800 540 600 300; sleep 1; }

sleep 20   # let the freshly booted emulator settle (launcher ANRs otherwise)
adb shell am start -W -n $PKG/com.sonarpresence.recorder.MainActivity
sleep 3
shot 01_home 2
tap text "Got it"
tap text "Save this session to Recordings"
tap text "Start"
shot 02_live 10
tap text "Stop"
sleep 3
tap prefix "Recordings ("
shot 03_recordings 3
tap text "Not labelled"
shot 04_recording_detail 10
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input keyevent KEYCODE_BACK; sleep 1
tap text "Record"
tap prefix "Empty room"
shot 05_record 2
tap text "Start recording"
shot 06_countdown 3
tap text "Stop and save"
sleep 2
adb shell input keyevent KEYCODE_BACK; sleep 1

# ---- Settings and browser access ----
tap text "Settings"
shot 07_settings 2
tap id swServer
shot 08_browser_access 4
adb forward tcp:18080 tcp:8080
PIN=$(adb shell run-as $PKG cat shared_prefs/server_settings.xml 2>/dev/null | grep -o 'name="pin">[0-9]*' | grep -o '[0-9]*$')
B=http://127.0.0.1:18080
H=(-s -o /dev/null -w '%{http_code}')
J=/tmp/sonar_cookies
rm -f $J
note "web: GET / -> $(curl "${H[@]}" $B/)"
note "web: status without login -> $(curl "${H[@]}" $B/api/status)"
note "web: wrong PIN -> $(curl "${H[@]}" -X POST -H 'X-Sonar: 1' --data-urlencode pin=000000x $B/api/login)"
note "web: login without X-Sonar header -> $(curl "${H[@]}" -X POST --data-urlencode "pin=$PIN" $B/api/login)"
note "web: login -> $(curl "${H[@]}" -c $J -X POST -H 'X-Sonar: 1' --data-urlencode "pin=$PIN" $B/api/login)"
note "web: status -> $(curl -s -b $J $B/api/status)"
LIST=$(curl -s -b $J $B/api/recordings)
note "web: recordings -> $LIST"
ID=$(echo "$LIST" | python3 -c 'import json,sys; r=json.load(sys.stdin)["recordings"]; print(r[0]["id"] if r else "")')
if [ -n "$ID" ]; then
  curl -s -b $J -o /tmp/rec.zip "$B/api/recordings/$ID.zip"
  note "web: zip of $ID -> $(python3 -c 'import zipfile; print(zipfile.ZipFile("/tmp/rec.zip").namelist())')"
fi
note "web: start live -> $(curl -s -b $J -X POST -H 'X-Sonar: 1' -d mode=live $B/api/start)"
sleep 6
note "web: status while live -> $(curl -s -b $J $B/api/status)"
shot 09_home_started_from_browser 0
note "web: stop -> $(curl -s -b $J -X POST -H 'X-Sonar: 1' $B/api/stop)"
curl -s -b $J $B/ -o screenshots/web_page.html
sleep 2
scroll_down
tap text "Run sound check"
shot 10_sound_check 14
tap id swServer   # browser access off again
adb shell input keyevent KEYCODE_BACK; sleep 1

# ---- Foreground service demo video for the Play declaration: live detection keeps the
# microphone running with a notification while the user leaves the app.
running() { adb shell dumpsys activity services $PKG | grep -q "SonarService"; }
adb shell am start -n $PKG/com.sonarpresence.recorder.MainActivity
sleep 2
adb shell "screenrecord --time-limit 40 --bit-rate 4000000 /sdcard/fgs-demo.mp4" &
REC=$!
sleep 3
tap text "Start"
sleep 8
running && note "fgs: service running" || note "fgs: service NOT running"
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
tap text "Stop"
sleep 3
running && note "fgs: still running after stop" || note "fgs: stopped"
wait $REC
adb pull /sdcard/fgs-demo.mp4 screenshots/fgs-demo.mp4 || true

# ---- Arabic ----
tap text "Settings"
tap text "العربية"
shot 11_settings_ar 3
adb shell input keyevent KEYCODE_BACK
shot 12_home_ar 3

adb logcat -d -t 2000 | grep -iE "sonar|oboe|AndroidRuntime|FATAL" | tail -80 > screenshots/logcat.txt || true
grep -q "FATAL EXCEPTION" screenshots/logcat.txt && note "CRASH: see logcat.txt" || note "no crash in logcat"
ls -la screenshots
