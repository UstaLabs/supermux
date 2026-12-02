#!/bin/sh
# #183 Channels, the Agent side, end to end: the app's live repository and its real screens (room view, composer,
# room cards) against a real throwaway broker running Channels with the Loopback connector. The broker runs here on its
# own state, port and sockets (never the live one); the Compose side runs as a JVM test (ChannelsLiveE2eTest) on a
# machine that may build Kotlin, reached over SSH with a reverse tunnel to the broker.
#   scripts/channels-agent-e2e.sh user@mac [remote-checkout]   # Compose on a Mac (JVM test), over SSH
#   scripts/channels-agent-e2e.sh web                          # the real web client in headless Chrome, here
#     (needs the staged client in src/channels/web/static: apps/terminal-core/wasm/build.sh, then :web:stageForBroker)
# Env: MUX_TEST_KEEP_FIXTURE=1 keeps the fixture dir; E2E_SHOTS_LOCAL=<dir> copies the screenshots back.
set -eu

REMOTE="${1:?usage: channels-agent-e2e.sh user@host [remote-checkout] | web}"
REMOTE_DIR="${2:-work/channels-agent}"
REPO_ROOT="$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)"
SCRATCH_ROOT="${MUX_E2E_SCRATCH:-$HOME/work}"
mkdir -p "$SCRATCH_ROOT"
FIXTURE_DIR="$(mktemp -d "$SCRATCH_ROOT/channels-agent-e2e.XXXXXX")"
STATE="$FIXTURE_DIR/state"
WORKDIR="$FIXTURE_DIR/workdir"
LOG="$FIXTURE_DIR/broker.log"
BROKER_PID=""
cleanup() {
  if [ -n "$BROKER_PID" ]; then kill "$BROKER_PID" 2>/dev/null || true; wait "$BROKER_PID" 2>/dev/null || true; fi
  if [ "${MUX_TEST_KEEP_FIXTURE:-0}" = "1" ]; then echo "fixture kept at $FIXTURE_DIR" >&2; else rm -rf "$FIXTURE_DIR"; fi
}
trap cleanup EXIT INT TERM
fail() { echo "FAIL: $*" >&2; grep -i channels "$LOG" | tail -n 40 >&2 || true; exit 1; }

mkdir -p "$STATE" "$WORKDIR" "$FIXTURE_DIR/stubbin" "$FIXTURE_DIR/home"
printf '#!/bin/sh\nMODE=echo EXPECT_DEFAULT_DENY=0 exec bun "%s/packages/supermux-core/tests/fixtures/claude-agent.mjs" "$@"\n' "$REPO_ROOT" > "$FIXTURE_DIR/stubbin/claude"
chmod +x "$FIXTURE_DIR/stubbin/claude"
cd "$REPO_ROOT"

PORT="$(bun -e 'const l=Bun.listen({hostname:"127.0.0.1",port:0,socket:{data(){}}}); console.log(l.port); l.stop(true)')"
[ "$PORT" != "9898" ] || fail "refusing the live broker port"
BASE="http://127.0.0.1:$PORT"
SEED="$(MUX_HOME="$FIXTURE_DIR" MUX_STATE_DIR="$STATE" MUX_TEST_WORKDIR="$WORKDIR" bun scripts/test-broker-seed.ts)"
TOKEN="$(printf '%s' "$SEED" | bun -e 'console.log(JSON.parse(await Bun.stdin.text()).token)')"
AGENT="00000000-0000-4000-8000-000000000001"
bun -e "const {Database}=require('bun:sqlite'); const d=new Database('$STATE/db.sqlite3'); d.run(\"UPDATE sessions SET role='personal_assistant', name='Miso' WHERE id='$AGENT'\")"

env -i HOME="$FIXTURE_DIR/home" PATH="$FIXTURE_DIR/stubbin:$PATH" \
  MUX_TEST_BROKER=1 MUX_CHANNELS_LOOPBACK=1 MUX_HOME="$FIXTURE_DIR" MUX_STATE_DIR="$STATE" MUX_SOCKETS_DIR="$STATE/sockets" \
  MUX_WEB_PORT="$PORT" MUX_WEB_PUBLIC_URL="$BASE" MUX_UPDATE_CHECK=0 MUX_CURATOR_ENABLED=0 MUX_TELEMETRY=0 \
  bun src/main.ts >"$LOG" 2>&1 &
BROKER_PID=$!
i=0
until [ "$(curl -s -o /dev/null -w '%{http_code}' "$BASE/me" || true)" = "401" ]; do
  kill -0 "$BROKER_PID" 2>/dev/null || fail "broker exited during startup"
  i=$((i + 1)); [ "$i" -lt 160 ] || fail "broker not ready"; sleep 0.25
done
echo "throwaway broker on :$PORT (pid $BROKER_PID)"

api() { curl -sS -H "authorization: Bearer $TOKEN" -H "content-type: application/json" -H "origin: $BASE" -X "$1" "$BASE$2" ${3:+-d "$3"}; }
jq_() { bun -e "const v=JSON.parse(await Bun.stdin.text()); const r=($1); console.log(typeof r==='string'?r:JSON.stringify(r))"; }
agent_cli() { env -i HOME="$FIXTURE_DIR/home" PATH="$PATH" MUX_SESSION_ID="$AGENT" MUX_SOCKETS_DIR="$STATE/sockets" bun src/cli.ts "$@"; }

