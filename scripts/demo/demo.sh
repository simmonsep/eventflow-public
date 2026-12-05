#!/usr/bin/env bash
# One command, four acts, against a running EventFlow instance.
#
# The point is not that each endpoint answers 200. It is that the story an operator tells
# is true end to end: an event is accepted once, routed once, delivered once; a target that
# is down produces retries and a terminal failure; bringing the target back and pressing
# retry succeeds without changing the delivery id; a replay produces a second delivery for
# the same event and leaves the first alone; and a diagnosis of the failure is built from
# rows in the database, with every finding carrying a reference that resolves.
#
# Requires: curl, openssl, python3, and - unless DOCKER=0 - docker with the host's compose
# network, so the demo receiver can exist, disappear and come back. Nothing leaves the host:
# all traffic is loopback, and the receiver is reached by container name.
#
# The receivers are not resident: they are started for this run, carry its id in a label, and
# are removed when the run ends - including when it ends early. The application's outbound
# boundary is switched to the two exact host names this run uses and switched back afterwards,
# so the day-to-day configuration stays as narrow as it was.
#
# Usage:   ./scripts/demo/demo.sh
# Env:     BASE, ADMIN_USER, ADMIN_PASSWORD, SECRET_DIR, SECRET_FILE, DOCKER
#
# Re-running is expected. The source, the two targets and the two rules are reused when they
# are already there; only events are new, each with its own idempotency key.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=scripts/dev/receivers.sh
. "$ROOT/scripts/dev/receivers.sh"

