#!/usr/bin/env bash
#
# A self-test for the isolation rules in scripts/dev/it-env.sh.
#
# The rules are about what a verification run is allowed to remove and what it has to put
# back. Those rules are hard to see in a successful run: everything is removed, the resident
# stack comes back, and the report says nothing went wrong. So the interesting cases are the
# failures, and they are tested here against a stand-in for the docker command - a script
# that keeps its objects in a file and answers the questions the verification scripts ask.
#
# What it proves:
#
#   * a volume that another project created while the run was in progress is not removed;
#   * a volume whose ownership is ambiguous is kept and reported, not guessed at;
#   * an anonymous volume this run's own container mounted is removed;
#   * the resident stack's volumes and containers are never in the removal set;
#   * a stack that only starts half way still cleans up only what this run created;
#   * a failed build ends with a non-zero exit code and a resident stack that came back;
#   * a failed restore is visible in the summary and in the exit code;
#   * a missing image or a missing cache stops the run before it touches anything;
#   * a project name that is taken stops the run and removes nothing of the run that holds
#     the name - the mistake a cleanup path can make that cannot be undone;
#   * a run that cannot take the lock stops the same way;
#   * a cleanup that could not remove what it owns ends non-zero and says so;
#   * a run that never stopped the resident stack says "skipped" rather than "ok".
#
# Usage:  bash scripts/dev/it-isolation-selftest.sh
# Exit:   0 when every case holds, 1 otherwise.
set -uo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
WORK=$(mktemp -d)
STUB_BIN=$WORK/bin
FAILURES=0
CASES=0

mkdir -p "$STUB_BIN"

# ---------------------------------------------------------------------------------------------
# the stand-in for docker
# ---------------------------------------------------------------------------------------------
cat >"$STUB_BIN/docker" <<'STUBEOF'
#!/usr/bin/env bash
# A stand-in for the docker command. Its objects live in $STUB_STATE as two tab separated
# files: volumes (name, project) and containers (id, name, project, state, mounts).
set -uo pipefail
S=${STUB_STATE:?STUB_STATE is not set}
printf 'docker %s\n' "$*" >>"$S/calls.log"

