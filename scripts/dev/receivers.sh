#!/usr/bin/env bash
# Receivers that exist only while a demonstration or a measurement needs them.
#
# A receiver is a container on the network the running application is on, under a name the
# application's outbound policy allows. Four things have to be true of it:
#
#   * it is identified - a label carries the run id, so a cleanup removes this run's
#     containers and never somebody else's;
#   * it fits - the memory limits of everything that would run at the same time are checked
#     before a new container is created, because the host has a budget and a demonstration
#     that pushes the machine over it takes the application down with it;
#   * it is local - the image is already on the host and is never pulled, because this host
#     does not add egress;
#   * it is not a resident service - the day-to-day stack contains no receiver, and the
#     demonstration starts and stops exactly what it needs.
#
# Sourced, not executed.

set -uo pipefail

RECEIVER_PROJECT=${RECEIVER_PROJECT:-eventflow-dev}
RECEIVER_APP=${RECEIVER_APP:-eventflow-dev-app}
RECEIVER_IMAGE=${RECEIVER_IMAGE:-node:22-alpine}
RECEIVER_MEMORY=${RECEIVER_MEMORY:-128m}
# The limit every EventFlow container together may carry, in MiB. The four services of the
# stack are 3,328 MiB of it; two receivers fit in what is left.
RECEIVER_BUDGET_MIB=${RECEIVER_BUDGET_MIB:-3584}
RECEIVER_LABEL=${RECEIVER_LABEL:-com.eventflow.receiver}

receiver_note() { printf '    ok  %s\n' "$*"; }
receiver_warn() { printf '    !!  %s\n' "$*"; }
receiver_die() { printf '\nFAILED: %s\n' "$*" >&2; exit 1; }

# The network the running application is on. Asking the container is the only way to be right:
# the network name is a property of the deployment, not a constant to be repeated in scripts.
receiver_network() {
  docker inspect "$RECEIVER_APP" \
    --format '{{range $name, $conf := .NetworkSettings.Networks}}{{$name}}{{"\n"}}{{end}}' 2>/dev/null \
    | head -1
}

# The sum of the memory limits of every EventFlow container that is running right now.
receiver_budget_used() {
  local names c total=0
  names=$({
    docker ps --filter "label=com.docker.compose.project=$RECEIVER_PROJECT" --format '{{.Names}}'
    docker ps --filter "name=^${RECEIVER_APP}\$" --format '{{.Names}}'
    docker ps --filter "label=$RECEIVER_LABEL" --format '{{.Names}}'
  } | sort -u)
  for c in $names; do
    total=$((total + $(docker inspect -f '{{.HostConfig.Memory}}' "$c" 2>/dev/null || echo 0)))
  done
  printf '%s' $((total / 1024 / 1024))
}

# Refuse to start a container that does not fit. The check is on limits, not on usage: usage
# says what is happening now, limits say what is allowed.
receiver_budget_check() {
  local needed=$1 used
  used=$(receiver_budget_used)
  if [ $((used + needed)) -gt "$RECEIVER_BUDGET_MIB" ]; then
    receiver_die "a receiver needs ${needed} MiB and ${used} MiB of the ${RECEIVER_BUDGET_MIB} MiB budget is already committed.
     Stop something first, or run the demonstration when the stack is smaller."
  fi
  receiver_note "budget: ${used} MiB committed, ${needed} MiB requested, ${RECEIVER_BUDGET_MIB} MiB allowed"
}