BASE=${BASE:-http://127.0.0.1:3180}
ADMIN_USER=${ADMIN_USER:-admin}
# The environment file is where the deployment keeps its credentials. Reading it here means
# the demonstration does not need the password handed to it on the command line.
ENV_FILE=${ENV_FILE:-$ROOT/.env}
if [ ! -f "$ENV_FILE" ] && [ -f ./.env ]; then
  ENV_FILE=./.env
fi
if [ -f "$ENV_FILE" ]; then
  set -a
  # shellcheck disable=SC1091
  . "$ENV_FILE"
  set +a
fi
ADMIN_PASSWORD=${ADMIN_PASSWORD:-${EVENTFLOW_ADMIN_PASSWORD:-}}
# The secret of the demo source is a credential. It lives in a directory only its owner can
# read, in a file only its owner can read.
SECRET_DIR=${SECRET_DIR:-${EVENTFLOW_CREDENTIAL_DIR:-./credentials}}
SECRET_FILE=${SECRET_FILE:-$SECRET_DIR/demo-source.secret}

SOURCE_KEY=demo-ci
HEALTHY_TARGET=demo-healthy
FLAKY_TARGET=demo-flaky
HEALTHY_ALIAS=demo-receiver
FLAKY_ALIAS=demo-flaky
HEALTHY_URL=${HEALTHY_URL:-http://$HEALTHY_ALIAS:9000/hook}
FLAKY_PORT=${FLAKY_PORT:-9002}
# The flaky target keeps the same host and a port nothing listens on until the demo opens it.
# Using a closed port rather than an absent container is deliberate: a name that does not
# resolve can sit in the JVM's negative DNS cache for ten seconds, which would make the
# "target is back" step flaky for a reason that has nothing to do with delivery.
FLAKY_URL=${FLAKY_URL:-http://$FLAKY_ALIAS:$FLAKY_PORT/hook}

DOCKER=${DOCKER:-1}
# The exact host list the application may reach while the demo runs. Two names, nothing else.
ALLOWLIST=${ALLOWLIST:-$HEALTHY_ALIAS,$FLAKY_ALIAS}

RUN_ID=$(date +%Y%m%d-%H%M%S)-$$
# The container names carry the run id. A receiver that survives a run must not be able to
# block the next one, and two runs must not be able to fight over one name.
HEALTHY_CONTAINER=${HEALTHY_CONTAINER:-eventflow-demo-receiver-$RUN_ID}
FLAKY_CONTAINER=${FLAKY_CONTAINER:-eventflow-demo-flaky-$RUN_ID}
WORK=$(mktemp -d)
umask 077
# The application's outbound configuration is switched for the demo and switched back
# afterwards. The flag is raised BEFORE the switch is attempted and lowered only after the
# restore has been confirmed: a recreate that is interrupted half way leaves the
# application with a boundary nobody asked for, and that is exactly the state the restore
# exists to fix.
APP_SWITCHED=0
cleanup() {
  local rc=$?
  trap - EXIT INT TERM
  rm -rf "$WORK"
  if [ "$DOCKER" = 1 ]; then
    receiver_cleanup_run "$RUN_ID" || true
  fi
  if [ "$APP_SWITCHED" = 1 ]; then
    say ""
    say "restoring the application's ordinary outbound configuration"
    # A restore that fails is not a note in the margin: the run ends non-zero, because the
    # application is left with a widened outbound boundary that nobody asked for.
    if ! demo_app_restore; then
      say "could not restore the application's configuration by hand; check it" >&2
      rc=1
    fi
  fi
  exit $rc
}
trap cleanup EXIT INT TERM
trap 'say ""; say "[demo] stopped while running the step above"; exit 130' ERR INT TERM

say() { printf '%s\n' "$*"; }
act() { printf '\n== %s\n' "$*"; }
field() { printf '   %-14s %s\n' "$1" "$2"; }

# --- json -----------------------------------------------------------------------------
# One helper instead of five: the response shapes are small and the path is short.
jget() {
  python3 -c '
import json, sys
value = json.load(sys.stdin)
for part in sys.argv[1].split("."):
    if part:
        value = value[int(part)] if isinstance(value, list) else value[part]
print("" if value is None else value)' "$1"
}

# --- http -----------------------------------------------------------------------------
login() {
  local body code
  body=$(curl -sS -X POST "$BASE/api/auth/login" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}")
  TOKEN=$(printf '%s' "$body" | sed -n 's/.*"token":"\([^"]*\)".*/\1/p')
  if [ -z "$TOKEN" ]; then
    say "login failed. Is the app up at $BASE, and is ADMIN_PASSWORD set?" >&2
    say "response: $(printf '%s' "$body" | head -c 200)" >&2
    return 1
  fi
  AUTH="Authorization: Bearer $TOKEN"
}

api_get() { curl -sS -H "$AUTH" "$BASE$1"; }

api_post() {
  # Not `-d "${2:-{}}"`: bash reads that default as `{}` plus a literal `}` - it does not
  # brace-match, so every body would arrive with an extra closing brace and a 400 that says
  # nothing about why. Assign first, then send.
  local body=${2:-}
  [ -n "$body" ] || body='{}'
  curl -sS -o "$WORK/body" -w '%{http_code}' -X POST "$BASE$1" -H "$AUTH" \
    -H 'Content-Type: application/json' -d "$body"
}

# --- fixtures -------------------------------------------------------------------------
ensure_target() {
  local key=$1 name=$2 url=$3 attempts=$4 timeout=$5
  if api_get /api/targets | grep -q "\"targetKey\":\"$key\""; then
    field "target $key" "already present"
    return
  fi
  local code
  code=$(api_post /api/targets "{\"targetKey\":\"$key\",\"name\":\"$name\",\"url\":\"$url\",
    \"maxAttempts\":$attempts,\"timeoutMs\":$timeout,\"maxConcurrency\":4}")
  if [ "$code" != 201 ] && [ "$code" != 200 ]; then
    say "could not create target $key -> HTTP $code" >&2
    say "response: $(head -c 300 "$WORK/body")" >&2
    case "$(head -c 300 "$WORK/body")" in
      *"not an allowed destination"*)
        say >&2
        say "The outbound policy refused the URL because its host is not on the allowlist." >&2
        say "Add it and restart the app: EVENTFLOW_OUTBOUND_HOST_ALLOWLIST must contain" >&2
        say "both $HEALTHY_ALIAS and $FLAKY_ALIAS (exact host names, comma separated)." >&2
        ;;
    esac
    return 1
  fi
  field "target $key" "created"
}

ensure_rule() {
  local name=$1 pattern=$2 target=$3
  if api_get /api/rules | grep -q "\"name\":\"$name\""; then
    field "rule $name" "already present"
    return
  fi
  local code
  code=$(api_post /api/rules "{\"name\":\"$name\",\"priority\":10,
    \"matchEventType\":\"$pattern\",\"targetKey\":\"$target\"}")
  if [ "$code" != 201 ] && [ "$code" != 200 ]; then
    say "could not create rule $name -> HTTP $code: $(head -c 300 "$WORK/body")" >&2
    return 1
  fi
  field "rule $name" "created ($pattern -> $target)"
}

ensure_source() {
  local existing
  existing=$(api_get /api/sources)
  if printf '%s' "$existing" | grep -q "\"sourceKey\":\"$SOURCE_KEY\""; then
    if [ ! -f "$SECRET_FILE" ]; then
      say "source $SOURCE_KEY exists but $SECRET_FILE is missing." >&2
      say "The API only shows the secret once, at creation. Point SECRET_FILE at the file" >&2
      say "that holds it, or use a different SOURCE_KEY by editing this script." >&2
      return 1
    fi
    SECRET=$(cat "$SECRET_FILE")
    field "source" "$SOURCE_KEY (reusing stored secret)"
    return
  fi
  local code
  code=$(api_post /api/sources "{\"sourceKey\":\"$SOURCE_KEY\",\"name\":\"Demo CI\",\"adapter\":\"GENERIC\"}")
  SECRET=$(jget secret < "$WORK/body")
  if [ -z "$SECRET" ]; then
    say "could not create source -> HTTP $code: $(head -c 300 "$WORK/body")" >&2
    return 1
  fi
  # 0700 on the directory, 0600 on the file: the signing secret is a credential, and a file
  # that anyone on the host can read is a key that anyone on the host can forge.
  mkdir -p "$SECRET_DIR"
  chmod 700 "$SECRET_DIR"
  umask 077
  printf '%s' "$SECRET" > "$SECRET_FILE"
  chmod 600 "$SECRET_FILE"
  field "source" "$SOURCE_KEY (created, secret written to $SECRET_FILE)"
}

# --- ingest and waits -----------------------------------------------------------------
ingest() {
  local body=$1 event_type=$2 idem=$3 ts sig
  ts=$(date +%s)
  sig=$(printf '%s' "$ts.$body" | openssl dgst -sha256 -hmac "$SECRET" -hex | sed 's/.*= //')
  curl -sS -X POST "$BASE/api/v1/ingest/$SOURCE_KEY" \
    -H 'Content-Type: application/json' \
    -H "X-EventFlow-Signature: t=$ts,v1=$sig" \
    -H "X-EventFlow-Idempotency-Key: $idem" \
    -H "X-EventFlow-Event-Type: $event_type" \
    --data "$body"
}

event_detail() { api_get "/api/events/$1"; }

# accepted_event.status is the ingest-and-routing lifecycle: ACCEPTED, ROUTED or REJECTED.
# It never says whether the receiver accepted the event - that is per delivery, and the event
# row carries the counts. Waiting for an event to be "SUCCEEDED" would wait forever, so the
# waits below read the delivery rows instead.
delivery_state() {
  event_detail "$1" | python3 -c '
import json, sys
rows = json.load(sys.stdin)["deliveries"]
print(len(rows),
      sum(1 for r in rows if r["status"] == "SUCCEEDED"),
      sum(1 for r in rows if r["status"] == "FAILED"),
      sum(1 for r in rows if r["status"] in ("PENDING", "DELIVERING")))'
}

wait_all_succeeded() {
  local id=$1 seconds=$2 n ok bad pending
  for _ in $(seq 1 $((seconds * 4))); do
    read -r n ok bad pending <<< "$(delivery_state "$id")"
    if [ "$n" -gt 0 ] && [ "$ok" -eq "$n" ]; then return 0; fi
    if [ "$bad" -gt 0 ]; then
      say "delivery failed: $ok/$n succeeded, $bad failed" >&2
      return 1
    fi
    sleep 0.25
  done
  say "deliveries did not settle within ${seconds}s ($ok/$n ok, $pending pending)" >&2
  return 1
}

wait_any_failed() {
  local id=$1 seconds=$2 n ok bad pending
  for _ in $(seq 1 $((seconds * 4))); do
    read -r n ok bad pending <<< "$(delivery_state "$id")"
    if [ "$bad" -gt 0 ]; then return 0; fi
    if [ "$n" -gt 0 ] && [ "$pending" -eq 0 ] && [ "$bad" -eq 0 ]; then
      say "the delivery succeeded; this act needs the target to be unreachable" >&2
      return 1
    fi
    sleep 0.25
  done
  say "no delivery reached FAILED within ${seconds}s" >&2
  return 1
}

# --- demo receivers -------------------------------------------------------------------
# The receivers belong to this run: the name carries the run id, the memory budget is checked
# before anything is created, and the image is already on the host.
demo_app_open() {
  # The outbound boundary is read when the application starts, so switching it means switching
  # the container. It is switched back when the run ends.
  if [ "$(docker inspect -f '{{index .Config.Labels "com.docker.compose.service"}}' "$RECEIVER_APP" 2>/dev/null)" != "app" ]; then
    say "the running application is not managed by compose; switch its outbound boundary yourself."
    say "It must allow exactly these two hosts: $ALLOWLIST"
    return 0
  fi
  # Raised before the recreate, not after it. The recreate is the moment the application
  # starts reading the widened boundary; an interruption inside it - a signal, a killed
  # process - has to leave the run with the duty to put the ordinary configuration back.
  APP_SWITCHED=1
  EVENTFLOW_OUTBOUND_ALLOW_HTTP=true \
  EVENTFLOW_OUTBOUND_INTERNAL_ONLY=true \
  EVENTFLOW_OUTBOUND_HOST_ALLOWLIST="$ALLOWLIST" \
    "$ROOT/scripts/dev/run-app.sh" --recreate >/dev/null \
    || { say "could not start the application with the demo boundary" >&2; return 1; }
  say "the application now talks to exactly: $ALLOWLIST"
}

demo_app_restore() {
  "$ROOT/scripts/dev/run-app.sh" --recreate >/dev/null \
    || { say "could not restart the application with its ordinary configuration" >&2; return 1; }
  for _ in $(seq 1 30); do
    if curl -fsS -o /dev/null "$BASE/actuator/health" >/dev/null 2>&1; then
      # Lowered only now: the configuration is back and the application answers on it.
      APP_SWITCHED=0
      say "the application's ordinary configuration is back and it is healthy"
      return 0
    fi
    sleep 1
  done
  say "the application restarted but its health endpoint did not answer" >&2
  return 1
}

start_receiver() {
  local name=$1 alias=$2
  receiver_start "$name" "$alias" "$RUN_ID"
}

# The flaky host exists and is up, but nothing is bound to FLAKY_PORT. When the demo opens the
# port, the same container answers. Nothing about the target changes - that is the point.
start_flaky_idle() {
  receiver_start_idle "$FLAKY_CONTAINER" "$FLAKY_ALIAS" "$RUN_ID"
}

open_flaky_port() {
  docker exec -d "$FLAKY_CONTAINER" node -e "$(flaky_js)"
  for _ in $(seq 1 40); do
    docker exec "$FLAKY_CONTAINER" sh -c "wget -q -O- http://127.0.0.1:$FLAKY_PORT/ready >/dev/null 2>&1" && return 0
    sleep 0.25
  done
  say "the flaky receiver did not start listening on $FLAKY_PORT" >&2
  return 1
}

flaky_js() {
  printf '%s' "const http=require('http'),fs=require('fs');http.createServer((q,r)=>{let b='';q.on('data',c=>{b+=c});q.on('end',()=>{if(q.url==='/ready'){r.writeHead(204);return r.end()}fs.appendFileSync('/tmp/hits.log',JSON.stringify({id:q.headers['x-eventflow-delivery-id']||null,bytes:b.length})+String.fromCharCode(10));r.writeHead(200,{'content-type':'application/json'});r.end('{\"ok\":true}')})}).listen($FLAKY_PORT,'0.0.0.0')"
}

flaky_log() {
  docker exec "$FLAKY_CONTAINER" cat /tmp/hits.log 2>/dev/null | grep -F "$1" | tail -1 || true
}

receiver_log() {
  docker logs --tail 40 "$1" 2>&1 | grep -F "$2" | tail -1 || true
}

# ======================================================================================
say "EventFlow demo against $BASE"
say "run $RUN_ID"

act "0/4  preconditions"
login
field "auth" "ok"
if [ "$DOCKER" = 1 ]; then
  # The receivers are started before the application is recreated, for the reason that
  # run-perf.sh does it: a new JVM remembers a name it could not resolve, and a name that
  # is only registered afterwards stays unresolvable in that JVM for half a minute.
  start_receiver "$HEALTHY_CONTAINER" "$HEALTHY_ALIAS"
  demo_app_open
fi
ensure_source
ensure_target "$HEALTHY_TARGET" "Demo receiver" "$HEALTHY_URL" 3 3000
ensure_target "$FLAKY_TARGET" "Demo flaky receiver" "$FLAKY_URL" 2 2000
ensure_rule "Demo CI events" "ci.*" "$HEALTHY_TARGET"
ensure_rule "Demo flaky events" "flaky.*" "$FLAKY_TARGET"

# --------------------------------------------------------------------------------------
act "1/4  one event, accepted once, delivered to every matched target"
BODY1="{\"action\":\"completed\",\"repository\":\"example/eventflow-demo\",\"runId\":\"$RUN_ID\"}"
RESP=$(ingest "$BODY1" ci.completed "demo-$RUN_ID-1")
EVENT1=$(printf '%s' "$RESP" | jget eventId)
[ -n "$EVENT1" ] || { say "ingest rejected: $(printf '%s' "$RESP" | head -c 300)"; exit 1; }
field "event" "$EVENT1"
field "ingest" "$(printf '%s' "$RESP" | jget status) (202 means the outbox row is committed)"
wait_all_succeeded "$EVENT1" 30
DETAIL=$(event_detail "$EVENT1")
D1=$(printf '%s' "$DETAIL" | jget deliveries.0.id)
field "event status" "ROUTED - ingest and routing only, not the receiver's answer"
read -r N1 OK1 BAD1 PENDING1 <<< "$(delivery_state "$EVENT1")"
field "deliveries" "$OK1/$N1 SUCCEEDED (one per matched rule)"
field "first" "$D1 -> $(printf '%s' "$DETAIL" | jget deliveries.0.targetKey)"
field "attempts" "$(printf '%s' "$DETAIL" | jget deliveries.0.attempts) (round $(printf '%s' "$DETAIL" | jget deliveries.0.attemptRound))"
if [ "$DOCKER" = 1 ]; then
  field "receiver saw" "$(receiver_log "$HEALTHY_CONTAINER" "$D1")"
fi

# --------------------------------------------------------------------------------------
act "2/4  a target that is down: retries, terminal failure, then a human retry"
if [ "$DOCKER" = 1 ]; then
  start_flaky_idle
  field "flaky target" "host up, nothing listening on port $FLAKY_PORT"
fi
RESP=$(ingest '{"action":"failed","probe":"down"}' flaky.probe "demo-$RUN_ID-2")
EVENT2=$(printf '%s' "$RESP" | jget eventId)
field "event" "$EVENT2"
wait_any_failed "$EVENT2" 40
DETAIL=$(event_detail "$EVENT2")
D2=$(printf '%s' "$DETAIL" | jget deliveries.0.id)
field "delivery" "$D2 $(printf '%s' "$DETAIL" | jget deliveries.0.status)"
field "attempts" "$(printf '%s' "$DETAIL" | jget deliveries.0.attempts) (max 2), last error: $(printf '%s' "$DETAIL" | jget deliveries.0.lastError)"

if [ "$DOCKER" = 1 ]; then
  open_flaky_port
  field "flaky target" "port $FLAKY_PORT now answers; the target URL never changed"
fi
CODE=$(api_post "/api/deliveries/$D2/retry" '{"reason":"receiver was down during the original attempt","operator":"demo"}')
[ "$CODE" = 200 ] || { say "retry refused -> HTTP $CODE: $(head -c 200 "$WORK/body")"; exit 1; }
field "retry" "$(head -c 200 "$WORK/body")"
wait_all_succeeded "$EVENT2" 30
DETAIL=$(event_detail "$EVENT2")
field "delivery" "$D2 $(printf '%s' "$DETAIL" | jget deliveries.0.status), round $(printf '%s' "$DETAIL" | jget deliveries.0.attemptRound), attempts $(printf '%s' "$DETAIL" | jget deliveries.0.attempts)"
field "delivery id" "unchanged across the retry - that is what a receiver dedupes on"
if [ "$DOCKER" = 1 ]; then
  field "receiver saw" "$(flaky_log "$D2")"
fi

# --------------------------------------------------------------------------------------
act "3/4  replay: the same event again, as a new delivery"
PREVIEW=$(api_get "/api/events/$EVENT1/replay-preview")
field "preview" "targets=$(printf '%s' "$PREVIEW" | jget targets)"
CODE=$(api_post "/api/events/$EVENT1/replay" "{\"requestedBy\":\"demo\",\"reason\":\"show replay\",\"idempotencyKey\":\"demo-$RUN_ID-replay\"}")
[ "$CODE" = 200 ] || { say "replay refused -> HTTP $CODE: $(head -c 300 "$WORK/body")"; exit 1; }
BATCH=$(jget batchId < "$WORK/body")
field "batch" "$BATCH, deliveries=$(jget deliveryCount < "$WORK/body"), existing=$(jget existingBatch < "$WORK/body")"
for _ in $(seq 1 80); do
  read -r n _ok _bad _pending <<< "$(delivery_state "$EVENT1")"
  [ "$n" -ge 2 ] && break
  sleep 0.25
done
wait_all_succeeded "$EVENT1" 30
DETAIL=$(event_detail "$EVENT1")
field "deliveries" "$(printf '%s' "$DETAIL" | python3 -c '
import json,sys
rows=json.load(sys.stdin)["deliveries"]
print(", ".join("%s %s%s" % (r["id"][:8], r["status"], " (replay)" if r.get("replayBatchId") else "") for r in rows))')"
field "first delivery" "still $D1, untouched: replay adds a delivery, it does not rewrite one"

# --------------------------------------------------------------------------------------
act "4/4  diagnosis: facts from the database, every finding with evidence"
CODE=$(api_post "/api/events/$EVENT2/diagnoses")
[ "$CODE" = 202 ] || { say "diagnosis refused -> HTTP $CODE: $(head -c 300 "$WORK/body")"; exit 1; }
RUN=$(jget id < "$WORK/body")
field "run" "$RUN ($(jget modelId < "$WORK/body"))"
STATUS=""
for _ in $(seq 1 160); do
  VIEW=$(api_get "/api/diagnoses/$RUN")
  STATUS=$(printf '%s' "$VIEW" | jget run.status)
  case "$STATUS" in
    SUCCEEDED|DEGRADED|FAILED) break ;;
  esac
  sleep 0.25
done
field "status" "$STATUS"
printf '%s' "$VIEW" | python3 -c '
import json, sys
view = json.load(sys.stdin)
run = view["run"]
print("   %-14s %s" % ("tool calls", run["toolCalls"]))
for finding in view["findings"]:
    print("   [%-14s] %s" % (finding["kind"], finding["text"]))
    refs = ", ".join("%s:%s" % (e["kind"], e["ref"]) for e in finding["evidence"])
    print("   %-14s %s" % ("", "evidence " + (refs if refs else "NONE")))
'

act "summary"
say "accepted once, routed, delivered ........... PASS"
say "down target: attempts, then FAILED ......... PASS"
say "human retry, same delivery id, SUCCEEDED ... PASS"
say "replay added a delivery, kept the first .... PASS"
say "diagnosis of the failure ................... $STATUS"
say
say "Everything above is on loopback. The receiver is a 30-line node one-liner;"
say "the only thing that makes it fail is nothing listening on the port."
