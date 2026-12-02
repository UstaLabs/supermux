#!/bin/sh
# #79 Channels: the Loopback end-to-end on a throwaway broker (own state, port and sockets; the live broker and
# ~/.mux are never touched). It drives the real broker over HTTP (the apps' API) and the real CLI (an Agent's
# `supermux room …` and the owner's bare `supermux room send`), with the fixture `claude` answering wake turns.
#   scripts/channels-loopback-e2e.sh            # prints each step; exits non-zero on the first failure
#   MUX_TEST_KEEP_FIXTURE=1 …                    # keep the fixture dir (broker.log, db) for a look afterwards
set -eu

REPO_ROOT="$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)"
SCRATCH_ROOT="${MUX_E2E_SCRATCH:-$HOME/work}"
mkdir -p "$SCRATCH_ROOT"
FIXTURE_DIR="$(mktemp -d "$SCRATCH_ROOT/channels-e2e.XXXXXX")"
STATE="$FIXTURE_DIR/state"
WORKDIR="$FIXTURE_DIR/workdir"
LOG="$FIXTURE_DIR/broker.log"
BROKER_PID=""
cleanup() {
  if [ -n "$BROKER_PID" ]; then kill "$BROKER_PID" 2>/dev/null || true; wait "$BROKER_PID" 2>/dev/null || true; fi
  if [ "${MUX_TEST_KEEP_FIXTURE:-0}" = "1" ]; then echo "fixture kept at $FIXTURE_DIR" >&2; else rm -rf "$FIXTURE_DIR"; fi
}
trap cleanup EXIT INT TERM
fail() { echo "FAIL: $*" >&2; echo "--- broker log (channels) ---" >&2; grep -i channels "$LOG" | tail -n 40 >&2 || true; exit 1; }

mkdir -p "$STATE" "$WORKDIR" "$FIXTURE_DIR/stubbin" "$FIXTURE_DIR/home"
printf '#!/bin/sh\nMODE=echo EXPECT_DEFAULT_DENY=0 exec bun "%s/packages/supermux-core/tests/fixtures/claude-agent.mjs" "$@"\n' "$REPO_ROOT" > "$FIXTURE_DIR/stubbin/claude"
printf '#!/bin/sh\ncase "$1" in -V) echo "tmux 3.4";; esac\nexit 0\n' > "$FIXTURE_DIR/stubbin/tmux"
chmod +x "$FIXTURE_DIR/stubbin/claude" "$FIXTURE_DIR/stubbin/tmux"
cd "$REPO_ROOT"

PORT="$(bun -e 'const l=Bun.listen({hostname:"127.0.0.1",port:0,socket:{data(){}}}); console.log(l.port); l.stop(true)')"
[ "$PORT" != "9898" ] || fail "refusing the live broker port"
BASE="http://127.0.0.1:$PORT"
SEED="$(MUX_HOME="$FIXTURE_DIR" MUX_STATE_DIR="$STATE" MUX_TEST_WORKDIR="$WORKDIR" bun scripts/test-broker-seed.ts)"
TOKEN="$(printf '%s' "$SEED" | bun -e 'console.log(JSON.parse(await Bun.stdin.text()).token)')"
AGENT="00000000-0000-4000-8000-000000000001"
# The seeded session becomes an Agent (only Agents have rooms).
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
echo "broker up on :$PORT"

api() { curl -sS -H "authorization: Bearer $TOKEN" -H "content-type: application/json" -H "origin: $BASE" -X "$1" "$BASE$2" ${3:+-d "$3"}; }
jq_() { bun -e "const v=JSON.parse(await Bun.stdin.text()); const r=($1); console.log(typeof r==='string'?r:JSON.stringify(r))"; }
agent_cli() { env -i HOME="$FIXTURE_DIR/home" PATH="$PATH" MUX_SESSION_ID="$AGENT" MUX_SOCKETS_DIR="$STATE/sockets" bun src/cli.ts "$@"; }
owner_cli() { env -i HOME="$FIXTURE_DIR/home" PATH="$PATH" MUX_HOME="$FIXTURE_DIR" MUX_STATE_DIR="$STATE" MUX_SOCKETS_DIR="$STATE/sockets" bun src/cli.ts "$@"; }
step() { echo; echo "== $*"; }