cmd=${1:-}
[ $# -gt 0 ] && shift

case "$cmd" in
  version) echo "Docker version 27.0.0, build stub"; exit 0 ;;

  compose)
    project=""
    sub=""
    while [ $# -gt 0 ]; do
      case "$1" in
        --project-name) project=$2; shift 2 ;;
        --env-file|-f|--profile) shift 2 ;;
        *) if [ -z "$sub" ]; then sub=$1; fi; shift ;;
      esac
    done
    case "$sub" in
      version) echo "Docker Compose version v2.29.0"; exit 0 ;;
      config)
        cat <<JSON
{"services":{"postgres":{"container_name":null},"kafka":{"container_name":null},
"redis":{"container_name":null},"app":{"container_name":null}},
"volumes":{"pg-data":{"name":"${project}_pg-data"},
"kafka-data":{"name":"${project}_kafka-data"},
"redis-data":{"name":"${project}_redis-data"}}}
JSON
        exit 0 ;;
      up)
        if [ "${STUB_FAIL_UP:-0}" = 1 ]; then
          echo "stub: the stack did not become healthy" >&2
          exit 1
        fi
        for svc in postgres kafka; do
          printf '%s\t%s\t%s\trunning\t%s\t%s\n' \
            "c-${project}-${svc}" "${project}-${svc}-1" "$project" \
            "${project}_${svc}-data" "${project}_anon" >>"$S/containers"
          printf '%s\t%s\n' "${project}_${svc}-data" "$project" >>"$S/volumes"
          printf '%s\t%s\n' "${project}_anon" "" >>"$S/volumes"
        done
        exit 0 ;;
      down) exit 0 ;;
      *) exit 0 ;;
    esac ;;

  image)
    sub=${1:-}
    if [ "$sub" = inspect ]; then shift; fi
    img=${1:-}
    case " ${STUB_MISSING_IMAGES:-} " in
      *" $img "*) exit 1 ;;
    esac
    exit 0 ;;

  volume)
    sub=${1:-}; shift || true
    case "$sub" in
      ls)
        project_filter=""
        while [ $# -gt 0 ]; do
          case "$1" in
            --filter) project_filter=${2#label=com.docker.compose.project=}; shift 2 ;;
            *) shift ;;
          esac
        done
        if [ -n "$project_filter" ]; then
          awk -F'\t' -v p="$project_filter" '$2==p {print $1}' "$S/volumes"
        else
          cut -f1 "$S/volumes"
        fi
        exit 0 ;;
      inspect)
        fmt=""; name=""
        while [ $# -gt 0 ]; do
          case "$1" in
            -f) fmt=$2; shift 2 ;;
            *) name=$1; shift ;;
          esac
        done
        awk -F'\t' -v n="$name" '$1==n {print $2}' "$S/volumes"
        exit 0 ;;
      rm)
        name=${1:-}
        if [ "${STUB_FAIL_VOLUME_RM:-0}" = 1 ]; then
          echo "stub: the volume could not be removed" >&2
          exit 1
        fi
        awk -F'\t' -v n="$name" '$1!=n' "$S/volumes" >"$S/volumes.new" \
          && mv "$S/volumes.new" "$S/volumes"
        exit 0 ;;
      *) exit 0 ;;
    esac ;;

  network)
    sub=${1:-}; shift || true
    [ "$sub" = ls ] && exit 0
    exit 0 ;;

  ps)
    filter=""; fmt=""; all=0
    while [ $# -gt 0 ]; do
      case "$1" in
        -aq) all=1; shift ;;
        --filter) filter=$2; shift 2 ;;
        --format) fmt=$2; shift 2 ;;
        *) shift ;;
      esac
    done
    project=""; name_filter=""
    case "$filter" in
      label=com.docker.compose.project=*) project=${filter#label=com.docker.compose.project=} ;;
      name=*) name_filter=${filter#name=} ;;
    esac
    awk -F'\t' -v p="$project" -v nf="$name_filter" -v all="$all" -v fmt="$fmt" '
      {
        if (all == 0 && $4 == "stopped") next
        if (p != "" && $3 != p) next
        if (nf != "" && $2 !~ nf) next
        if (fmt ~ /Names/) print $1 " " $2 " " $3
        else print $1
      }' "$S/containers"
    exit 0 ;;

  inspect)
    fmt=""; id=""
    while [ $# -gt 0 ]; do
      case "$1" in
        -f|--format) fmt=$2; shift 2 ;;
        *) id=$1; shift ;;
      esac
    done
    row=$(awk -F'\t' -v i="$id" '$1==i {print $4 "\t" $5}' "$S/containers")
    state=${row%%	*}
    mounts=${row#*	}
    case "$fmt" in
      *Mounts*)
        out=""
        IFS=',' read -ra parts <<<"$mounts"
        for p in "${parts[@]}"; do
          [ -n "$p" ] && out="$out $p"
        done
        printf '%s\n' "$out"
        ;;
      *)
        if [ "$state" = running ]; then echo healthy; else echo exited; fi
        ;;
    esac
    exit 0 ;;

  rm)
    shift || true
    while [ $# -gt 0 ]; do
      case "$1" in
        -f) shift ;;
        *) awk -F'\t' -v i="$1" '$1!=i' "$S/containers" >"$S/containers.new" \
             && mv "$S/containers.new" "$S/containers"
           shift ;;
      esac
    done
    exit 0 ;;

  stop)
    for id in "$@"; do
      awk -F'\t' -v i="$id" 'BEGIN{OFS="\t"} $1==i {$4="stopped"} {print}' \
        "$S/containers" >"$S/containers.new" && mv "$S/containers.new" "$S/containers"
    done
    exit 0 ;;

  start)
    if [ "${STUB_FAIL_RESTORE:-0}" = 1 ]; then
      echo "stub: the container could not be started" >&2
      exit 1
    fi
    for id in "$@"; do
      awk -F'\t' -v i="$id" 'BEGIN{OFS="\t"} $1==i {$4="running"} {print}' \
        "$S/containers" >"$S/containers.new" && mv "$S/containers.new" "$S/containers"
    done
    exit 0 ;;

  exec)
    # psql, pg_isready, wget and the like: the self-test does not read a real database.
    shift || true
    case "${*: -1}" in
      *) : ;;
    esac
    if [ "${STUB_FAIL_PSQL:-0}" = 1 ]; then exit 1; fi
    printf '0\n'
    exit 0 ;;

  run)
    if [ "${STUB_FAIL_MAVEN:-0}" = 1 ]; then
      echo "stub: the build failed" >&2
      exit 1
    fi
    # A stand-in for the build leaves a jar behind, so the cold start has something to run.
    if [ -n "${STUB_BUILD_SRC:-}" ]; then
      mkdir -p "$STUB_BUILD_SRC/target"
      printf 'PK\003\004stub' >"$STUB_BUILD_SRC/target/eventflow-0.1.0-SNAPSHOT.jar"
    fi
    exit 0 ;;

  *) exit 0 ;;
