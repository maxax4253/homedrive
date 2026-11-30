#!/usr/bin/env bash
# Runs the app's tests on the emulator against the HomeDrive started by CI
# (10.0.2.2 is the computer running the emulator). Pairing codes last 10
# minutes, so they're made right before the tests start.
set -euo pipefail

: "${HOMEDRIVE_BIN:?}" "${HD_DATA:?}"
codes=""
for _ in 1 2 3 4 5 6 7 8 9 10; do
  c=$("$HOMEDRIVE_BIN" pair-code -data "$HD_DATA" -user max 2>/dev/null)
  codes="${codes:+$codes,}$c"
done

adb logcat -c || true
status=0
gradle -p android :app:connectedDebugAndroidTest --stacktrace \
  -Pandroid.testInstrumentationRunnerArguments.server=http://10.0.2.2:8095 \
  -Pandroid.testInstrumentationRunnerArguments.codes="$codes" \
  -Pandroid.testInstrumentationRunnerArguments.screenshots="${SCREENSHOTS:-false}" || status=$?
if [ "${SCREENSHOTS:-false}" = true ]; then
  # Pictures of the screens, printed so they can be looked at without downloading anything.
  echo "::group::Screenshots"
  for f in $(adb shell ls /sdcard/Download/HomeDriveShots/ 2>/dev/null | tr -d '\r'); do
    echo "=== SHOT $f ==="
    adb exec-out cat "/sdcard/Download/HomeDriveShots/$f" | base64 -w 200
    echo "=== END ==="
  done
  echo "::endgroup::"
fi
adb logcat -d > android/app/build/emulator-logcat.txt 2>/dev/null || true
if [ "$status" != 0 ]; then
  # Reports can't always be downloaded, so the failures go in the log too.
  echo "::group::Failed tests, in full"
  for f in android/app/build/outputs/androidTest-results/connected/debug/*.xml android/app/build/outputs/androidTest-results/connected/*.xml; do
    [ -f "$f" ] && python3 - "$f" <<'PY'
import sys, xml.etree.ElementTree as ET
for case in ET.parse(sys.argv[1]).getroot().iter("testcase"):
    for f in case.findall("failure") + case.findall("error"):
        print("=" * 80)
        print(case.get("classname"), case.get("name"))
        print((f.text or f.get("message") or "")[:12000])
PY
  done
  echo "::endgroup::"
  echo "::group::App log"
  grep -E 'TestRunner|AndroidRuntime|System.err|WM-Worker|ActivityTaskManager: (START|Displayed)|homedrive.app/' android/app/build/emulator-logcat.txt \
    | grep -vE 'AppsFilter|ShortcutService|AiAiEcho' | tail -400 || true
  echo "::endgroup::"
fi
exit $status