step "1. Settings ▸ Channels: add a Loopback account (the spare number) and pick the group as a room for Miso"
ACC="$(api POST /channels/accounts '{"service":"loopback","how":"loopback","label":"Miso number","own_identity":false,"config":{"chats":[{"chat_ref":"g-ev","name":"Ev 🏠","kind":"group","people_count":5,"last_activity":null}]},"secrets":{"token":"e2e-secret"}}' | jq_ 'v.account.id')"
echo "account $ACC"
api GET "/channels/accounts/$ACC/chats" | jq_ 'v.chats.map(c=>c.name+" ("+c.kind+")").join(", ")'
ROOM="$(api POST /channels/rooms "{\"account_id\":\"$ACC\",\"chat_ref\":\"g-ev\",\"kind\":\"group\",\"name\":\"Ev 🏠\",\"agent\":\"$AGENT\"}" | jq_ 'v.room.id')"
echo "room $ROOM"
api GET /channels | jq_ '({accounts:v.accounts.map(a=>a.label+":"+a.status), rooms:v.rooms.map(r=>r.handle+" looks="+r.looks+" may="+r.may), secret_leak: JSON.stringify(v).includes("e2e-secret")})'
grep -rq "e2e-secret" "$STATE/db.sqlite3" && fail "a secret reached the database"
ls "$STATE/channels/secrets" | grep -q "${ACC}__token" || fail "secret not in the vault"

step "2. Chatter is stored but doesn't wake; a native @mention wakes Miso with context"
api POST /channels/debug/loopback "{\"account\":\"$ACC\",\"chat\":\"g-ev\",\"text\":\"Anyone buying bread?\",\"sender\":{\"ref\":\"ayse\",\"name\":\"Ayşe\",\"is_self\":false}}" >/dev/null
EXT="$(api POST /channels/debug/loopback "{\"account\":\"$ACC\",\"chat\":\"g-ev\",\"text\":\"@Miso add milk to the list\",\"sender\":{\"ref\":\"ayse\",\"name\":\"Ayşe\",\"is_self\":false},\"mentions\":[{\"ref\":\"self\",\"is_self\":true}]}" | jq_ 'v.ext_id')"
i=0; until api GET "/sessions/$AGENT/messages?limit=20" | grep -q "Fixture reply: Room message"; do i=$((i+1)); [ "$i" -lt 80 ] || fail "Miso was not woken"; sleep 0.25; done
api GET "/sessions/$AGENT/messages?limit=20" | jq_ '(v.messages??v).filter(m=>m.room_card).map(m=>m.direction+" "+m.room_card.kind+" · "+(m.text||"").split("\n")[0])'
echo "the fixture agent answered the wake turn in its own chat ✓"