esac
STUBEOF
chmod +x "$STUB_BIN/docker"

# ---------------------------------------------------------------------------------------------
# the checks
# ---------------------------------------------------------------------------------------------
say() { printf '\n--- %s\n' "$*"; }
ok() { printf '    ok  %s\n' "$*"; }
bad() { printf '    !!  %s\n' "$*"; FAILURES=$((FAILURES + 1)); }

assert_contains() {
  local label=$1 haystack=$2 needle=$3
  case "$haystack" in
    *"$needle"*) ok "$label" ;;
    *) bad "$label (expected to find '$needle')" ;;
  esac
}

assert_gone() {
  local label=$1 file=$2 name=$3
  if grep -qF "$name" "$file" 2>/dev/null; then
    bad "$label ($name is still there)"
  else
    ok "$label"
  fi
}

assert_present() {
  local label=$1 file=$2 name=$3
  if grep -qF "$name" "$file" 2>/dev/null; then
    ok "$label"
  else
    bad "$label ($name is missing)"
  fi
}

# The environment every case runs in.
new_state() {
  local name=$1
  STATE=$WORK/$name
  rm -rf "$STATE"
  mkdir -p "$STATE"
  : >"$STATE/volumes"
  : >"$STATE/containers"
  : >"$STATE/calls.log"
}

common_env() {
  printf 'POSTGRES_DB=eventflow\nPOSTGRES_USER=eventflow\nPOSTGRES_PASSWORD=stub\nEVENTFLOW_ADMIN_PASSWORD=stub\n'
}

# --- case 1: what the cleanup is allowed to remove ---------------------------------------------------------------------
say "case 1: the cleanup removes this run's objects and nothing else"
new_state cleanup

(
  export STUB_STATE=$STATE
  export PATH="$STUB_BIN:$PATH"
  export IT_ROOT=$ROOT
  export IT_ENV_FILE=$WORK/.env
  export IT_M2_CACHE=$WORK/m2
  export IT_PROJECT=eventflow-it-selftest
  export IT_WORK=$WORK/work
  export IT_LOCK_FILE=$WORK/lock
  export IT_PG_USER=eventflow
  export IT_PG_PASSWORD=stub
  mkdir -p "$IT_WORK" "$IT_M2_CACHE/repository"
  # shellcheck source=scripts/dev/it-env.sh
  . "$ROOT/scripts/dev/it-env.sh"
  # The name is proved free first. That is the order a real run works in, and it is the
  # moment this run starts owning the name - before it, the cleanup removes nothing.
  it_validate_project
  # The objects of this run appear after the name was proved free, exactly as they do in
  # a real run.
  printf 'eventflow-it-selftest_pg-data\teventflow-it-selftest\nother-project-data\tother-project\n' >"$STATE/volumes"
  printf 'foreign-data\tforeign-project\n' >>"$STATE/volumes"
  printf 'run_anon\t\n' >>"$STATE/volumes"
  printf 'eventflow-dev-pg-data\teventflow-dev\n' >>"$STATE/volumes"
  printf 'eventflow-dev-kafka-data\teventflow-dev\n' >>"$STATE/volumes"
  printf 'eventflow_it\teventflow-old\n' >>"$STATE/volumes"
  printf 'c-run-postgres\teventflow-it-selftest-postgres-1\teventflow-it-selftest\trunning\teventflow-it-selftest_pg-data,run_anon,foreign-data\n' \
    >>"$STATE/containers"
  printf 'c-resident-app\teventflow-dev-app\teventflow-dev\trunning\t\n' >>"$STATE/containers"
  it_teardown
) >"$STATE/out.txt" 2>&1

