#!/usr/bin/env bash
# Shared plumbing for the verification scripts. Sourced, not executed.
#
# Three things are needed by every verification run and none of them belong in the middle of a
# script: a place to run that is not the running instance, a way to put the machine back the
# way it was found, and a way to prove afterwards that only what this run created was removed.
#
# The rules this file exists to enforce:
#
#   * the running broker never sees test traffic - the verification run gets its own Kafka;
#   * nothing is deleted because of what it looks like. Every object this run removes is
#     removed because this run created it, and the proof is a label or a mount list - never a
#     difference between two listings of the whole host, never a wildcard, never a project
#     name that somebody typed in;
#   * nothing is deleted unless this run proved it owns the name it deletes by. A run that
#     was refused at the pre-flight, that could not take the lock, or that found the name
#     taken, removes nothing at all - the objects of the run that holds the name are not
#     this run's to delete;
#   * a step that failed is reported as failed. A cleanup that could not remove what it
#     owns, and a resident stack that did not come back, both end the script with a
#     non-zero exit code - a green build does not cover them;
#   * the resident stack is put back exactly as it was, and the report says whether that
#     worked, because a failed restore is not allowed to hide behind a green build;
#   * the machine has one verification lock. Two runs on one host would fight over the
#     resident stack, and the second one would restore a stack the first one had already
#     replaced.
#
# Every step reports its own status, and the exit code is the summary of those statuses.

set -uo pipefail

IT_ROOT=${IT_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}
IT_COMPOSE_FILE=${IT_COMPOSE_FILE:-$IT_ROOT/compose.yaml}
IT_OVERLAY_FILE=${IT_OVERLAY_FILE:-$IT_ROOT/scripts/dev/compose.it.yml}
IT_ENV_FILE=${IT_ENV_FILE:-$IT_ROOT/.env}
# The dev host keeps its real environment file outside the repository, next to the stack it
# describes. Falling back to it keeps the one-line invocation working there.
if [ ! -f "$IT_ENV_FILE" ] && [ -f ./.env ]; then
  IT_ENV_FILE=./.env
fi
IT_M2_CACHE=${IT_M2_CACHE:-./m2}
IT_BUILD_IMAGE=${IT_BUILD_IMAGE:-maven:3.9-eclipse-temurin-21}
IT_RECEIVER_IMAGE=${IT_RECEIVER_IMAGE:-node:22-alpine}
IT_RESIDENT_PROJECT=${IT_RESIDENT_PROJECT:-eventflow-dev}
IT_RESIDENT_APP=${IT_RESIDENT_APP:-eventflow-dev-app}
IT_BUILD_MEMORY=${IT_BUILD_MEMORY:-1024m}
# Lower case and digits only: Compose rejects a project name that has capitals in it.
IT_RUN_ID=${IT_RUN_ID:-$(date -u +%Y%m%d-%H%M%S)-$$}
IT_PROJECT=${IT_PROJECT:-eventflow-it-$IT_RUN_ID}
IT_WORK=${IT_WORK:-$(mktemp -d)}
# The build happens in a copy of the tree. The resident application mounts
# $IT_ROOT/target/eventflow-*.jar, and a verification run that overwrites that file changes
# what the running instance will start on its next restart - without saying so.
IT_BUILD_SRC=${IT_BUILD_SRC:-$IT_WORK/src}
# Where the evidence of a run is written. Each run gets its own directory.
IT_EVIDENCE_ROOT=${IT_EVIDENCE_ROOT:-}
IT_RECEIVER_NAME=""
# Whether this run actually created the receiver. The receiver is removed by its exact name,
# so a run that never started one must not remove the one somebody else started.
IT_RECEIVER_STARTED=0

# The resident stack, as it was found. Containers are recorded by id, not by name: a name is
# a label somebody can change, an id is the container.
IT_RESIDENT_IDS=()
IT_RESIDENT_NAMES=()
IT_RESIDENT_APP_ID=""
IT_RESIDENT_APP_HEALTH=""
# Whether the resident stack was actually stopped for the window. The restore only has
# something to do when it was; a run that failed before the pause has nothing to put back
# and says so instead of pretending it did.
IT_RESIDENT_PAUSED=0

