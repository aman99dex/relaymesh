#!/usr/bin/env bash
# Two Android devices chat with each other over Bluetooth LE. Each runs the real app; this script swaps
# their contact cards and starts both halves of ScriptedChatTest at the same time.
#
#   ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
#   demo/two-phones.sh SERIAL_A SERIAL_B        (serials from `adb devices`)
#
# Wi-Fi is off during the test, so Bluetooth is the only way for them to meet. It is turned on again after.
# This reinstalls the app, which deletes the identity and messages it had.
set -euo pipefail
cd "$(dirname "$0")/.."
export MSYS_NO_PATHCONV=1
a=${1:?usage: two-phones.sh SERIAL_A SERIAL_B} b=${2:?usage: two-phones.sh SERIAL_A SERIAL_B}
app=io.github.aman99dex.relaymesh
out=$(mktemp -d)

trap 'for s in "$a" "$b"; do adb -s "$s" shell svc wifi enable; adb -s "$s" shell am force-stop $app; done' EXIT

run() { # SERIAL TEST ARGS...
  local serial=$1 test=$2; shift 2
  adb -s "$serial" shell am instrument -w -r -e class "$app.ScriptedChatTest#$test" "$@" "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r'
}
card() { sed -n 's/^INSTRUMENTATION_STATUS: card=//p' "$1" | head -1; }

for s in "$a" "$b"; do
  adb -s "$s" uninstall "$app" >/dev/null 2>&1 || true
  adb -s "$s" install -r app/build/outputs/apk/debug/app-debug.apk
  adb -s "$s" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
  adb -s "$s" shell svc wifi disable
  adb -s "$s" logcat -c || true
done

run "$a" reportCard -e me Asha | tee "$out/card-a"; run "$b" reportCard -e me Ben | tee "$out/card-b"
card_a=$(card "$out/card-a") card_b=$(card "$out/card-b")
[ -n "$card_a" ] && [ -n "$card_b" ] || { echo "FAIL: no contact card"; exit 1; }

run "$a" chat -e peer Ben -e peerCard "$card_b" > "$out/a" & pa=$!
run "$b" chat -e peer Asha -e peerCard "$card_a" > "$out/b" & pb=$!
wait $pa $pb || true

ok=1
mkdir -p build
for x in a b; do
  serial=${!x}
  echo "--- $serial"
  adb -s "$serial" pull "/sdcard/Android/data/$app/files/chat.png" "build/chat-$x.png" >/dev/null || true
  adb -s "$serial" logcat -d -s RelayMeshBle:* RelayMesh:* | tail -20
  grep -q '^OK (1 test)' "$out/$x" || { ok=0; cat "$out/$x"; }
  adb -s "$serial" logcat -d -s RelayMeshBle:I | grep -q 'link up' || { ok=0; echo "$serial had no BLE link"; }
done
[ $ok = 1 ] && echo PASS || { echo FAIL; exit 1; }
