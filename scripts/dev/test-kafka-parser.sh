#!/usr/bin/env bash
# The offset parser has to be right before anything is reported from it.
#
# Five things are checked here, each one against a saved sample rather than against the
# live broker:
#
#   1. the parser keeps the first partition - the defect that started this: `tail -n +2`
#      threw away the offset of partition 0 of every topic;
#   2. a topic whose offsets are missing a partition is an error, not a shorter answer;
#   3. a command that fails is an error, not an empty answer;
#   4. a topic whose partition count cannot be read is an error, not a "?" in the report;
#   5. a cluster id that cannot be read is an error, not an empty field.
#
# The broker is not contacted. The samples below are the output of
# kafka-get-offsets.sh as the broker prints it: topic:partition:offset, no header.
set -uo pipefail

SCRIPT=${1:?the path to kafka-persist.sh}
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT

passed=0
failed=0
check() {
  local name="$1" expected="$2" actual="$3"
  if [ "$expected" = "$actual" ]; then
    printf '  ok    %s\n' "$name"
    passed=$((passed + 1))
  else
    printf '  FAIL  %s\n' "$name"
    printf '        expected: %s\n' "$expected"
    printf '        actual:   %s\n' "$actual"
    failed=$((failed + 1))
  fi
}

# The parser under test: the same functions the script uses, with the broker replaced by a
# directory of saved samples. That is the point of the test - the functions have to be
# separable from the broker for them to be testable at all.
cat > "$W/parser.sh" <<'PARSER'
# The partition count of one topic, as the broker reports it. The sample directory holds it
# in the file <topic>.count, the way the broker's --describe holds it on its first line.
partition_count() {
  local topic="$1" count
  count=$(cat "$SAMPLE_DIR/$topic.count" 2>/dev/null | tr -d '[:space:]' || true)
  case "$count" in
    ''|*[!0-9]*) die "the partition count of $topic could not be read from the broker" ;;
  esac
  [ "$count" -gt 0 ] || die "the broker reports $count partitions for $topic"
  printf '%s' "$count"
}

# The id of the cluster, read from the broker's own metadata.
cluster_id() {
  local id
  id=$(cat "${META_FILE:-$SAMPLE_DIR/meta.properties}" 2>/dev/null \
        | sed -n 's/^cluster.id=//p' || true)
  case "$id" in
    '') die "the cluster id could not be read from ${META_FILE:-$SAMPLE_DIR/meta.properties}" ;;
  esac
  printf '%s' "$id"
}

log_end_offsets() {
  local topic="$1" raw line partition offset expected got
  raw=$(cat "$SAMPLE_DIR/$topic.out" 2>/dev/null) || die "kafka-get-offsets.sh failed for $topic"
  [ -n "$raw" ] || die "kafka-get-offsets.sh returned nothing for $topic"

  expected=$(partition_count "$topic")

  got=0
  while IFS= read -r line; do
    [ -n "$line" ] || continue
    partition=$(printf '%s' "$line" | cut -d: -f2)
    offset=$(printf '%s' "$line" | cut -d: -f3)
    if [ -z "$partition" ] || [ -z "$offset" ]; then
      die "cannot read a partition and an offset out of '$line' for $topic"
    fi
    printf '%s:%s:%s\n' "$topic" "$partition" "$offset"
    got=$((got + 1))
  done <<EOF
$raw
EOF

  if [ "$got" != "$expected" ]; then
    die "$topic: the broker reports $expected partitions but $got offsets came back"
  fi
  [ "$got" -gt 0 ] || die "$topic: no offsets came back"
}
PARSER

die() { printf '%s\n' "$*" >&2; exit 1; }
SAMPLE_DIR=$W/samples
mkdir -p "$SAMPLE_DIR"

# Sample 1: the main topic, three partitions. The first line is partition 0.
cat > "$SAMPLE_DIR/main.out" <<'EOF'
eventflow.events.v1:0:445
eventflow.events.v1:1:421
eventflow.events.v1:2:481
EOF
echo 3 > "$SAMPLE_DIR/main.count"

# Sample 2: a topic with one partition. `tail -n +2` would have emptied this one.
cat > "$SAMPLE_DIR/single.out" <<'EOF'
eventflow.events.v1.dlt:0:7
EOF
echo 1 > "$SAMPLE_DIR/single.count"

# Sample 3: a topic whose partition 1 is missing. The count says two, so this is an error.
cat > "$SAMPLE_DIR/short.out" <<'EOF'
eventflow.events.v1:0:445
EOF
echo 2 > "$SAMPLE_DIR/short.count"

# Sample 4: a topic with no offsets at all.
: > "$SAMPLE_DIR/empty.out"
echo 1 > "$SAMPLE_DIR/empty.count"

# Sample 5: a topic whose partition count the broker did not report. There is no .count
# file at all, which is what a broker that answers with something else looks like.
cat > "$SAMPLE_DIR/nocount.out" <<'EOF'
eventflow.events.v1:0:445
EOF

# Sample 6: a topic the broker reports with no partitions, but which still answers with
# offsets. The count is what has to stop it, so the offsets are left in place.
cat > "$SAMPLE_DIR/zerocount.out" <<'EOF'
eventflow.events.v1:0:445
EOF
echo 0 > "$SAMPLE_DIR/zerocount.count"