# The objects this run is responsible for. Filled in before anything is removed.
IT_RUN_VOLUMES=()
IT_EXTERNAL_VOLUMES=()
IT_REMOVED_VOLUMES=0
IT_KEPT_VOLUMES=0
# Objects this run was supposed to remove and could not. A non-zero count is a failed
# cleanup, not a warning: the machine is left in a state nobody asked for.
IT_CLEANUP_ERRORS=0
# Whether this run owns the project name. It becomes true only after the name has been
# proved free of anything else, because the cleanup removes objects by that name. A run
# that refused at the pre-flight must not delete the objects of the run that holds the
# name - that is the one mistake a cleanup path can make that cannot be undone.
IT_OWNERSHIP_CONFIRMED=0

# The state of each step, reported in the summary and used for the exit code.
IT_STAGE_MAVEN=skipped
IT_STAGE_SMOKE=skipped
IT_STAGE_CLEANUP=skipped
IT_STAGE_RESTORE=skipped
IT_FAILURE=""

it_log() { printf '\n=== %s\n' "$*"; }
it_ok() { printf '    ok  %s\n' "$*"; }
it_warn() { printf '    !!  %s\n' "$*"; }
it_die() { printf '\nFAILED: %s\n' "$*" >&2; exit 1; }

# Record a failure. The stage names are fixed so that the summary can be read without
# knowing which script produced it.
it_fail() {
  local stage=$1 message=$2
  if [ -n "$IT_FAILURE" ]; then
    IT_FAILURE="$IT_FAILURE; $message"
  else
    IT_FAILURE=$message
  fi
  case "$stage" in
    maven) IT_STAGE_MAVEN=failed ;;
    smoke) IT_STAGE_SMOKE=failed ;;
    cleanup) IT_STAGE_CLEANUP=failed ;;
    restore) IT_STAGE_RESTORE=failed ;;
    *) ;;
  esac
  it_warn "$stage failed: $message"
}

it_stage_summary() {
  printf '\n=== stage summary\n'
  printf '    maven   %s\n' "$IT_STAGE_MAVEN"
  printf '    smoke   %s\n' "$IT_STAGE_SMOKE"
  printf '    cleanup %s\n' "$IT_STAGE_CLEANUP"
  printf '    restore %s\n' "$IT_STAGE_RESTORE"
  if [ "$IT_OWNERSHIP_CONFIRMED" != 1 ]; then
    printf '    note    the project name was never confirmed, so nothing was removed\n'
  fi
  if [ -n "$IT_FAILURE" ]; then
    printf '    failed at: %s\n' "$IT_FAILURE"
  fi
}

# The value of a key in the env file. The env file is the deployment's own format: KEY=VALUE,
# one per line, no export. Reading it here keeps the password out of the command line.
it_env_value() {
  local key=$1 line
  line=$(grep -m1 -E "^${key}=" "$IT_ENV_FILE" 2>/dev/null || true)
  [ -n "$line" ] || return 1
  printf '%s' "${line#*=}"
}

it_compose() {
  docker compose --project-name "$IT_PROJECT" --env-file "$IT_ENV_FILE" \
    -f "$IT_COMPOSE_FILE" -f "$IT_OVERLAY_FILE" "$@"
}

# ---------------------------------------------------------------------------------------------
# the lock: one verification at a time on one host
# ---------------------------------------------------------------------------------------------
it_lock_file() {
  if [ -n "${IT_LOCK_FILE:-}" ]; then
    printf '%s' "$IT_LOCK_FILE"
    return 0
  fi
  if [ -d . ] && [ -w . ]; then
    printf '%s' ./.locks/eventflow-verify.lock
  else
    printf '%s' "$IT_ROOT/target/eventflow-verify.lock"
  fi
}

it_lock_acquire() {
  local lock
  lock=$(it_lock_file)
  mkdir -p "$(dirname "$lock")" 2>/dev/null || true
  exec {IT_LOCK_FD}>"$lock" || it_die "cannot open the verification lock $lock"
  if ! flock -n "$IT_LOCK_FD"; then
    it_die "another verification run holds $lock; wait for it to finish"
  fi
  IT_LOCK_FILE=$lock
  it_ok "verification lock: $lock"
}

