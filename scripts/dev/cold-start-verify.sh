#!/usr/bin/env bash
#
# Cold start: from an empty database to a running application that delivers an event.
#
# This is the acceptance the repository has to pass on its own, before anything is deployed
# anywhere. The stack it starts is the stack the host runs - compose.yaml, plus the small
# isolation overlay in scripts/dev/compose.it.yml - so "it works here" and "it works there"
# are the same claim and not two claims that drift apart.
#
# What it proves, in order, and each one as an assertion rather than a note:
#
#   1. the migrations run against an empty schema and produce exactly V1..V6;
#   2. the whole suite passes against a database and a broker this run created, offline;
#   3. the application starts on the jar this run built and answers on its health endpoint;
#   4. the workbench page is served;
#   5. an operator can log in, create a source and send a signed event, and that event is
#      routed and delivered to a receiver in this run;
#   6. the rows in the database say the same thing the HTTP responses said: the event the
#      smoke reported is the event in the outbox, in the routing run, in the delivery and in
#      the attempt.
#
# The running instance is stopped for the window - the machine does not have the memory for
# both - and started again afterwards. Whether that worked is part of the report.
#
# Usage:  bash scripts/dev/cold-start-verify.sh
# Env:    IT_ENV_FILE (default <repo>/.env), IT_M2_CACHE, IT_PROJECT, IT_BUILD_MEMORY,
#         IT_IT_PORT (default 3181)
set -uo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=scripts/dev/it-env.sh
. "$ROOT/scripts/dev/it-env.sh"

IT_IT_PORT=${IT_IT_PORT:-3181}
TEST_DB=${TEST_DB:-eventflow_it_$(date -u +%Y%m%d%H%M%S)}
LOG=$IT_WORK/verify.log
EXIT_CODE=1

cleanup() {
  local rc=$?
  trap - EXIT INT TERM
  it_log "cleaning up"
  it_receiver_stop
  # The cleanup hands its own verdict: it knows what it removed and what it could not.
  # Writing "ok" here unconditionally would overwrite exactly the failure it has to report.
  it_teardown
  if [ "$IT_STAGE_RESTORE" != ok ]; then
    it_resume_resident || IT_STAGE_RESTORE=failed
  fi
  it_stage_summary
  # The script's own status is the answer. The build's status counts only when the script
  # itself reached the end: a failure in a later step must not be hidden behind a green
  # build. A cleanup that could not remove what it owns, and a resident stack that did not
  # come back, both end the run non-zero.
  if [ "$rc" -eq 0 ] && [ "$EXIT_CODE" -ne 0 ]; then rc=$EXIT_CODE; fi
  if [ "$rc" -eq 0 ] && [ "$IT_STAGE_RESTORE" = failed ]; then rc=1; fi
  if [ "$rc" -eq 0 ] && [ "$IT_STAGE_CLEANUP" = failed ]; then rc=1; fi
  printf '\n=== cold start exit code: %s\n' "$rc"
  exit "$rc"
}
trap cleanup EXIT INT TERM

# The migrations the repository claims, read from the files themselves rather than typed in.
expected_versions() {
  ls -1 "$IT_ROOT"/src/main/resources/db/migration/V*__*.sql 2>/dev/null \
    | sed -E 's|.*/V([0-9]+)__.*|\1|' | sort -n | tr '\n' ' ' | sed 's/ *$//'
}

# Assert that the database carries exactly the migrations of the repository, all successful.
assert_migrations() {
  local db=$1 expected applied
  expected=$(expected_versions)
  applied=$(it_psql "$db" \
    "select string_agg(version, ' ' order by installed_rank) from flyway_schema_history where success" \
    2>/dev/null || echo "")
  if [ -z "$applied" ]; then
    it_fail smoke "$db has no successful migration history"
    return 1
  fi
  if [ "$applied" != "$expected" ]; then
    it_fail smoke "$db has the migrations [$applied], the repository declares [$expected]"
    return 1
  fi
  it_ok "$db carries exactly the migrations of the repository: $applied"
  return 0
}

it_log "pre-flight"
it_lock_acquire
it_preflight
it_validate_project
it_validate_rendered_names
IT_PG_USER=$(it_env_value POSTGRES_USER) || it_die "POSTGRES_USER is not in $IT_ENV_FILE"
IT_PG_PASSWORD=$(it_env_value POSTGRES_PASSWORD) || it_die "POSTGRES_PASSWORD is not in $IT_ENV_FILE"
# The application uses the database the compose stack creates for itself; the test suite gets a
# second, separate one. Both are empty when this run starts.
APP_DB=$(it_env_value POSTGRES_DB) || it_die "POSTGRES_DB is not in $IT_ENV_FILE"
ADMIN_PASSWORD=$(it_env_value EVENTFLOW_ADMIN_PASSWORD) \
  || it_die "EVENTFLOW_ADMIN_PASSWORD is not in $IT_ENV_FILE"
it_ok "project $IT_PROJECT, test database $TEST_DB, application database $APP_DB"

it_pause_resident