echo "== seed: a spare number with the family group as Miso's room; chatter; a mention wakes Miso; Miso drafts"
ACC="$(api POST /channels/accounts '{"service":"loopback","how":"loopback","label":"Miso’s number","own_identity":false,"config":{"chats":[{"chat_ref":"g-ev","name":"Ev 🏠","kind":"group","people_count":5,"last_activity":null}]},"secrets":{"token":"e2e-secret"}}' | jq_ 'v.account.id')"
ROOM="$(api POST /channels/rooms "{\"account_id\":\"$ACC\",\"chat_ref\":\"g-ev\",\"kind\":\"group\",\"name\":\"Ev 🏠\",\"agent\":\"$AGENT\"}" | jq_ 'v.room.id')"
api POST /channels/debug/loopback "{\"account\":\"$ACC\",\"chat\":\"g-ev\",\"text\":\"Anyone buying bread?\",\"sender\":{\"ref\":\"ayse\",\"name\":\"Ayşe\",\"is_self\":false}}" >/dev/null
api POST /channels/debug/loopback "{\"account\":\"$ACC\",\"chat\":\"g-ev\",\"text\":\"@Miso add milk to the list\",\"sender\":{\"ref\":\"ayse\",\"name\":\"Ayşe\",\"is_self\":false},\"mentions\":[{\"ref\":\"self\",\"is_self\":true}]}" >/dev/null
i=0; until api GET "/sessions/$AGENT/messages?limit=20" | grep -q "Fixture reply: Room message"; do i=$((i+1)); [ "$i" -lt 80 ] || fail "Miso was not woken"; sleep 0.25; done
MID="$(agent_cli room read ev --peek --json | jq_ 'v.messages.find(m=>m.state==="woke").id')"
agent_cli room send ev --reply "$MID" "Added milk 🥛 The list is now: bread, eggs, milk." --json >/dev/null
[ "$(api POST /channels/debug/loopback "{\"account\":\"$ACC\"}" | jq_ 'v.sent.length')" = "0" ] || fail "an ask-first send went out"
echo "seeded: account $ACC, Miso woke, 1 draft waiting"

if [ "$REMOTE" = "web" ]; then
  [ -f src/channels/web/static/index.html ] || fail "no staged web client in src/channels/web/static"
  echo "== the web client in headless Chrome"
  MUX_RUN_UI_SMOKE=1 MUX_TEST_BASE_URL="$BASE" MUX_TEST_PAIR_TOKEN="$TOKEN" MUX_TEST_SESSION_ID="$AGENT" MUX_TEST_ROOM_ID="$ROOM" MUX_TEST_ACCOUNT_ID="$ACC" \
    MUX_TEST_BROWSER_BIN="$(command -v google-chrome || command -v chromium || true)" MUX_E2E_SHOTS="${E2E_SHOTS_LOCAL:-$FIXTURE_DIR/shots}" \
    bun tests/ui/channels-agent.spec.ts || fail "the web journey failed"
  echo "== what reached the service (Loopback's sent list)"
  api POST /channels/debug/loopback "{\"account\":\"$ACC\"}" | jq_ 'v.sent.map(s=>s.text)'
  api GET "/channels/rooms/$ROOM/messages" | jq_ 'v.messages.map(m=>(m.from.owner?"owner":m.from.agent?"Miso":m.from.name)+": "+m.text+" · "+m.state)'
  echo; echo "ALL STEPS PASSED"
  exit 0
fi

echo "== the app side on $REMOTE (reverse tunnel to :$PORT)"
ssh -o ExitOnForwardFailure=yes -R "$PORT:127.0.0.1:$PORT" "$REMOTE" \
  "mkdir ~/work/.heavy.lock || { echo 'the Mac build lock is taken'; exit 3; }; echo 'Channels Agent Side e2e' > ~/work/.heavy.lock/owner; trap 'rm -rf ~/work/.heavy.lock' EXIT; \
   cd $REMOTE_DIR && git fetch -q --depth 1 origin \${E2E_BRANCH:-mux/channels-app-agent-side} && git reset -q --hard FETCH_HEAD && \
   cd apps && export JAVA_HOME=\${E2E_JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home} && \
   rm -rf ~/work/channels-agent-e2e-shots && \
   CHANNELS_E2E_BASE=$BASE CHANNELS_E2E_TOKEN=$TOKEN CHANNELS_E2E_AGENT=$AGENT CHANNELS_E2E_SHOTS=\$HOME/work/channels-agent-e2e-shots \
   ./gradlew --no-daemon -q :ui:jvmTest --tests 'dev.supermux.ui.channels.ChannelsLiveE2eTest' --rerun-tasks" \
  || fail "the app side failed (see the remote test report)"

echo "== what reached the service (Loopback's sent list)"
api POST /channels/debug/loopback "{\"account\":\"$ACC\"}" | jq_ 'v.sent.map(s=>s.text+(s.edited?" → edited: "+s.edited:"")+(s.reactions.length?" · "+s.reactions.join(""):""))'
SENT="$(api POST /channels/debug/loopback "{\"account\":\"$ACC\"}")"
printf '%s' "$SENT" | grep -q "And oranges." || fail "the owner's edited draft never went out"
printf '%s' "$SENT" | grep -q "dessert and tea" || fail "the owner's edit never reached the service"
api GET "/channels/rooms/$(api GET /channels | jq_ 'v.rooms[0].id')/messages" | jq_ 'v.messages.map(m=>(m.from.owner?"owner":m.from.agent?"Miso":m.from.name)+": "+m.text+" · "+m.state+(m.reactions.length?" · "+m.reactions.map(r=>r.emoji).join(""):""))'
if [ -n "${E2E_SHOTS_LOCAL:-}" ]; then mkdir -p "$E2E_SHOTS_LOCAL"; scp -q "$REMOTE:work/channels-agent-e2e-shots/*.png" "$E2E_SHOTS_LOCAL/" || true; fi
echo; echo "ALL STEPS PASSED"