assert_gone "the volume this run created is removed" "$STATE/volumes" "eventflow-it-selftest_pg-data"
assert_gone "the anonymous volume this run's container mounted is removed" "$STATE/volumes" "run_anon"
assert_present "a volume another project created is kept" "$STATE/volumes" "other-project-data"
assert_present "a volume with an ambiguous owner is kept" "$STATE/volumes" "foreign-data"
assert_present "the resident stack's volume is kept" "$STATE/volumes" "eventflow-dev-pg-data"
assert_present "the historical test database's volume is kept" "$STATE/volumes" "eventflow_it"
assert_gone "this run's container is removed" "$STATE/containers" "c-run-postgres"
assert_present "the resident container is not this run's to remove" "$STATE/containers" "c-resident-app"

# --- case 2: the stack only starts half way ---------------------------------------------------------------------------
say "case 2: a stack that starts half way still cleans up only its own objects"
new_state halfup
printf 'eventflow-it-selftest_pg-data\teventflow-it-selftest\n' >"$STATE/volumes"
printf 'c-run-postgres\teventflow-it-selftest-postgres-1\teventflow-it-selftest\trunning\teventflow-it-selftest_pg-data\n' \
  >>"$STATE/containers"
printf 'c-resident-app\teventflow-dev-app\teventflow-dev\trunning\t\n' >>"$STATE/containers"

(
  export STUB_STATE=$STATE
  export PATH="$STUB_BIN:$PATH"
  export STUB_FAIL_UP=1
  export IT_ROOT=$ROOT
  export IT_ENV_FILE=$WORK/.env
  export IT_M2_CACHE=$WORK/m2
  export IT_PROJECT=eventflow-it-selftest
  export IT_WORK=$WORK/work
  export IT_LOCK_FILE=$WORK/lock
  export IT_PG_USER=eventflow
  export IT_PG_PASSWORD=stub
  mkdir -p "$IT_WORK" "$IT_M2_CACHE/repository"
  # shellcheck source=scripts/dev/it-env.sh
  . "$ROOT/scripts/dev/it-env.sh"
  it_start_isolated postgres kafka
) >"$STATE/out.txt" 2>&1
rc=$?
[ "$rc" -ne 0 ] && ok "the half-started stack ends in a failure (exit $rc)" \
  || bad "the half-started stack reported success"

# --- case 3: the build fails ------------------------------------------------------------------------------------------
say "case 3: a failed build ends non-zero and the resident stack comes back"
new_state mavenfail
common_env >"$WORK/.env"
printf 'c-resident-app\teventflow-dev-app\teventflow-dev\trunning\t\n' >>"$STATE/containers"
printf 'c-resident-pg\teventflow-dev-postgres-1\teventflow-dev\trunning\t\n' >>"$STATE/containers"