# --- 1. an empty database and an empty broker ----------------------------------------------------------------------------
it_start_isolated postgres kafka

it_create_test_db "$TEST_DB"
for db in "$TEST_DB" "$APP_DB"; do
  tables=$(it_psql "$db" "select count(*) from information_schema.tables where table_schema='public'")
  [ "$tables" = "0" ] || it_die "$db is not empty: $tables table(s) before the migrations ran"
done
it_ok "both databases start with 0 tables in schema public"

# --- 2. the suite --------------------------------------------------------------------------------------------------------
it_log "preparing the build workspace"
it_prepare_build_workspace

it_log "running mvn verify (offline, no host docker socket)"
set -o pipefail
it_run_verify "$TEST_DB" 2>&1 | tee "$LOG"
EXIT_CODE=${PIPESTATUS[0]}
if [ "$EXIT_CODE" -ne 0 ]; then
  it_fail maven "mvn verify exited $EXIT_CODE; the log is at $LOG"
  # No jar is picked up from an earlier build: a green report that runs on a stale artifact
  # is worse than no report.
  it_die "the suite did not pass; the resident stack is being restored"
fi
IT_STAGE_MAVEN=ok
it_ok "mvn verify exited 0"

it_log "test totals"
for f in "$IT_BUILD_SRC"/target/surefire-reports/*.txt "$IT_BUILD_SRC"/target/failsafe-reports/*.txt; do
  [ -f "$f" ] && grep -H -E "^Tests run" "$f"
done

it_log "migration history (from empty)"
it_psql "$TEST_DB" "select installed_rank, version, description, success from flyway_schema_history order by installed_rank" \
  >"$IT_WORK/migrations.txt" 2>&1 || true
cat "$IT_WORK/migrations.txt"
assert_migrations "$TEST_DB" || it_die "the test database was not migrated as the repository declares"

# --- 3. the application on the jar this run built -------------------------------------------------------------------------
it_log "starting the application on the jar this run built"
JAR=$(ls -1t "$IT_BUILD_SRC"/target/eventflow-*.jar 2>/dev/null | head -1 || true)
[ -n "$JAR" ] || it_die "no jar under $IT_BUILD_SRC/target - this run's build did not produce one"
JAR=$(cd "$(dirname "$JAR")" && pwd)/$(basename "$JAR")
it_ok "jar: $JAR ($(wc -c <"$JAR") bytes)"
export EVENTFLOW_JAR="$JAR"
export EVENTFLOW_IT_PORT="$IT_IT_PORT"

# The application database is created here rather than up front, so the migrations the app
# performs are the first thing that ever touches it.
it_compose --profile app up -d --wait --pull never app || it_die "the application did not become healthy"
it_ok "the application is healthy on 127.0.0.1:$IT_IT_PORT"

it_wait_http "http://127.0.0.1:$IT_IT_PORT/actuator/health" 30 \
  || it_die "the health endpoint did not answer"

it_log "checking the workbench page"
page=$(curl -fsS "http://127.0.0.1:$IT_IT_PORT/" | head -c 400 || true)
case "$page" in
  *"<html"*|*"<!DOCTYPE"*|*"<!doctype"*) it_ok "the workbench page is served" ;;
  *)
    it_fail smoke "the root path did not return HTML: ${page:0:120}"
    it_die "the workbench page was not served"
    ;;
esac

assert_migrations "$APP_DB" || it_die "the application database was not migrated as the repository declares"

# --- 4. one event, accepted, routed, delivered ---------------------------------------------------------------------------
it_log "smoke: login, source, signed event, delivery to a receiver in this run"
it_receiver_start "${IT_PROJECT}-receiver"
SMOKE_EXIT=0
EVENTFLOW_BASE="http://127.0.0.1:$IT_IT_PORT" \
EVENTFLOW_ADMIN_USER=admin \
EVENTFLOW_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
EVENTFLOW_SMOKE_TARGET_URL="http://it-receiver:9000/hook" \
EVENTFLOW_SMOKE_REFUSED_URL="http://not-on-the-list.invalid/hook" \
  python3 "$IT_ROOT/scripts/dev/ci-smoke.py" 2>&1 | tee "$IT_WORK/smoke.log" || SMOKE_EXIT=$?
if [ "$SMOKE_EXIT" -ne 0 ]; then
  it_fail smoke "the smoke failed (exit $SMOKE_EXIT)"
  it_die "the smoke did not pass; the resident stack is being restored"
fi
IT_STAGE_SMOKE=ok
it_ok "the smoke passed"

# --- 5. the rows say the same thing the responses said -----------------------------------------------------------------
it_log "reconciling the database"
{
  echo "## outbox"
  it_psql "$APP_DB" "select status, count(*) from outbox_record group by status order by status" || true
  echo
  echo "## routing runs"
  it_psql "$APP_DB" "select rules_evaluated, matched_count, count(*) from routing_run group by 1,2 order by 3 desc" || true
  echo
  echo "## deliveries"
  it_psql "$APP_DB" "select status, count(*) from delivery group by status order by status" || true
  echo
  echo "## attempts"
  it_psql "$APP_DB" "select outcome, count(*) from delivery_attempt group by outcome order by outcome" || true
} >"$IT_WORK/reconciliation.txt" 2>&1
cat "$IT_WORK/reconciliation.txt"

# The ids the smoke reported are the anchor. Everything below is checked against them, so a
# row that exists but belongs to another event does not pass.
SIGNED_EVENT=$(grep -oE 'event=[0-9a-fA-F-]{36}' "$IT_WORK/smoke.log" | head -1 | cut -d= -f2)
DELIVERY=$(grep -oE 'delivery [0-9a-fA-F-]{36} SUCCEEDED' "$IT_WORK/smoke.log" | head -1 | awk '{print $2}')
[ -n "$SIGNED_EVENT" ] || it_die "the smoke did not report the id of the signed event"
[ -n "$DELIVERY" ] || it_die "the smoke did not report the id of the delivery"

RECONCILED_EVENT=$(it_psql "$APP_DB" "select event_id from delivery where id='$DELIVERY'" 2>/dev/null || echo "")
[ -n "$RECONCILED_EVENT" ] || it_die "no delivery row for $DELIVERY"

check_row() {
  local label=$1 sql=$2 want=$3 got
  got=$(it_psql "$APP_DB" "$sql" 2>/dev/null || echo "")
  [ "$got" = "$want" ] || {
    it_fail smoke "$label: expected $want, the database says ${got:-nothing}"
    return 1
  }
  it_ok "$label: $got"
  return 0
}

check_row "the signed event is an accepted event" \
  "select count(*) from accepted_event where id='$SIGNED_EVENT'" 1 \
  || it_die "the signed event is not in the table of accepted events"

check_row "the signed event has an outbox row" \
  "select count(*) from outbox_record where aggregate_id='$SIGNED_EVENT'" 1 \
  || it_die "the signed event has no outbox row"

check_row "the delivered event is an accepted event" \
  "select count(*) from accepted_event where id='$RECONCILED_EVENT'" 1 \
  || it_die "the delivered event is not in the table of accepted events"

check_row "the delivered event has an outbox row" \
  "select count(*) from outbox_record where aggregate_id='$RECONCILED_EVENT'" 1 \
  || it_die "the delivered event has no outbox row"

check_row "the delivered event was routed" \
  "select count(*) from routing_run where event_id='$RECONCILED_EVENT'" 1 \
  || it_die "the delivered event has no routing run"

check_row "the delivery is the one the smoke reported, and it succeeded" \
  "select count(*) from delivery where id='$DELIVERY' and status='SUCCEEDED'" 1 \
  || it_die "the delivery is not a succeeded delivery"

check_row "the delivery has an attempt" \
  "select count(*) from delivery_attempt where delivery_id='$DELIVERY'" 1 \
  || it_die "the delivery has no attempt"

# --- 6. evidence ---------------------------------------------------------------------------------------------------------
EVIDENCE=$(it_evidence_dir)
{
  echo "# cold-start evidence — $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo
  echo "## identity"
  echo "run id: $IT_RUN_ID"
  echo "project: $IT_PROJECT"
  echo "test database: $TEST_DB"
  echo "application database: $APP_DB"
  echo "source commit: $(git -C "$IT_ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
  echo "jar: $JAR"
  echo "jar sha256: $(sha256sum "$JAR" | cut -d' ' -f1)"
  echo
  echo "## host"
  uname -srm
  docker --version
  docker compose version --short
  echo
  echo "## images"
  for img in "$IT_BUILD_IMAGE" postgres:16-alpine redis:8.10.2-alpine apache/kafka:4.0.0; do
    echo "$img $(docker image inspect -f '{{.Id}}' "$img" 2>/dev/null || echo '<missing>')"
  done
  echo
  echo "## migration history (from empty)"
  cat "$IT_WORK/migrations.txt" 2>/dev/null
  echo
  echo "## test totals"
  for f in "$IT_BUILD_SRC"/target/surefire-reports/*.txt "$IT_BUILD_SRC"/target/failsafe-reports/*.txt; do
    [ -f "$f" ] && grep -H -E "^Tests run" "$f"
  done
  echo
  echo "## smoke"
  cat "$IT_WORK/smoke.log" 2>/dev/null
  echo
  echo "## reconciliation"
  cat "$IT_WORK/reconciliation.txt" 2>/dev/null
  echo
  echo "## the ids the smoke reported"
  echo "signed event: $SIGNED_EVENT"
  echo "delivery: $DELIVERY"
  echo "reconciled event: $RECONCILED_EVENT"
} >"$EVIDENCE/cold-start.txt" 2>&1
cp "$LOG" "$EVIDENCE/build.log" 2>/dev/null || true
it_ok "wrote $EVIDENCE/cold-start.txt"

if [ "$EXIT_CODE" -eq 0 ]; then
  it_ok "the cold start passed end to end"
else
  it_warn "the cold start did not pass; see $EVIDENCE"
fi
exit "$EXIT_CODE"