# ---------------------------------------------------------------------------------------------
# pre-flight
# ---------------------------------------------------------------------------------------------
it_preflight() {
  command -v docker >/dev/null || it_die "docker is not on PATH"
  docker compose version >/dev/null 2>&1 || it_die "the docker compose plugin is not available"
  command -v python3 >/dev/null || it_die "python3 is not on PATH (the scripts read JSON with it)"
  command -v flock >/dev/null || it_die "flock is not on PATH (the verification lock needs it)"
  [ -f "$IT_COMPOSE_FILE" ] || it_die "missing $IT_COMPOSE_FILE"
  [ -f "$IT_OVERLAY_FILE" ] || it_die "missing $IT_OVERLAY_FILE"
  [ -f "$IT_ENV_FILE" ] || it_die "missing $IT_ENV_FILE (set IT_ENV_FILE)"
  [ -d "$IT_M2_CACHE" ] || it_die "Maven cache $IT_M2_CACHE does not exist; set IT_M2_CACHE"
  [ -d "$IT_M2_CACHE/repository" ] \
    || it_die "Maven cache $IT_M2_CACHE has no repository directory; the build is offline"

  # No pull: this host may not add egress. A missing image is a blocker, not a download.
  docker image inspect "$IT_BUILD_IMAGE" >/dev/null 2>&1 \
    || it_die "build image $IT_BUILD_IMAGE is not present locally (this host does not add egress)"
  for img in postgres:16-alpine redis:8.10.2-alpine apache/kafka:4.0.0 node:22-alpine; do
    docker image inspect "$img" >/dev/null 2>&1 || it_die "image $img is not present locally"
  done
  it_ok "pre-flight passed (images present, no network needed)"
}

# The project name is not a free-form argument. It decides what gets removed at the end of
# the run, so it has to be one this script produced, and it must not be the resident one.
it_validate_project() {
  case "$IT_PROJECT" in
    eventflow-it-*[a-z0-9-]) ;;
    *) it_die "refusing to run: the project name must look like eventflow-it-<run id>, got '$IT_PROJECT'" ;;
  esac
  case "$IT_PROJECT" in
    *[!a-z0-9_-]*) it_die "refusing to run: the project name may only hold lower case letters, digits, '_' and '-'" ;;
  esac
  [ "$IT_PROJECT" != "$IT_RESIDENT_PROJECT" ] \
    || it_die "refusing to run: $IT_PROJECT is the resident project"
  [ "$IT_PROJECT" != "eventflow-it" ] \
    || it_die "refusing to run: a run id is required, 'eventflow-it' would collide with every other run"

  # Nothing may already exist under this name. A name that is taken means the id is not
  # unique, and a run that inherits somebody else's containers deletes them at the end.
  if docker ps -aq --filter "label=com.docker.compose.project=$IT_PROJECT" 2>/dev/null | grep -q .; then
    it_die "project $IT_PROJECT already has containers; the run id is not unique"
  fi
  if docker volume ls -q --filter "label=com.docker.compose.project=$IT_PROJECT" 2>/dev/null | grep -q .; then
    it_die "project $IT_PROJECT already has volumes; the run id is not unique"
  fi
  if docker network ls -q --filter "label=com.docker.compose.project=$IT_PROJECT" 2>/dev/null | grep -q .; then
    it_die "project $IT_PROJECT already has a network; the run id is not unique"
  fi
  # The name is free, so this run owns it. From here on the cleanup is allowed to remove
  # what carries this label - and only then. Every refusal above leaves the ownership
  # unconfirmed, which means the cleanup removes nothing at all: the objects of the run
  # that holds the name are not this run's to delete.
  IT_OWNERSHIP_CONFIRMED=1
  it_ok "project: $IT_PROJECT (fresh, not the resident project)"
}

