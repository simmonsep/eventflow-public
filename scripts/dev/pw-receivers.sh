#!/usr/bin/env bash
#
# The controlled receiver for the local browser-test stack.
#
# It lives on the same compose network as the application, under the alias the application's
# outbound allowlist names, and it publishes nothing: no host port, no public interface.
#
#   pw-receivers.sh start [network] [alias]
#   pw-receivers.sh control <fail|ok> [network]
#   pw-receivers.sh state [network]
#   pw-receivers.sh stop [network]
set -uo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
NAME=pw-controlled-receiver
IMAGE=node:22-alpine
LOG_DIR=$ROOT/.pw-local/receiver-logs
PROGRAM=$ROOT/scripts/perf/pw-receiver.js
# Docker Desktop on Windows mounts host paths in Windows form; inside Git Bash `cygpath -w`
# performs that conversion. On Linux the path is already the right one.
if command -v cygpath >/dev/null 2>&1; then
  LOG_DIR_MOUNT=$(cygpath -w "$LOG_DIR")
  PROGRAM_MOUNT=$(cygpath -w "$PROGRAM")
else
  LOG_DIR_MOUNT=$LOG_DIR
  PROGRAM_MOUNT=$PROGRAM
fi

case "${1:-}" in
  start)
    NETWORK=${2:-eventflow-pw_default}; ALIAS=${3:-pw-receiver}
    mkdir -p "$LOG_DIR"; : > "$LOG_DIR/deliveries.log"
    docker rm -f "$NAME" >/dev/null 2>&1 || true
    # The only published port is the control endpoint, and it is bound to loopback: the test
    # process has to be able to flip the receiver, but nothing outside this machine can.
    # MSYS_NO_PATHCONV: Git Bash would rewrite `/receiver.js` into a Windows host path before
    # docker sees it, which produces a mounted file that node cannot find.
    MSYS_NO_PATHCONV=1 docker run -d --name "$NAME" --network "$NETWORK" --network-alias "$ALIAS" \
      -p "127.0.0.1:${PW_RECEIVER_PORT:-9009}:9000" \
      --pull never --memory 128m --memory-swap 128m \
      -v "$PROGRAM_MOUNT:/receiver.js:ro" -v "$LOG_DIR_MOUNT:/logs" \
      -e PORT=9000 -e RECEIVER_LOG=/logs/deliveries.log \
      "$IMAGE" node /receiver.js >/dev/null
    printf '    receiver %s on %s (log %s)\n' "$ALIAS" "$NETWORK" "$LOG_DIR/deliveries.log"
    ;;
  control)
    MODE=${2:-}
    [ "$MODE" = fail ] || [ "$MODE" = ok ] || { echo "usage: control fail|ok [network]" >&2; exit 2; }
    FLAG=0; [ "$MODE" = fail ] && FLAG=1
    docker exec "$NAME" node -e "fetch('http://127.0.0.1:9000/control?fail=$FLAG',{method:'POST'})" >/dev/null
    printf '    receiver now %s\n' "$MODE"
    ;;
  state)
    docker exec "$NAME" node -e "fetch('http://127.0.0.1:9000/state').then(r=>r.json()).then(console.log)"
    ;;
  stop)
    docker rm -f "$NAME" >/dev/null 2>&1 || true
    echo '    receiver removed'
    ;;
  *)
    echo "usage: pw-receivers.sh start [network] [alias] | control fail|ok | state | stop" >&2
    exit 2
    ;;
esac