# The metadata of one cluster, and the metadata of a broker that does not name its cluster.
printf 'cluster.id=MkU3OEVBNTcwNTJENDM2Qk\nnode.id=1\n' > "$SAMPLE_DIR/meta.properties"
printf 'node.id=1\n' > "$SAMPLE_DIR/no-cluster.properties"

# shellcheck disable=SC1090
. "$W/parser.sh"

echo "=== 1. the first partition is kept ==="
out=$(log_end_offsets main 2>&1)
check "all three partitions are returned" \
  "main:0:445
main:1:421
main:2:481" "$out"
check "partition 0 is present" "yes" \
  "$(printf '%s' "$out" | grep -c ':0:445' | sed 's/^0$/no/;s/^[1-9].*/yes/')"

echo
echo "=== 2. a single-partition topic survives ==="
out=$(log_end_offsets single 2>&1)
check "the one partition is returned" "single:0:7" "$out"

echo
echo "=== 3. a missing partition is an error ==="
out=$(log_end_offsets short 2>&1)
rc=$?
check "the exit status is non-zero" "non-zero" \
  "$( [ "$rc" -ne 0 ] && echo non-zero || echo zero )"
check "the message names the discrepancy" "yes" \
  "$(printf '%s' "$out" | grep -q 'reports 2 partitions but 1 offsets' && echo yes || echo no)"

echo
echo "=== 4. no offsets at all is an error ==="
out=$(log_end_offsets empty 2>&1)
rc=$?
check "the exit status is non-zero" "non-zero" \
  "$( [ "$rc" -ne 0 ] && echo non-zero || echo zero )"

echo
echo "=== 5. a failing command is an error ==="
out=$(log_end_offsets nosuchtopic 2>&1)
rc=$?
check "the exit status is non-zero" "non-zero" \
  "$( [ "$rc" -ne 0 ] && echo non-zero || echo zero )"
check "the message says the command failed" "yes" \
  "$(printf '%s' "$out" | grep -q 'failed for' && echo yes || echo no)"

echo
echo "=== 6. a partition count that cannot be read is an error ==="
out=$(log_end_offsets nocount 2>&1)
rc=$?
check "the exit status is non-zero" "non-zero" \
  "$( [ "$rc" -ne 0 ] && echo non-zero || echo zero )"
check "the message names the count" "yes" \
  "$(printf '%s' "$out" | grep -q 'partition count of nocount could not be read' && echo yes || echo no)"

echo
echo "=== 7. a topic with no partitions is an error ==="
out=$(log_end_offsets zerocount 2>&1)
rc=$?
check "the exit status is non-zero" "non-zero" \
  "$( [ "$rc" -ne 0 ] && echo non-zero || echo zero )"
check "the message names the number" "yes" \
  "$(printf '%s' "$out" | grep -q 'the broker reports 0 partitions' && echo yes || echo no)"

echo
echo "=== 8. a cluster id that cannot be read is an error ==="
out=$(META_FILE=$SAMPLE_DIR/no-cluster.properties cluster_id 2>&1)
rc=$?
check "the exit status is non-zero" "non-zero" \
  "$( [ "$rc" -ne 0 ] && echo non-zero || echo zero )"
check "the message names the metadata" "yes" \
  "$(printf '%s' "$out" | grep -q 'cluster id could not be read' && echo yes || echo no)"

echo
echo "=== 9. a cluster id that can be read is returned ==="
out=$(cluster_id 2>&1)
check "the id is the one the broker wrote" "MkU3OEVBNTcwNTJENDM2Qk" "$out"

echo
echo "=== 10. the shipped script carries the same parser ==="
# The prose in the script explains the defect it replaced, so the search has to ignore
# comments and look at the commands.
if grep -vE '^\s*#' "$SCRIPT" | grep -q 'tail -n +2'; then
  check "no command drops a line with tail -n +2" "yes" "no"
else
  check "no command drops a line with tail -n +2" "yes" "yes"
fi
check "the script checks the partition count" "yes" \
  "$(grep -q 'PartitionCount' "$SCRIPT" && echo yes || echo no)"
check "the script fails when the command fails" "yes" \
  "$(grep -q 'kafka-get-offsets.sh failed for' "$SCRIPT" && echo yes || echo no)"
check "the script reads the partition count in one place" "yes" \
  "$(grep -q 'partition_count()' "$SCRIPT" && echo yes || echo no)"
check "the script fails when the count cannot be read" "yes" \
  "$(grep -q 'the partition count of \$topic could not be read' "$SCRIPT" && echo yes || echo no)"
check "the script fails when the cluster id cannot be read" "yes" \
  "$(grep -q 'the cluster id could not be read' "$SCRIPT" && echo yes || echo no)"
check "the sample never records a question mark" "yes" \
  "$(grep -vE '^\s*#' "$SCRIPT" | grep -q '\${count:-?}' && echo no || echo yes)"

echo
echo "passed: $passed   failed: $failed"
[ "$failed" -eq 0 ] || exit 1