# The names the isolated stack will use, read back from the rendered configuration. They are
# checked against the host before anything is created: a name that is already taken would
# either fail halfway through the run or, worse, attach to somebody else's container.
it_validate_rendered_names() {
  local rendered="$IT_WORK/compose-rendered.json"
  it_compose --profile app config --format json >"$rendered" 2>/dev/null \
    || it_die "could not render the compose configuration for $IT_PROJECT"

  local line kind name
  IT_RENDERED_CONTAINERS=()
  IT_RENDERED_VOLUMES=()
  IT_EXTERNAL_VOLUMES=()
  while IFS= read -r line; do
    [ -n "$line" ] || continue
    kind=${line%% *}
    name=${line#* }
    case "$kind" in
      container) IT_RENDERED_CONTAINERS+=("$name") ;;
      volume) IT_RENDERED_VOLUMES+=("$name") ;;
      external) IT_EXTERNAL_VOLUMES+=("$name") ;;
    esac
  done < <(python3 -c '
import json, sys
doc = json.load(open(sys.argv[1]))
project = sys.argv[2]
for name, svc in sorted(doc.get("services", {}).items()):
    print("container", svc.get("container_name") or "%s-%s-1" % (project, name))
for key, vol in sorted(doc.get("volumes", {}).items()):
    print("external" if vol.get("external") else "volume", vol.get("name") or "%s_%s" % (project, key))
' "$rendered" "$IT_PROJECT")

  [ ${#IT_RENDERED_CONTAINERS[@]} -gt 0 ] || it_die "the rendered configuration has no services"

  for name in "${IT_RENDERED_CONTAINERS[@]}"; do
    if docker ps -aq --filter "name=^${name}$" 2>/dev/null | grep -q .; then
      it_die "the container name $name is already taken on this host"
    fi
  done
  for name in "${IT_RENDERED_VOLUMES[@]}"; do
    if docker volume ls -q 2>/dev/null | grep -qx "$name"; then
      it_die "the volume $name already exists on this host"
    fi
  done
  it_ok "rendered names are free: ${IT_RENDERED_CONTAINERS[*]} / ${IT_RENDERED_VOLUMES[*]}"
}

# ---------------------------------------------------------------------------------------------
# the resident stack: paused for the window, restored afterwards
# ---------------------------------------------------------------------------------------------
it_resident_running() {
  docker ps --filter "label=com.docker.compose.project=$IT_RESIDENT_PROJECT" \
    --format '{{.ID}} {{.Names}} {{.Image}}'
}

# The machine has a memory budget and the running instance is not part of the question being
# answered, so it is stopped for the window. Only containers that were running when the window
# opened are started again afterwards; a service that was already down stays down.
it_pause_resident() {
  local list id name image
  list=$(it_resident_running)
  if [ -z "$list" ]; then
    it_ok "the resident stack is not running; nothing to pause"
    return 0
  fi
  while read -r id name image; do
    [ -n "$id" ] || continue
    IT_RESIDENT_IDS+=("$id")
    IT_RESIDENT_NAMES+=("$name")
    case "$name" in
      *-app)
        IT_RESIDENT_APP_ID=$id
        IT_RESIDENT_APP_HEALTH=$(docker inspect -f \
          '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' \
          "$id" 2>/dev/null || echo unknown)
        ;;
    esac
  done <<<"$list"
  # From here on the resident stack is this run's responsibility. The flag is raised before
  # the stop, not after it: a stop that fails halfway has still stopped something, and the
  # restore has to put that back.
  IT_RESIDENT_PAUSED=1
  docker stop "${IT_RESIDENT_IDS[@]}" >/dev/null || it_die "could not stop the resident stack"
  it_ok "paused ${#IT_RESIDENT_IDS[@]} resident container(s): ${IT_RESIDENT_NAMES[*]}"
}

it_wait_healthy() {
  # $1 = container id, $2 = seconds to wait.
  local id=$1 limit=${2:-90} i state
  for i in $(seq 1 "$limit"); do
    state=$(docker inspect -f \
      '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' \
      "$id" 2>/dev/null || echo missing)
    case "$state" in
      healthy|running) return 0 ;;
      missing|dead) return 1 ;;
    esac
    sleep 1
  done
  return 1
}

