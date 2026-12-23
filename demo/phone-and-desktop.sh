#!/usr/bin/env bash
# An Android emulator chats with a desktop process that it can reach only through another one:
#   app <-- TCP to 10.0.2.2 --> relay process <-- TCP --> laptop process
#
#   ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :node:installDist
#   demo/phone-and-desktop.sh [SERIAL]
#
# This reinstalls the app, which deletes the identity and messages it had.
set -euo pipefail
cd "$(dirname "$0")/.."
export MSYS_NO_PATHCONV=1
s=${1:-emulator-5554} app=io.github.aman99dex.relaymesh port=7100
out=$(mktemp -d)
node=node/build/install/relaymesh/bin/relaymesh

run() { # TEST ARGS...
  local test=$1; shift
  adb -s "$s" shell am instrument -w -r -e class "$app.ScriptedChatTest#$test" "$@" "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r'
}
fail() { echo "FAIL: $*"; tail -n 20 "$out"/*; exit 1; }
expect() { # FILE TEXT
  for _ in $(seq 180); do grep -F "$2" "$out/$1" && return; sleep 1; done
  fail "$1 never showed: $2"
}

adb -s "$s" uninstall "$app" >/dev/null 2>&1 || true
adb -s "$s" install -r app/build/outputs/apk/debug/app-debug.apk
adb -s "$s" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

# Each process lives until its standard input closes, which happens when this script ends.
exec 3> >("$node" --name relay --data "$out/relay-data" --listen $port --mtu 185 --tap "$out/tap" > "$out/relay")
exec 4> >("$node" --name laptop --data "$out/laptop-data" --peer "127.0.0.1:$port" --mtu 185 > "$out/laptop")
trap 'exec 3>&- 4>&-; adb -s "$s" shell am force-stop $app' EXIT
expect relay "LINKS 1"

run reportCard -e me Phone > "$out/card"
phone=$(sed -n 's/^INSTRUMENTATION_STATUS: card=//p' "$out/card" | head -1)
[ -n "$phone" ] || fail "no contact card from the phone"
echo card >&4; expect laptop "CARD " >/dev/null
laptop=$(sed -n 's/^CARD //p' "$out/laptop" | tr -d '\r' | head -1)
echo "add $phone" >&4; expect laptop "ADDED Phone"

run chat -e peer laptop -e peerCard "$laptop" -e lanPeer "10.0.2.2:$port" > "$out/phone" & pid=$!
expect laptop "RECV Phone: hello from Phone"
echo "msg Phone hello from laptop" >&4
expect laptop "DELIVERED"
wait $pid || true
grep '^OK (1 test)' "$out/phone" || fail "the test on the phone"

echo "relay captured $(wc -c < "$out/tap") bytes"
for w in "hello from" Phone laptop; do ! grep -qaF "$w" "$out/tap" || fail "the relay can read \"$w\""; done
echo "PASS"