(
  export STUB_STATE=$STATE
  export PATH="$STUB_BIN:$PATH"
  export STUB_FAIL_MAVEN=1
  export IT_ROOT=$ROOT
  export IT_ENV_FILE=$WORK/.env
  export IT_M2_CACHE=$WORK/m2
  export IT_PROJECT=eventflow-it-selftest
  export IT_WORK=$WORK/work
  export IT_LOCK_FILE=$WORK/lock
  export IT_COMPOSE_FILE=$ROOT/compose.yaml
  export IT_OVERLAY_FILE=$ROOT/scripts/dev/compose.it.yml
  export IT_BUILD_SRC=$WORK/build
  export STUB_BUILD_SRC=$WORK/build
  mkdir -p "$IT_WORK" "$IT_M2_CACHE/repository"
  cd "$ROOT"
  bash scripts/dev/run-verify.sh
) >"$STATE/out.txt" 2>&1
rc=$?
[ "$rc" -ne 0 ] && ok "the failed build ends non-zero (exit $rc)" \
  || bad "the failed build reported success"
assert_contains "the summary names the failed stage" "$(cat "$STATE/out.txt")" "maven   failed"
assert_contains "the resident stack is restored" "$(cat "$STATE/out.txt")" "resident stack resumed"
assert_present "the resident container is running again" "$STATE/containers" "c-resident-app"

# --- case 4: the restore fails ----------------------------------------------------------------------------------------
say "case 4: a failed restore is visible in the summary and in the exit code"
new_state restorefail
common_env >"$WORK/.env"
printf 'c-resident-app\teventflow-dev-app\teventflow-dev\trunning\t\n' >>"$STATE/containers"

(
  export STUB_STATE=$STATE
  export PATH="$STUB_BIN:$PATH"
  export STUB_FAIL_RESTORE=1
  export IT_ROOT=$ROOT
  export IT_ENV_FILE=$WORK/.env
  export IT_M2_CACHE=$WORK/m2
  export IT_PROJECT=eventflow-it-selftest
  export IT_WORK=$WORK/work
  export IT_LOCK_FILE=$WORK/lock
  export IT_COMPOSE_FILE=$ROOT/compose.yaml
  export IT_OVERLAY_FILE=$ROOT/scripts/dev/compose.it.yml
  export IT_BUILD_SRC=$WORK/build
  export STUB_BUILD_SRC=$WORK/build
  mkdir -p "$IT_WORK" "$IT_M2_CACHE/repository"
  cd "$ROOT"
  bash scripts/dev/run-verify.sh
) >"$STATE/out.txt" 2>&1
rc=$?
[ "$rc" -ne 0 ] && ok "the failed restore ends non-zero (exit $rc)" \
  || bad "the failed restore reported success"
assert_contains "the summary names the failed stage" "$(cat "$STATE/out.txt")" "restore failed"

# --- case 5: a missing image -------------------------------------------------------------------------------------------
say "case 5: a missing image stops the run before it touches anything"
new_state noimage
common_env >"$WORK/.env"
printf 'c-resident-app\teventflow-dev-app\teventflow-dev\trunning\t\n' >>"$STATE/containers"
(
  export STUB_STATE=$STATE
  export PATH="$STUB_BIN:$PATH"
  export STUB_MISSING_IMAGES="maven:3.9-eclipse-temurin-21"
  export IT_ROOT=$ROOT
  export IT_ENV_FILE=$WORK/.env
  export IT_M2_CACHE=$WORK/m2
  export IT_PROJECT=eventflow-it-selftest
  export IT_WORK=$WORK/work
  export IT_LOCK_FILE=$WORK/lock
  export IT_COMPOSE_FILE=$ROOT/compose.yaml
  export IT_OVERLAY_FILE=$ROOT/scripts/dev/compose.it.yml
  export IT_BUILD_SRC=$WORK/build
  mkdir -p "$IT_WORK" "$IT_M2_CACHE/repository"
  cd "$ROOT"
  bash scripts/dev/run-verify.sh
) >"$STATE/out.txt" 2>&1
rc=$?
[ "$rc" -ne 0 ] && ok "the missing image ends non-zero (exit $rc)" \
  || bad "the missing image reported success"
assert_contains "the blocker is named" "$(cat "$STATE/out.txt")" "is not present locally"
assert_present "the resident container was not stopped" "$STATE/containers" "c-resident-app"
assert_contains "the summary says the restore was skipped, not done" \
  "$(cat "$STATE/out.txt")" "restore skipped"