it_resume_resident() {
  if [ "$IT_RESIDENT_PAUSED" != 1 ]; then
    # Nothing was stopped, so there is nothing to put back. Calling this "ok" would claim a
    # restore that never happened, and the summary would then hide the difference between
    # "the stack came back" and "the stack was never touched".
    IT_STAGE_RESTORE=skipped
    it_ok "the resident stack was never paused; there is nothing to resume"
    return 0
  fi
  if [ ${#IT_RESIDENT_IDS[@]} -eq 0 ]; then
    IT_STAGE_RESTORE=ok
    it_ok "the resident stack was not running; nothing to resume"
    return 0
  fi
  local id
  # The data services first, by the ids that were recorded when the window opened.
  for id in "${IT_RESIDENT_IDS[@]}"; do
    [ "$id" = "$IT_RESIDENT_APP_ID" ] && continue
    if ! docker start "$id" >/dev/null 2>&1; then
      it_fail restore "could not start the data service $id"
      return 1
    fi
  done
  for id in "${IT_RESIDENT_IDS[@]}"; do
    [ "$id" = "$IT_RESIDENT_APP_ID" ] && continue
    if ! it_wait_healthy "$id" 120; then
      it_fail restore "the data service $id did not come back ready"
      return 1
    fi
  done
  # The application last: it connects at boot without a retry loop of its own, so it waits
  # for its database rather than racing it.
  if [ -n "$IT_RESIDENT_APP_ID" ]; then
    if ! docker start "$IT_RESIDENT_APP_ID" >/dev/null 2>&1; then
      it_fail restore "could not start the application $IT_RESIDENT_APP_ID"
      return 1
    fi
    if [ "$IT_RESIDENT_APP_HEALTH" = "healthy" ]; then
      if ! it_wait_healthy "$IT_RESIDENT_APP_ID" 150; then
        it_fail restore "the application did not come back healthy"
        return 1
      fi
    fi
  fi
  IT_STAGE_RESTORE=ok
  it_ok "resident stack resumed: ${IT_RESIDENT_NAMES[*]}"
}

# ---------------------------------------------------------------------------------------------
# volumes: created by this run are removed by this run, and only those
# ---------------------------------------------------------------------------------------------
# The bookkeeping happens before a single container is removed: once the containers are gone,
# the mount list that says which anonymous volume belongs to whom is gone with them.
it_record_run_volumes() {
  IT_RUN_VOLUMES=()
  local ids c v seen="" uniq=()
  ids=$(docker ps -aq --filter "label=com.docker.compose.project=$IT_PROJECT" 2>/dev/null || true)
  for c in $ids; do
    for v in $(docker inspect -f \
      '{{range .Mounts}}{{if eq .Type "volume"}}{{.Name}} {{end}}{{end}}' "$c" 2>/dev/null || true); do
      IT_RUN_VOLUMES+=("$v")
    done
  done
  # The volumes Compose created for this project carry its label; they belong to this run
  # because the project name is unique.
  for v in $(docker volume ls -q --filter "label=com.docker.compose.project=$IT_PROJECT" 2>/dev/null || true); do
    IT_RUN_VOLUMES+=("$v")
  done
  for v in "${IT_RUN_VOLUMES[@]}"; do
    [ -n "$v" ] || continue
    case " $seen " in *" $v "*) continue ;; esac
    seen="$seen $v"
    uniq+=("$v")
  done
  IT_RUN_VOLUMES=("${uniq[@]}")
  it_ok "recorded ${#IT_RUN_VOLUMES[@]} volume(s) this run is responsible for"
}

it_remove_run_volumes() {
  local v owner
  IT_REMOVED_VOLUMES=0
  IT_KEPT_VOLUMES=0
  for v in "${IT_RUN_VOLUMES[@]}"; do
    [ -n "$v" ] || continue
    # A volume that the configuration declares as external belongs to somebody else, even
    # though this run mounted it.
    local skip=0 e
    for e in "${IT_EXTERNAL_VOLUMES[@]}"; do
      [ "$e" = "$v" ] && skip=1
    done
    if [ $skip -eq 1 ]; then
      it_warn "keeping $v: the configuration declares it external"
      IT_KEPT_VOLUMES=$((IT_KEPT_VOLUMES + 1))
      continue
    fi
    owner=$(docker volume inspect -f '{{index .Labels "com.docker.compose.project"}}' \
      "$v" 2>/dev/null || echo "")
    case "$owner" in
      "$IT_PROJECT")
        if docker volume rm "$v" >/dev/null 2>&1; then
          it_ok "removed a volume this run created: $v"
          IT_REMOVED_VOLUMES=$((IT_REMOVED_VOLUMES + 1))
        else
          it_warn "could not remove $v (still in use?): remove it by hand"
          it_fail cleanup "could not remove the volume $v"
          IT_CLEANUP_ERRORS=$((IT_CLEANUP_ERRORS + 1))
          IT_KEPT_VOLUMES=$((IT_KEPT_VOLUMES + 1))
        fi
        ;;
      "")
        # No label at all: an anonymous volume that was mounted by one of this run's
        # containers and recorded above.
        if docker volume rm "$v" >/dev/null 2>&1; then
          it_ok "removed an anonymous volume this run created: $v"
          IT_REMOVED_VOLUMES=$((IT_REMOVED_VOLUMES + 1))
        else
          it_warn "could not remove $v (still in use?): remove it by hand"
          it_fail cleanup "could not remove the anonymous volume $v"
          IT_CLEANUP_ERRORS=$((IT_CLEANUP_ERRORS + 1))
          IT_KEPT_VOLUMES=$((IT_KEPT_VOLUMES + 1))
        fi
        ;;
      *)
        # Kept on purpose, not on failure: it belongs to somebody else.
        it_warn "keeping $v: it belongs to project '$owner', not to this run"
        IT_KEPT_VOLUMES=$((IT_KEPT_VOLUMES + 1))
        ;;
    esac
  done
}