# receiver_start <name> <alias> <run-id> [delay-ms]
#
# The name is the container name, the alias is the host name the application will use. They
# are different on purpose: the alias is part of the application's configuration and therefore
# part of the exact host list the outbound policy allows.
receiver_start() {
  local name=$1 alias=$2 run_id=$3 delay=${4:-0}
  local network
  network=$(receiver_network)
  [ -n "$network" ] || receiver_die "could not find the network of $RECEIVER_APP; is the application running?"

  receiver_budget_check 128

  # A container with this name may exist from an earlier run. It is this project's receiver
  # only if the label says so; anything else is left alone.
  local existing
  existing=$(docker ps -aq --filter "name=^${name}\$" 2>/dev/null || true)
  if [ -n "$existing" ]; then
    if [ "$(docker inspect -f "{{index .Config.Labels \"$RECEIVER_LABEL\"}}" "$existing" 2>/dev/null)" = "$run_id" ]; then
      docker rm -f "$existing" >/dev/null 2>&1 || true
    else
      receiver_die "a container named $name already exists and is not one of this run's.
     Inspect it first: it may still be serving something."
    fi
  fi

  docker run -d --name "$name" \
    --network "$network" --network-alias "$alias" \
    --memory "$RECEIVER_MEMORY" --memory-swap "$RECEIVER_MEMORY" \
    --pull never \
    --label "$RECEIVER_LABEL=$run_id" \
    --log-driver json-file --log-opt max-size=5m --log-opt max-file=2 \
    -e DELAY_MS="$delay" \
    "$RECEIVER_IMAGE" node -e '
const http = require("http");
const delay = Number(process.env.DELAY_MS || 0);
http.createServer((req, res) => {
  let body = "";
  req.on("data", (chunk) => { body += chunk; });
  req.on("end", () => {
    console.log(JSON.stringify({
      id: req.headers["x-eventflow-delivery-id"] || null,
      bytes: body.length,
      path: req.url,
    }));
    const answer = () => {
      res.writeHead(200, { "content-type": "application/json" });
      res.end("{\"ok\":true}");
    };
    if (delay > 0) { setTimeout(answer, delay); } else { answer(); }
  });
}).listen(9000, "0.0.0.0");' >/dev/null || receiver_die "could not start the receiver $name"

  for _ in $(seq 1 40); do
    docker exec "$name" sh -c 'wget -q -O /dev/null http://127.0.0.1:9000/hook' >/dev/null 2>&1 && break
    sleep 0.25
  done
  receiver_note "receiver $name is listening as $alias on $network"

  # Now the check that matters: the application has to be able to reach it. The container
  # listening on its own loopback says nothing about the name the application uses, and a
  # name the application cannot resolve is remembered as unresolvable for half a minute.
  receiver_wait_reachable "$alias" "$name"
}

# Wait until the name resolves and the port answers from the application's own container.
# The application's JVM is what does the resolving, so the check is done from there.
receiver_wait_reachable() {
  local alias=$1 name=$2
  [ -n "$RECEIVER_APP" ] || return 0
  docker inspect "$RECEIVER_APP" >/dev/null 2>&1 || return 0
  for _ in $(seq 1 40); do
    if docker exec "$RECEIVER_APP" sh -c "nc -z -w 2 $alias 9000" >/dev/null 2>&1; then
      receiver_note "the application can reach $alias"
      return 0
    fi
    sleep 0.25
  done
  receiver_die "the application cannot reach $alias (container $name is up, but the name does
     not resolve or the port is closed from where the application looks).
     A name that does not resolve is remembered as unresolvable for half a minute, so a
     measurement started now would fail every delivery against a receiver that is answering."
}

# Remove every container this run created, and nothing else.
receiver_cleanup_run() {
  local run_id=$1 ids
  ids=$(docker ps -aq --filter "label=$RECEIVER_LABEL=$run_id" 2>/dev/null || true)
  if [ -n "$ids" ]; then
    # shellcheck disable=SC2086
    docker rm -f $ids >/dev/null 2>&1 || receiver_warn "could not remove every receiver of run $run_id"
    receiver_note "removed the receivers of run $run_id"
  else
    receiver_note "run $run_id left no receiver behind"
  fi
}

# receiver_start_idle <name> <alias> <run-id>
#
# A container that is up but does not answer on the port the target points at. It exists so
# that "the host resolves and nothing answers" can be shown separately from "the host does not
# exist": a name that does not resolve sits in the JVM's negative DNS cache for ten seconds,
# which would turn a delivery question into a timing question.
receiver_start_idle() {
  local name=$1 alias=$2 run_id=$3
  local network
  network=$(receiver_network)
  [ -n "$network" ] || receiver_die "could not find the network of $RECEIVER_APP; is the application running?"
  receiver_budget_check 128

  local existing
  existing=$(docker ps -aq --filter "name=^${name}\$" 2>/dev/null || true)
  if [ -n "$existing" ]; then
    if [ "$(docker inspect -f "{{index .Config.Labels \"$RECEIVER_LABEL\"}}" "$existing" 2>/dev/null)" = "$run_id" ]; then
      docker rm -f "$existing" >/dev/null 2>&1 || true
    else
      receiver_die "a container named $name already exists and is not one of this run's."
    fi
  fi

  docker run -d --name "$name" \
    --network "$network" --network-alias "$alias" \
    --memory "$RECEIVER_MEMORY" --memory-swap "$RECEIVER_MEMORY" \
    --pull never \
    --label "$RECEIVER_LABEL=$run_id" \
    --log-driver json-file --log-opt max-size=5m --log-opt max-file=2 \
    "$RECEIVER_IMAGE" node -e 'setTimeout(() => {}, 3600000)' >/dev/null \
    || receiver_die "could not start the idle receiver $name"
  receiver_note "idle receiver $name is up as $alias, answering nothing"
}
