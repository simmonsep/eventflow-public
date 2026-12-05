#!/usr/bin/env bash
# Start (or recreate) the application container from the repository's compose file.
#
# This script exists to make the common operation one command, not to own a second definition
# of the service. Ports, limits, environment and the jar mount all come from compose.yaml -
# if a value needs to differ, it belongs there or in .env, not as another docker run flag.
#
#   scripts/dev/run-app.sh              start if stopped, leave a running container alone
#   scripts/dev/run-app.sh --recreate   replace the container (after building a new jar)
#
# Env: PROJECT    (default eventflow-dev)          ENV_FILE (default <repo>/.env)
#      EVENTFLOW_JAR                              the jar to run
#      EVENTFLOW_JAR_SHA                          expected sha256; the run fails on a mismatch
#      REQUIRE_ADMIN                              1 = refuse to start without an admin credential
#
# EVENTFLOW_JAR, EVENTFLOW_JAR_SHA and REQUIRE_ADMIN are read from the environment file when
# they are not set in the shell. A deployment therefore pins its artifact in one place - the
# environment file - and the shell still wins over it, which is what lets the demonstration
# switch the outbound boundary on and off again for the length of a run.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
PROJECT=${PROJECT:-eventflow-dev}
ENV_FILE=${ENV_FILE:-$ROOT/.env}
# The dev host keeps its environment file outside the repository, next to the stack it
# describes. Falling back to it keeps the one-line invocation working there.
if [ ! -f "$ENV_FILE" ] && [ -f ./.env ]; then
  ENV_FILE=./.env
fi
RECREATE=0

for arg in "$@"; do
  case "$arg" in
    --recreate) RECREATE=1 ;;
    -h|--help) sed -n '2,/^set -euo/p' "$0" | sed 's/^# \{0,1\}//;$d'; exit 0 ;;
    *) echo "unknown argument: $arg" >&2; exit 2 ;;
  esac
done

die() { printf '%s\n' "$*" >&2; exit 1; }

[ -f "$ENV_FILE" ] || die "missing $ENV_FILE - copy .env.example and fill it in"
[ -f "$ROOT/compose.yaml" ] || die "missing $ROOT/compose.yaml"

# A value from the environment file, without the quotes some editors leave behind.
env_value() {
  local key="$1" line
  [ -f "$ENV_FILE" ] || return 0
  line=$(grep -E "^${key}=" "$ENV_FILE" 2>/dev/null | tail -1 || true)
  [ -n "$line" ] || return 0
  line=${line#*=}
  line=${line%$'\r'}
  line=$(printf '%s' "$line" | sed -e 's/^"//' -e 's/"$//' -e "s/^'//" -e "s/'\$//")
  printf '%s' "$line"
}

# Whether the environment file carries a usable value for this key. The placeholders from
# .env.example count as unusable: a copied file that was never filled in is not a credential.
env_has_value() {
  local v
  v=$(env_value "$1")
  case "$v" in
    ""|change-me-postgres|change-me-redis|change-me-32-bytes-hex|change-me-admin) return 1 ;;
  esac
  return 0
}

JAR_SPEC=${EVENTFLOW_JAR:-$(env_value EVENTFLOW_JAR)}
JAR_SHA_SPEC=${EVENTFLOW_JAR_SHA:-$(env_value EVENTFLOW_JAR_SHA)}
REQUIRE_ADMIN=${REQUIRE_ADMIN:-$(env_value REQUIRE_ADMIN)}
case "$REQUIRE_ADMIN" in
  1|true|yes|YES|True) REQUIRE_ADMIN=1 ;;
  *) REQUIRE_ADMIN=0 ;;
esac

# A deployment pins EVENTFLOW_JAR so a rebuild cannot change what a restart starts; a local run
# uses the newest build output. Both are resolved here, once, and passed to compose.
JAR_SOURCE="build output under $ROOT/target"
if [ -n "$JAR_SPEC" ]; then
  JAR=$JAR_SPEC
  JAR_SOURCE="EVENTFLOW_JAR"
else
  JAR=$(ls -1t "$ROOT"/target/eventflow-*.jar 2>/dev/null | head -1 || true)
  [ -n "$JAR" ] || die "no jar under $ROOT/target - run ./mvnw -DskipTests package first"
fi