it_teardown() {
  # The cleanup removes objects by the project label, and a label is only this run's when the
  # name was proved free before anything was created. A run that was refused - the pre-flight
  # said no, the lock was held, the name was taken - has never owned the name, so it removes
  # nothing. That is the one mistake a cleanup path can make that cannot be undone, and the
  # cheapest way not to make it is not to clean up what you do not own.
  if [ "$IT_OWNERSHIP_CONFIRMED" != 1 ]; then
    it_warn "the project name was never confirmed as this run's; nothing of $IT_PROJECT is removed"
    IT_STAGE_CLEANUP=skipped
    return 0
  fi

  # The containers of this project are removed by their project label, not by name. The label
  # belongs to this run alone, so this cannot touch another project - and it also removes the
  # application, which `compose down` leaves behind when its service sits in a profile that
  # was not enabled on the way down.
  it_record_run_volumes
  local ids
  ids=$(docker ps -aq --filter "label=com.docker.compose.project=$IT_PROJECT" 2>/dev/null || true)
  if [ -n "$ids" ]; then
    # shellcheck disable=SC2086
    if docker rm -f $ids >/dev/null 2>&1; then
      it_ok "removed the containers of project $IT_PROJECT"
    else
      it_warn "could not remove every container of project $IT_PROJECT"
      it_fail cleanup "could not remove every container of project $IT_PROJECT"
      IT_CLEANUP_ERRORS=$((IT_CLEANUP_ERRORS + 1))
    fi
  fi
  if it_compose --profile app down --remove-orphans >/dev/null 2>&1; then
    :
  else
    it_warn "the compose stack of project $IT_PROJECT did not come down cleanly"
    it_fail cleanup "the compose stack of project $IT_PROJECT did not come down cleanly"
    IT_CLEANUP_ERRORS=$((IT_CLEANUP_ERRORS + 1))
  fi
  it_remove_run_volumes
  if [ "$IT_CLEANUP_ERRORS" -gt 0 ]; then
    IT_STAGE_CLEANUP=failed
  else
    IT_STAGE_CLEANUP=ok
  fi
  if [ "$IT_KEPT_VOLUMES" -gt 0 ]; then
    it_warn "$IT_KEPT_VOLUMES object(s) were left in place; they are named above"
  fi
  return 0
}

# ---------------------------------------------------------------------------------------------
# the isolated stack
# ---------------------------------------------------------------------------------------------
it_start_isolated() {
  it_log "starting the isolated stack (project $IT_PROJECT)"
  # --pull never: this host does not add egress, and an image that is not here yet is a
  # blocker rather than a download.
  it_compose up -d --wait --pull never "$@" || it_die "the isolated stack did not become healthy"
  it_ok "isolated stack is healthy"
}

it_psql() {
  # Run a statement against the isolated postgres. The password goes in through the
  # environment, not on the command line.
  local db=$1 sql=$2
  docker exec -e PGPASSWORD="$IT_PG_PASSWORD" "${IT_PROJECT}-postgres-1" \
    psql -U "$IT_PG_USER" -d "$db" -v ON_ERROR_STOP=1 -tAc "$sql"
}

it_create_test_db() {
  local db=$1
  it_psql postgres "create database $db" >/dev/null || it_die "could not create the test database $db"
  it_ok "created an empty test database $db"
}