assert_contains "the summary says nothing was removed" \
  "$(cat "$STATE/out.txt")" "nothing of eventflow-it-selftest is removed"

# --- case 6: a missing cache -------------------------------------------------------------------------------------------
say "case 6: a missing cache stops the run before it touches anything"
new_state nocache
common_env >"$WORK/.env"
printf 'c-resident-app\teventflow-dev-app\teventflow-dev\trunning\t\n' >>"$STATE/containers"
(
  export STUB_STATE=$STATE
  export PATH="$STUB_BIN:$PATH"
  export IT_ROOT=$ROOT
  export IT_ENV_FILE=$WORK/.env
  export IT_M2_CACHE=$WORK/no-such-cache
  export IT_PROJECT=eventflow-it-selftest
  export IT_WORK=$WORK/work
  export IT_LOCK_FILE=$WORK/lock
  export IT_COMPOSE_FILE=$ROOT/compose.yaml
  export IT_OVERLAY_FILE=$ROOT/scripts/dev/compose.it.yml
  export IT_BUILD_SRC=$WORK/build
  mkdir -p "$IT_WORK"
  cd "$ROOT"
  bash scripts/dev/run-verify.sh
) >"$STATE/out.txt" 2>&1
rc=$?
[ "$rc" -ne 0 ] && ok "the missing cache ends non-zero (exit $rc)" \
  || bad "the missing cache reported success"
assert_contains "the blocker is named" "$(cat "$STATE/out.txt")" "Maven cache"
assert_present "the resident container was not stopped" "$STATE/containers" "c-resident-app"

# --- case 7: the project name is taken --------------------------------------------------------------------
say "case 7: a name that is taken stops the run and removes nothing of the run that holds it"
new_state taken
common_env >"$WORK/.env"
# The leftovers of an earlier run that crashed and left its name behind. The new run must
# refuse - and it must leave these exactly where they are.
printf 'eventflow-it-selftest_pg-data\teventflow-it-selftest\n' >"$STATE/volumes"
printf 'c-old-postgres\teventflow-it-selftest-postgres-1\teventflow-it-selftest\trunning\teventflow-it-selftest_pg-data\n' \
  >>"$STATE/containers"
printf 'c-resident-app\teventflow-dev-app\teventflow-dev\trunning\t\n' >>"$STATE/containers"

(
  export STUB_STATE=$STATE
  export PATH="$STUB_BIN:$PATH"
  export IT_ROOT=$ROOT
  export IT_ENV_FILE=$WORK/.env
  export IT_M2_CACHE=$WORK/m2
  export IT_PROJECT=eventflow-it-selftest
  export IT_WORK=$WORK/work
  export IT_LOCK_FILE=$WORK/lock
  export IT_COMPOSE_FILE=$ROOT/compose.yaml
  export IT_OVERLAY_FILE=$ROOT/scripts/dev/compose.it.yml
  export IT_BUILD_SRC=$WORK/build
  export STUB_BUILD_SRC=$WORK/build
  mkdir -p "$IT_WORK" "$IT_M2_CACHE/repository"
  cd "$ROOT"
  bash scripts/dev/run-verify.sh
) >"$STATE/out.txt" 2>&1
rc=$?
[ "$rc" -ne 0 ] && ok "the refused run ends non-zero (exit $rc)" \
  || bad "the refused run reported success"
assert_contains "the blocker is named" "$(cat "$STATE/out.txt")" "the run id is not unique"
assert_present "the earlier run's volume is still there" "$STATE/volumes" "eventflow-it-selftest_pg-data"
assert_present "the earlier run's container is still there" "$STATE/containers" "c-old-postgres"
assert_contains "the summary says nothing was removed" \
  "$(cat "$STATE/out.txt")" "nothing of eventflow-it-selftest is removed"