[ -f "$JAR" ] || die "jar not found: $JAR"
# Not `[ -d "$JAR" ] && die`: under set -e a false test in an && list is a failed command and
# ends the script - the one case where the check passes would be the one that stops it.
if [ -d "$JAR" ]; then die "jar path is a directory: $JAR"; fi
[ -s "$JAR" ] || die "jar is empty: $JAR"

# A jar is a zip; the first two bytes are PK. Catching this here turns "container exits with
# Unable to access jarfile" into a message that says which file is wrong.
[ "$(head -c 2 "$JAR")" = "PK" ] || die "not a jar (no PK header): $JAR"
size=$(wc -c < "$JAR")
[ "$size" -gt 1000000 ] || die "jar is suspiciously small (${size} bytes): $JAR"

# The jar is the thing that runs. Its digest is what a later check compares against, so that
# "the same application" is a statement about bytes and not about a file name.
sha=$(sha256sum "$JAR" | cut -d' ' -f1)
if [ -n "$JAR_SHA_SPEC" ] && [ "$sha" != "$JAR_SHA_SPEC" ]; then
  die "jar digest mismatch: expected $JAR_SHA_SPEC, this file is $sha"
fi

# Without one of these the app generates an admin password and prints it to the log. That is a
# deliberate last resort, not a normal way to run. On a shared host the last resort is the
# wrong default: REQUIRE_ADMIN turns it into a refusal, because a password that only exists
# in a log is a password that belongs to whoever reads the log first.
admin_credential=0
if [ -n "${EVENTFLOW_ADMIN_PASSWORD:-}" ] || [ -n "${EVENTFLOW_ADMIN_PASSWORD_HASH:-}" ]; then
  admin_credential=1
elif env_has_value EVENTFLOW_ADMIN_PASSWORD || env_has_value EVENTFLOW_ADMIN_PASSWORD_HASH; then
  admin_credential=1
fi
if [ "$admin_credential" = 0 ]; then
  if [ "$REQUIRE_ADMIN" = 1 ]; then
    die "REQUIRE_ADMIN is set but neither EVENTFLOW_ADMIN_PASSWORD nor EVENTFLOW_ADMIN_PASSWORD_HASH
  is set in $ENV_FILE
  set one of them there, or export it in the shell, before starting a shared instance"
  fi
  echo "warning: neither EVENTFLOW_ADMIN_PASSWORD nor EVENTFLOW_ADMIN_PASSWORD_HASH is set in $ENV_FILE" >&2
  echo "         the app will generate one and print it at WARN level" >&2
fi

COMPOSE=(docker compose
  --project-name "$PROJECT"
  --env-file "$ENV_FILE"
  -f "$ROOT/compose.yaml"
  --profile app)

echo "compose:   $ROOT/compose.yaml"
echo "project:   $PROJECT"
echo "env file:  $ENV_FILE"
echo "jar:       $JAR ($(numfmt --to=iec "$size" 2>/dev/null || echo "$size bytes"), from $JAR_SOURCE)"
echo "sha256:    $sha"
if [ -n "$JAR_SHA_SPEC" ]; then
  echo "pinned to: $JAR_SHA_SPEC (verified)"
else
  echo "pinned to: (nothing - set EVENTFLOW_JAR_SHA to pin this artifact)"
fi

# --no-deps: the data services are long-lived and must not be recreated by an app restart.
# Without it, `up app` would also reconcile postgres/kafka/redis, which is exactly the kind of
# incidental change this migration is trying to avoid.
# --pull never: this host does not add egress, and an image that is not here yet is a blocker
# rather than a download.
if [ "$RECREATE" = 1 ]; then
  EVENTFLOW_JAR=$JAR "${COMPOSE[@]}" up -d --no-deps --pull never --force-recreate app
else
  EVENTFLOW_JAR=$JAR "${COMPOSE[@]}" up -d --no-deps --pull never app
fi

container=eventflow-dev-app
health() {
  docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' \
    "$container" 2>/dev/null || echo missing
}

for i in $(seq 1 90); do
  case "$(health)" in
    healthy) echo "app healthy after ${i}s"; exit 0 ;;
    missing|exited|dead) break ;;
  esac
  sleep 1
done

echo "app did not become healthy (state: $(health)); last logs:" >&2
docker logs --tail 40 "$container" >&2 || true
exit 1