# The build runs in a copy of the tree, offline, and it must finish before the application is
# started: the jar the application runs is the jar this build produced, not one that happened
# to be in target/ already.
it_prepare_build_workspace() {
  rm -rf "$IT_BUILD_SRC"
  mkdir -p "$IT_BUILD_SRC" || it_die "could not create the build workspace $IT_BUILD_SRC"
  tar -C "$IT_ROOT" --exclude=./target --exclude=./.git --exclude=./node_modules -cf - . \
    | tar -C "$IT_BUILD_SRC" -xf - \
    || it_die "could not copy the source tree into $IT_BUILD_SRC"
  it_ok "build workspace: $IT_BUILD_SRC (the resident target/ is not touched)"
}

it_run_verify() {
  local db=$1
  docker run --rm --pull never \
    --network "${IT_PROJECT}_default" \
    --memory "$IT_BUILD_MEMORY" --memory-swap "$IT_BUILD_MEMORY" \
    -v "$IT_BUILD_SRC":/src \
    -v "$IT_M2_CACHE":/root/.m2 \
    -w /src \
    -e MAVEN_OPTS="-Xmx640m" \
    -e EVENTFLOW_IT_PG_URL="jdbc:postgresql://postgres:5432/$db" \
    -e EVENTFLOW_IT_PG_USER="$IT_PG_USER" \
    -e EVENTFLOW_IT_PG_PASSWORD="$IT_PG_PASSWORD" \
    -e EVENTFLOW_IT_KAFKA="kafka:9092" \
    "$IT_BUILD_IMAGE" mvn -o -B -ntp verify
}

# ---------------------------------------------------------------------------------------------
# the receiver: a container this run owns, on the isolated network, under an exact name
# ---------------------------------------------------------------------------------------------
it_receiver_start() {
  local name=${1:-it-receiver}
  IT_RECEIVER_NAME=$name
  docker rm -f "$name" >/dev/null 2>&1 || true
  docker run -d --name "$name" \
    --network "${IT_PROJECT}_default" --network-alias it-receiver \
    --memory 128m --memory-swap 128m \
    --pull never \
    --label "com.eventflow.receiver=$IT_PROJECT" \
    --log-driver json-file --log-opt max-size=5m --log-opt max-file=2 \
    "$IT_RECEIVER_IMAGE" node -e '
const http = require("http");
http.createServer((req, res) => {
  let body = "";
  req.on("data", (chunk) => { body += chunk; });
  req.on("end", () => {
    console.log(JSON.stringify({ id: req.headers["x-eventflow-delivery-id"] || null, bytes: body.length }));
    res.writeHead(200, { "content-type": "application/json" });
    res.end("{\"ok\":true}");
  });
}).listen(9000, "0.0.0.0");' >/dev/null || it_die "could not start the receiver"
  # The container exists from here on, whether or not it ever answers: the cleanup has to
  # take it away again.
  IT_RECEIVER_STARTED=1
  for _ in $(seq 1 40); do
    docker exec "$name" sh -c "wget -q -O /dev/null http://127.0.0.1:9000/hook" >/dev/null 2>&1 && break
    sleep 0.25
  done
  it_ok "receiver $name is listening on it-receiver:9000"
}

it_receiver_stop() {
  local name=${1:-${IT_RECEIVER_NAME:-}}
  [ "$IT_RECEIVER_STARTED" = 1 ] || return 0
  [ -n "$name" ] || return 0
  docker rm -f "$name" >/dev/null 2>&1 || true
  IT_RECEIVER_STARTED=0
}

it_wait_http() {
  # Wait for a URL to answer. $1 = url, $2 = seconds.
  local url=$1 seconds=$2 i
  for i in $(seq 1 $((seconds * 2))); do
    curl -fsS -o /dev/null "$url" >/dev/null 2>&1 && return 0
    sleep 0.5
  done
  return 1
}

# ---------------------------------------------------------------------------------------------
# evidence
# ---------------------------------------------------------------------------------------------
it_evidence_dir() {
  local root=${IT_EVIDENCE_ROOT:-}
  if [ -z "$root" ]; then
    if [ -d . ] && [ -w . ]; then
      root=./evidence
    else
      root=$IT_WORK
    fi
  fi
  if ! mkdir -p "$root/$IT_RUN_ID" 2>/dev/null; then
    root=$IT_WORK
    mkdir -p "$root/$IT_RUN_ID" || it_die "could not create an evidence directory"
  fi
  printf '%s' "$root/$IT_RUN_ID"
}
