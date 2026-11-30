#!/usr/bin/env bash
# Runs the app's tests on the emulator against the HomeDrive started by CI
# (10.0.2.2 is the computer running the emulator). Pairing codes last 10
# minutes, so they're made right before the tests start.
set -euo pipefail

: "${HOMEDRIVE_BIN:?}" "${HD_DATA:?}"
codes=""
for _ in 1 2 3 4 5 6 7 8; do
  c=$("$HOMEDRIVE_BIN" pair-code -data "$HD_DATA" -user max 2>/dev/null)
  codes="${codes:+$codes,}$c"
done

adb logcat -c || true
status=0
gradle -p android :app:connectedDebugAndroidTest --stacktrace \
  -Pandroid.testInstrumentationRunnerArguments.server=http://10.0.2.2:8095 \
  -Pandroid.testInstrumentationRunnerArguments.codes="$codes" || status=$?
adb logcat -d > android/app/build/emulator-logcat.txt 2>/dev/null || true
exit $status
