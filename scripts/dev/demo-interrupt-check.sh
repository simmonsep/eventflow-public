#!/usr/bin/env bash
# Controlled re-verification: interrupt the demo while the application is being recreated,
# and check that the ordinary outbound configuration is put back.
#
# The failure this closes: the demo raised its "the configuration was switched" flag only
# after the application had been recreated with the widened boundary. A run interrupted
# inside that recreate left the application with a boundary nobody asked for and nothing
# restoring it. The flag is now raised before the switch.
#
# The demo under test is chosen with DEMO_SCRIPT, so the same check can be pointed at the
# old script and at the new one - the difference between them is the whole point.
#
# This one is not part of the automated suite: it restarts the running application twice,
# so it belongs to a maintenance window, not to a build.
#
# Usage:  bash scripts/dev/demo-interrupt-check.sh
# Env:    DEMO_SCRIPT, APP, BASE, SOURCE, LOG, OUT, REPAIR
set -uo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
SOURCE=${SOURCE:-$ROOT}
APP=${APP:-eventflow-dev-app}
BASE=${BASE:-http://127.0.0.1:3180}
DEMO_SCRIPT=${DEMO_SCRIPT:-scripts/demo/demo.sh}
LOG=${LOG:-/tmp/demo-interrupt.log}
OUT=${OUT:-/tmp/demo-interrupt-result.txt}
# Whether to put the ordinary configuration back by hand when the demo did not. The check
# must not leave the host in the state it is testing for.
REPAIR=${REPAIR:-1}

app_env() {
  docker inspect "$APP" --format '{{range .Config.Env}}{{println .}}{{end}}' 2>/dev/null \
    | grep -E 'EVENTFLOW_OUTBOUND_(ALLOW_HTTP|HOST_ALLOWLIST|INTERNAL_ONLY)' | sort | tr '\n' ' '
}

echo "== the baseline"
BASELINE=$(app_env)
echo "   $BASELINE"

cd "$SOURCE" || exit 1
# Job control gives the background job a process group of its own, so the group can be
# signalled the way a Ctrl-C reaches it. `pgrep` would not do: the command line of the
# shell that started the demo contains the demo's path, and the match would land on the
# wrong process.
set -m
bash "$DEMO_SCRIPT" >"$LOG" 2>&1 &
DEMO_PID=$!
set +m
sleep 3
if ! kill -0 "$DEMO_PID" 2>/dev/null; then
  echo "!!  the demo did not start"
  tail -20 "$LOG"
  exit 2
fi
PGID=$(ps -o pgid= -p "$DEMO_PID" | tr -d ' ')
echo "== the demo runs as pid $DEMO_PID, process group $PGID"

WIDENED=0
for _ in $(seq 1 180); do
  now=$(app_env)
  case "$now" in
    *ALLOW_HTTP=true*) WIDENED=1; break ;;
  esac
  # The demo may finish before the poll sees the widened container; that is not the case
  # under test, and it is reported as such.
  if ! kill -0 "$DEMO_PID" 2>/dev/null; then break; fi
  sleep 1
done
NOW=$(app_env)
echo "== the application is now: $NOW"
if [ "$WIDENED" != 1 ]; then
  echo "!!  the boundary was never widened; the interrupt could not be timed"
  tail -20 "$LOG"
  exit 2
fi

echo "== interrupting the demo now, while the recreate is still running"
# The whole process group, the way a Ctrl-C reaches it: the demo and the recreate it is
# waiting for both get the signal.
kill -INT -"$PGID" 2>/dev/null
for _ in $(seq 1 60); do
  kill -0 "$DEMO_PID" 2>/dev/null || break
  sleep 1
done
wait "$DEMO_PID" 2>/dev/null
DEMO_EXIT=$?
echo "   the demo ended with $DEMO_EXIT"

echo "== waiting for the restore"
RESTORED=0
for _ in $(seq 1 180); do
  now=$(app_env)
  case "$now" in
    *ALLOW_HTTP=false*) RESTORED=1; break ;;
  esac
  sleep 1
done
AFTER=$(app_env)
echo "   the application is now: $AFTER"

HEALTH=$(curl -fsS "$BASE/actuator/health" 2>/dev/null | head -c 60)
echo "   health: ${HEALTH:-no answer}"

{
  echo "demo script: $DEMO_SCRIPT"
  echo "demo exit: $DEMO_EXIT"
  echo "baseline: $BASELINE"
  echo "widened: $NOW"
  echo "after: $AFTER"
  echo "restored: $RESTORED"
  echo "health: ${HEALTH:-no answer}"
  echo "--- the demo said ---"
  tail -25 "$LOG"
} >"$OUT"

echo "== the result is in $OUT"
cat "$OUT"

if [ "$RESTORED" != 1 ] && [ "$REPAIR" = 1 ]; then
  echo "== the ordinary configuration did not come back; putting it back by hand"
  bash scripts/dev/run-app.sh --recreate >/dev/null 2>&1
  sleep 3
  echo "   the application is now: $(app_env)"
fi

if [ "$RESTORED" = 1 ] && [ "$AFTER" = "$BASELINE" ]; then
  echo "RESULT: the ordinary configuration came back"
  exit 0
fi
echo "RESULT: the ordinary configuration did NOT come back"
exit 1