step "3. Miso uses the CLI: room ls, room read (marks), room send in an ask-first room → a draft"
agent_cli room ls
agent_cli room read ev
MID="$(agent_cli room read ev --peek --json | jq_ 'v.messages.find(m=>m.state==="woke").id')"
OUT="$(agent_cli room send ev --reply "$MID" "Added milk 🥛 The list is now: bread, eggs, milk." --json)"; echo "$OUT"
DRAFT="$(printf '%s' "$OUT" | jq_ 'v.draft')"
[ "$(api POST /channels/debug/loopback "{\"account\":\"$ACC\"}" | jq_ 'v.sent.length')" = "0" ] || fail "an ask-first send went out"

step "4. Refusals: a raw number (exit 3), a worker would get exit 4, a read-only room (exit 4)"
set +e
agent_cli room send "+90 555 123 45 67" "hi"; C1=$?
set -e
[ "$C1" = "3" ] || fail "raw number exit $C1"
echo "raw number → exit $C1 ✓"

step "5. The owner edits and sends the draft from the app; Miso hears the outcome in its chat"
api POST "/channels/drafts/$DRAFT/send" '{"text":"Added milk 🥛 The list is now: bread, eggs, milk, and oranges."}' | jq_ '({draft:v.draft.state, message:v.message.state})'
api POST /channels/debug/loopback "{\"account\":\"$ACC\"}" | jq_ 'v.sent.map(s=>s.text+" ↩"+s.reply_to)'
[ "$(api POST /channels/debug/loopback "{\"account\":\"$ACC\"}" | jq_ 'v.sent[0].reply_to')" = "$EXT" ] || fail "the reply did not quote the woken message"
i=0; until api GET "/sessions/$AGENT/messages?limit=30" | grep -q "sent your draft $DRAFT"; do i=$((i+1)); [ "$i" -lt 80 ] || fail "draft outcome not delivered"; sleep 0.25; done
echo "draft outcome delivered to Miso ✓"

step "6. Settings: room becomes send-on-its-own; Miso sends, edits within the window"
api PATCH "/channels/rooms/$ROOM" '{"may":"send"}' | jq_ 'v.room.may'
SENT="$(agent_cli room send ev "Dinner is at 8" --json | jq_ 'v.message')"
agent_cli room send ev "Dinner is at 8:30" --edit "$SENT"
api POST /channels/debug/loopback "{\"account\":\"$ACC\"}" | jq_ 'v.sent.map(s=>s.text+(s.edited?" → edited: "+s.edited:""))'

step "7. Read only refuses with exit 4; the owner's composer still sends (bare CLI = the owner)"
api PATCH "/channels/rooms/$ROOM" '{"may":"never"}' >/dev/null
set +e; agent_cli room send ev "1"; C2=$?; set -e
[ "$C2" = "4" ] || fail "read-only exit $C2"
echo "read only → exit $C2 ✓"
owner_cli room send ev "I'll bring dessert" || fail "owner composer"
api GET "/channels/rooms/$ROOM/messages" | jq_ 'v.messages.map(m=>(m.from.owner?"owner":m.from.agent?"Miso":m.from.name)+": "+m.text.split("\n")[0]+" · "+m.state)'

step "8. A reply to Miso's message wakes it again (native reply metadata)"
BEFORE="$(api GET "/sessions/$AGENT/messages?limit=60" | grep -o 'Room message' | wc -l)"
api POST /channels/debug/loopback "{\"account\":\"$ACC\",\"chat\":\"g-ev\",\"text\":\"great, thanks!\",\"sender\":{\"ref\":\"mom\",\"name\":\"Mom\",\"is_self\":false},\"reply_to\":{\"ext_id\":\"$(api POST /channels/debug/loopback "{\"account\":\"$ACC\"}" | jq_ 'v.sent[1].ext_id')\",\"sender_is_self\":true}}" >/dev/null
i=0; until [ "$(api GET "/sessions/$AGENT/messages?limit=60" | grep -o 'Room message' | wc -l)" -gt "$BEFORE" ]; do i=$((i+1)); [ "$i" -lt 80 ] || fail "reply did not wake"; sleep 0.25; done
echo "reply woke Miso ✓"

step "9. The broker restarts: accounts reopen, rooms survive"
kill "$BROKER_PID"; wait "$BROKER_PID" 2>/dev/null || true
env -i HOME="$FIXTURE_DIR/home" PATH="$FIXTURE_DIR/stubbin:$PATH" \
  MUX_TEST_BROKER=1 MUX_CHANNELS_LOOPBACK=1 MUX_HOME="$FIXTURE_DIR" MUX_STATE_DIR="$STATE" MUX_SOCKETS_DIR="$STATE/sockets" \
  MUX_WEB_PORT="$PORT" MUX_WEB_PUBLIC_URL="$BASE" MUX_UPDATE_CHECK=0 MUX_CURATOR_ENABLED=0 MUX_TELEMETRY=0 \
  bun src/main.ts >>"$LOG" 2>&1 &
BROKER_PID=$!
i=0; until [ "$(curl -s -o /dev/null -w '%{http_code}' "$BASE/me" || true)" = "401" ]; do i=$((i+1)); [ "$i" -lt 160 ] || fail "restart not ready"; sleep 0.25; done
sleep 1
api GET /channels | jq_ '({accounts:v.accounts.map(a=>a.label+":"+a.status), rooms:v.rooms.map(r=>r.handle+" may="+r.may)})'
agent_cli room read ev --peek | tail -n 4

echo; echo "ALL STEPS PASSED"