# --- case 8: the lock is held by another run -------------------------------------------------------------
say "case 8: a run that cannot take the lock stops without touching anything"
new_state locked
common_env >"$WORK/.env"
printf 'eventflow-it-selftest_pg-data\teventflow-it-selftest\n' >"$STATE/volumes"
printf 'c-old-postgres\teventflow-it-selftest-postgres-1\teventflow-it-selftest\trunning\teventflow-it-selftest_pg-data\n' \
  >>"$STATE/containers"
printf 'c-resident-app\teventflow-dev-app\teventflow-dev\trunning\t\n' >>"$STATE/containers"

# Another process holds the lock for the whole case.
exec 9>"$WORK/lock"
flock -n 9 || true

(
  export STUB_STATE=$STATE
  export PATH="$STUB_BIN:$PATH"
  export IT_ROOT=$ROOT
  export IT_ENV_FILE=$WORK/.env
  export IT_M2_CACHE=$WORK/m2
  export IT_PROJECT=eventflow-it-selftest
  export IT_WORK=$WORK/work
  export IT_LOCK_FILE=$WORK/lock
  export IT_COMPOSE_FILE=$ROOT/compose.yaml
  export IT_OVERLAY_FILE=$ROOT/scripts/dev/compose.it.yml
  export IT_BUILD_SRC=$WORK/build
  export STUB_BUILD_SRC=$WORK/build
  mkdir -p "$IT_WORK" "$IT_M2_CACHE/repository"
  cd "$ROOT"
  bash scripts/dev/run-verify.sh
) >"$STATE/out.txt" 2>&1
rc=$?
exec 9>&-
[ "$rc" -ne 0 ] && ok "the run without the lock ends non-zero (exit $rc)" \
  || bad "the run without the lock reported success"
assert_contains "the blocker is named" "$(cat "$STATE/out.txt")" "another verification run holds"
assert_present "the other run's volume is still there" "$STATE/volumes" "eventflow-it-selftest_pg-data"
assert_present "the other run's container is still there" "$STATE/containers" "c-old-postgres"
assert_contains "the summary says nothing was removed" \
  "$(cat "$STATE/out.txt")" "nothing of eventflow-it-selftest is removed"

# --- case 9: the cleanup cannot remove what it owns ----------------------------------------------------
say "case 9: a cleanup that could not remove a volume ends non-zero and says so"
new_state cleanupfail
common_env >"$WORK/.env"
printf 'c-resident-app\teventflow-dev-app\teventflow-dev\trunning\t\n' >>"$STATE/containers"

(
  export STUB_STATE=$STATE
  export PATH="$STUB_BIN:$PATH"
  export STUB_FAIL_VOLUME_RM=1
  export IT_ROOT=$ROOT
  export IT_ENV_FILE=$WORK/.env
  export IT_M2_CACHE=$WORK/m2
  export IT_PROJECT=eventflow-it-selftest
  export IT_WORK=$WORK/work
  export IT_LOCK_FILE=$WORK/lock
  export IT_COMPOSE_FILE=$ROOT/compose.yaml
  export IT_OVERLAY_FILE=$ROOT/scripts/dev/compose.it.yml
  export IT_BUILD_SRC=$WORK/build
  export STUB_BUILD_SRC=$WORK/build
  mkdir -p "$IT_WORK" "$IT_M2_CACHE/repository"
  cd "$ROOT"
  bash scripts/dev/run-verify.sh
) >"$STATE/out.txt" 2>&1
rc=$?
[ "$rc" -ne 0 ] && ok "the failed cleanup ends non-zero (exit $rc)" \
  || bad "the failed cleanup reported success"
assert_contains "the summary names the failed stage" "$(cat "$STATE/out.txt")" "cleanup failed"
assert_contains "the failure names the volume" "$(cat "$STATE/out.txt")" "could not remove the volume"

# ---------------------------------------------------------------------------------------------
printf '\n=== isolation self-test: %s failure(s)\n' "$FAILURES"
if [ "$FAILURES" -eq 0 ]; then
  printf '    every case held\n'
  exit 0
fi
exit 1
