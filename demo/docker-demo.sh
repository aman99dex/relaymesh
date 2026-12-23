#!/usr/bin/env bash
# alice -> bob -> carol across two isolated Docker networks. Exits non-zero if any step fails.
# Needs: ./gradlew :node:installDist
set -euo pipefail
cd "$(dirname "$0")"
export MSYS_NO_PATHCONV=1 # Git Bash on Windows would rewrite /tmp/ctl

dc() { docker compose "$@"; }
tell() { dc exec -T "$1" sh -c 'printf "%s\n" "$1" > /tmp/ctl' sh "$2"; }
step() { printf '\n== %s\n' "$*"; }
fail() { echo "FAIL: $*"; dc logs --no-color | tail -50; exit 1; }
# expect NODE TEXT [COUNT]: wait until NODE's log has at least COUNT lines containing TEXT
expect() {
  for _ in $(seq 60); do
    if [ "$(dc logs --no-log-prefix "$1" | grep -cF "$2" || true)" -ge "${3:-1}" ]; then
      dc logs --no-log-prefix "$1" | grep -F "$2" | tail -1 | cut -c1-120 | sed "s/^/   $1> /"
      return
    fi
    sleep 1
  done
  fail "$1 never printed: $2"
}
card() { tell "$1" card; expect "$1" CARD >/dev/null; dc logs --no-log-prefix "$1" | grep -m1 '^CARD ' | cut -c6- | tr -d '\r'; }

dc down -v --remove-orphans >/dev/null 2>&1 || true
trap 'dc down -v >/dev/null 2>&1' EXIT

step "Start three containers. They find each other by broadcast."
dc up -d --build --quiet-pull 2>&1 | grep -v '^#' | tail -3
expect bob "LINKS 2"

step "Check the isolation: alice can open a connection to bob but not to carol."
carol_ip=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$(dc ps -q carol)")
dc exec -T alice timeout 3 bash -c '</dev/tcp/bob/7001' || fail "alice cannot reach bob"
if dc exec -T alice timeout 3 bash -c "</dev/tcp/$carol_ip/7001" 2>/dev/null; then fail "alice can reach carol directly"; fi
echo "   alice -> bob open, alice -> carol ($carol_ip) unreachable"

step "Swap contact cards, then send."
alice_card=$(card alice); carol_card=$(card carol)
tell alice "add $carol_card"; tell carol "add $alice_card"
expect alice "ADDED carol"; expect carol "ADDED alice"
tell alice "msg carol through-the-relay"
expect carol "RECV alice: through-the-relay"
expect alice "DELIVERED"

step "Stop carol, send, stop alice. Only bob is running."
dc stop -t 1 carol 2>/dev/null
tell alice "msg carol waiting-for-carol"
expect alice "SENT" 2
sleep 2
dc stop -t 1 alice 2>/dev/null
expect bob "LINKS 0"

step "Start carol. The message has to come from bob."
dc start carol 2>/dev/null
expect carol "RECV alice: waiting-for-carol"

step "Start alice. She learns that it arrived."
dc start alice 2>/dev/null
expect alice "DELIVERED" 2

step "Search the bytes bob received for the texts and names."
dc exec -T bob sh -c 'wc -c < /data/tap' | sed 's/^/   bytes captured: /'
for w in through-the waiting-for alice carol; do
  if dc exec -T bob grep -qaF "$w" /data/tap; then fail "bob can read \"$w\""; fi
done
echo "   not found: through-the, waiting-for, alice, carol"
printf '\nPASS\n'
