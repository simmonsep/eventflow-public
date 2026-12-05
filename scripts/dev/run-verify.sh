#!/usr/bin/env bash
#
# Routine verification: does the suite pass against a stack this run created?
#
# The rules this script follows, and why each one is here:
#
#   * a unique project name, so two runs cannot inherit each other's containers;
#   * a unique test database, so the suite starts from an empty schema every time - the
#     migrations run from zero instead of inheriting whatever a previous run left behind;
#   * an isolated Kafka, so the running broker never sees a test message. A resident broker
#     and the test suite share one consumer group: the running application takes the test's
#     events, routes them in its own database, and the test waits for a delivery that was
#     never going to arrive. That failure looks like a flaky test and is not one;
#   * the build runs offline and in a copy of the tree, so a verification run cannot change
#     the jar the resident application will start on its next restart;
#   * nothing is deleted because of what it looks like: the objects this run removes are the
#     ones it created, proved by a label or a mount list;
#   * the resident stack is stopped for the window and started again afterwards, and the
#     report says whether that worked.
#
# Usage:  bash scripts/dev/run-verify.sh
# Env:    IT_ENV_FILE (default <repo>/.env), IT_M2_CACHE, IT_PROJECT, IT_BUILD_MEMORY
set -uo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=scripts/dev/it-env.sh
. "$ROOT/scripts/dev/it-env.sh"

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
  # The script's own status is the answer; a failure in a later step must not be hidden
  # behind a green build. A cleanup that could not remove what it owns, and a resident
  # stack that did not come back, both end the run non-zero.
  if [ "$rc" -eq 0 ] && [ "$EXIT_CODE" -ne 0 ]; then rc=$EXIT_CODE; fi
  if [ "$rc" -eq 0 ] && [ "$IT_STAGE_RESTORE" = failed ]; then rc=1; fi
  if [ "$rc" -eq 0 ] && [ "$IT_STAGE_CLEANUP" = failed ]; then rc=1; fi
  printf '\n=== verify exit code: %s\n' "$rc"
  exit "$rc"
}
trap cleanup EXIT INT TERM

it_log "pre-flight"
it_lock_acquire
it_preflight
it_validate_project
it_validate_rendered_names
IT_PG_USER=$(it_env_value POSTGRES_USER) || it_die "POSTGRES_USER is not in $IT_ENV_FILE"
IT_PG_PASSWORD=$(it_env_value POSTGRES_PASSWORD) || it_die "POSTGRES_PASSWORD is not in $IT_ENV_FILE"

it_ok "test database: $TEST_DB"

it_pause_resident

# Only postgres and kafka: the suite needs those two, and every container that runs at the
# same time is memory the host does not have.
it_start_isolated postgres kafka

it_log "proving the test database starts empty"
tables=$(it_psql "$TEST_DB" "select count(*) from information_schema.tables where table_schema='public'" 2>/dev/null || echo "")
if [ -z "$tables" ]; then
  it_create_test_db "$TEST_DB"
  tables=$(it_psql "$TEST_DB" "select count(*) from information_schema.tables where table_schema='public'")
fi
[ "$tables" = "0" ] || it_die "the test database is not empty: $tables table(s) before the migrations ran"
it_ok "schema public has 0 tables before the migrations run"

it_log "preparing the build workspace"
it_prepare_build_workspace

it_log "running mvn verify (offline, no host docker socket)"
set -o pipefail
it_run_verify "$TEST_DB" 2>&1 | tee "$LOG"
EXIT_CODE=${PIPESTATUS[0]}

it_log "test totals"
for f in "$IT_BUILD_SRC"/target/surefire-reports/*.txt "$IT_BUILD_SRC"/target/failsafe-reports/*.txt; do
  [ -f "$f" ] && grep -H -E "^Tests run" "$f"
done

if [ "$EXIT_CODE" -ne 0 ]; then
  it_fail maven "mvn verify exited $EXIT_CODE; the log is at $LOG"
  it_die "the suite did not pass; the resident stack is being restored"
fi
IT_STAGE_MAVEN=ok
it_ok "mvn verify exited 0"
exit 0
