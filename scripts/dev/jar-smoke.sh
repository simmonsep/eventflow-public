#!/usr/bin/env bash
#
# A smoke test for one jar: does it start, and does it answer.
#
# The build produces a jar and the deployment pins an immutable, SHA-named copy of one.
# When the pinned copy is replaced, the question is not "does the build still pass" - that
# is what the verification scripts answer. The question here is narrower and different:
# does this artifact still boot, on this host, against a stack of its own?
#
# What it proves:
#
#   1. the jar is the one it claims to be - its sha256 and its size are in the evidence;
#   2. the stack comes up healthy around it, and the application answers on its health
#      endpoint and serves the workbench page;
#   3. everything this run created is removed again, and the report says so.
#
# The resident instance is not touched: the stack runs in its own project, on its own
# port, with its own volumes and its own network, and the cleanup removes objects by the
# project label - the label this run proved it owns.
#
# Usage:  bash scripts/dev/jar-smoke.sh <jar> [port]
# Env:    IT_ENV_FILE, IT_PROJECT, IT_IT_PORT (default 3191)
set -uo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=scripts/dev/it-env.sh
. "$ROOT/scripts/dev/it-env.sh"

JAR=${1:-}
PORT=${2:-${IT_IT_PORT:-3191}}
[ -n "$JAR" ] || { printf 'usage: bash scripts/dev/jar-smoke.sh <jar> [port]\n' >&2; exit 2; }
[ -f "$JAR" ] || it_die "there is no jar at $JAR"
JAR=$(cd "$(dirname "$JAR")" && pwd)/$(basename "$JAR")

EXIT_CODE=1

cleanup() {
  local rc=$?
  trap - EXIT INT TERM
  it_log "cleaning up"
  # The cleanup hands its own verdict: it knows what it removed and what it could not.
  it_teardown
  if [ "$IT_STAGE_RESTORE" != ok ]; then
    it_resume_resident || IT_STAGE_RESTORE=failed
  fi
  it_stage_summary
  if [ "$rc" -eq 0 ] && [ "$EXIT_CODE" -ne 0 ]; then rc=$EXIT_CODE; fi
  if [ "$rc" -eq 0 ] && [ "$IT_STAGE_CLEANUP" = failed ]; then rc=1; fi
  printf '\n=== jar smoke exit code: %s\n' "$rc"
  exit "$rc"
}
trap cleanup EXIT INT TERM

# The pre-flight of a jar smoke is smaller than the one of a verification run: there is no
# build here, so the Maven cache and the build image are not needed. The images the stack
# is made of are.
jar_preflight() {
  command -v docker >/dev/null || it_die "docker is not on PATH"
  docker compose version >/dev/null 2>&1 || it_die "the docker compose plugin is not available"
  command -v python3 >/dev/null || it_die "python3 is not on PATH (the scripts read JSON with it)"
  command -v flock >/dev/null || it_die "flock is not on PATH (the verification lock needs it)"
  [ -f "$IT_COMPOSE_FILE" ] || it_die "missing $IT_COMPOSE_FILE"
  [ -f "$IT_OVERLAY_FILE" ] || it_die "missing $IT_OVERLAY_FILE"
  [ -f "$IT_ENV_FILE" ] || it_die "missing $IT_ENV_FILE (set IT_ENV_FILE)"
  for img in postgres:16-alpine redis:8.10.2-alpine apache/kafka:4.0.0 eclipse-temurin:21-jre-alpine; do
    docker image inspect "$img" >/dev/null 2>&1 || it_die "image $img is not present locally"
  done
  it_ok "pre-flight passed (images present, no network needed)"
}

it_log "pre-flight"
it_lock_acquire
jar_preflight
it_validate_project
it_validate_rendered_names

it_log "starting the isolated stack around $JAR"
# The shell environment wins over the env file, so the jar under test is the jar the
# container gets - not the one the deployment pinned.
export EVENTFLOW_JAR="$JAR"
export EVENTFLOW_IT_PORT="$PORT"
it_compose --profile app up -d --wait --pull never postgres kafka redis app \
  || it_die "the stack around $JAR did not become healthy"
it_ok "the stack is healthy"

it_log "the health endpoint"
HEALTH=$(curl -fsS "http://127.0.0.1:$PORT/actuator/health") \
  || it_die "the health endpoint did not answer"
printf '%s\n' "$HEALTH"
case "$HEALTH" in
  *'"status":"UP"'*) it_ok "the health endpoint reports UP" ;;
  *) it_die "the health endpoint does not report UP: $HEALTH" ;;
esac

it_log "the workbench page"
PAGE=$(curl -fsS "http://127.0.0.1:$PORT/" | head -c 400 || true)
case "$PAGE" in
  *"<html"*|*"<!DOCTYPE"*|*"<!doctype"*) it_ok "the workbench page is served" ;;
  *) it_die "the root path did not return HTML: ${PAGE:0:120}" ;;
esac
IT_STAGE_SMOKE=ok

it_log "evidence"
EVIDENCE=$(it_evidence_dir)
{
  echo "# jar smoke — $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo
  echo "## the jar"
  echo "path: $JAR"
  echo "sha256: $(sha256sum "$JAR" | cut -d' ' -f1)"
  echo "bytes: $(wc -c <"$JAR")"
  echo
  echo "## the stack"
  echo "project: $IT_PROJECT"
  echo "port: $PORT"
  docker ps --filter "label=com.docker.compose.project=$IT_PROJECT" \
    --format '  {{.Names}}  {{.Image}}  {{.Status}}'
  echo
  echo "## health"
  echo "$HEALTH"
  echo
  echo "## the workbench page"
  echo "${PAGE:0:200}"
} >"$EVIDENCE/jar-smoke.txt" 2>&1
it_ok "wrote $EVIDENCE/jar-smoke.txt"

EXIT_CODE=0
it_ok "the jar starts and answers"
exit 0
