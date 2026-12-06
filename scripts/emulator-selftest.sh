#!/usr/bin/env bash
# Runs the local emulator self-test (see NOTES-emulator.md).
#   scripts/emulator-selftest.sh [apk] [time-scale] [plan]
# Needs a booted emulator (or device) on adb, ANDROID_HOME set, python3. The APK must be a debug or preview build (the adb extras are
# ignored by release builds). Output: $OUT/selftest.zip (report.txt + screenshots), $OUT/pages.log (what the server saw).
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
APK="${1:-$HERE/../app/build/outputs/apk/preview/app-preview.apk}"
SCALE="${2:-8}"
PLAN="${3:-$HERE/emulator/emulator-plan.json}"
OUT="${OUT:-/tmp/emulator-selftest}"
ADB="${ADB:-adb}"
PKG=app.palladium.browser
mkdir -p "$OUT"; rm -f "$OUT/selftest.zip" "$OUT/pages.log"

python3 "$HERE/emulator/serve.py" "$OUT/pages.log" 8000,8001 & SERVER=$!
trap 'kill $SERVER 2>/dev/null' EXIT
$ADB reverse tcp:8000 tcp:8000 && $ADB reverse tcp:8001 tcp:8001 || { echo "adb reverse failed"; exit 1; }
if [ -f "$APK" ]; then
  for i in $(seq 1 30); do $ADB install -r -g "$APK" >/dev/null 2>&1 && break; sleep 5; done
fi
# the plan is served by the same server (the app reads http URLs); plans next to the pages are reachable at /plan.json
cp "$PLAN" "$HERE/emulator/pages/plan.json"; trap 'kill $SERVER 2>/dev/null; rm -f "$HERE/emulator/pages/plan.json"' EXIT
$ADB shell "rm -f /sdcard/Android/data/$PKG/files/selftest.zip"
$ADB shell am force-stop $PKG
$ADB shell am start -n $PKG/.MainActivity --ef timescale "$SCALE" --es selftest_plan http://localhost:8000/plan.json >/dev/null
echo "self-test started (time scale $SCALE), waiting for the zip..."
START=$(date +%s)
until $ADB shell "ls /sdcard/Android/data/$PKG/files/selftest.zip" >/dev/null 2>&1; do
  sleep 10
  [ $(( $(date +%s) - START )) -gt "${TIMEOUT:-3600}" ] && { echo "timed out"; break; }
done
echo "took $(( $(date +%s) - START )) s"
$ADB pull /sdcard/Android/data/$PKG/files/selftest.zip "$OUT/selftest.zip"
$ADB pull /sdcard/Android/data/$PKG/files/selftest-report.txt "$OUT/report.txt" 2>/dev/null
(cd "$OUT" && unzip -q -o selftest.zip && ls)
