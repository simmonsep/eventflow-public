#!/usr/bin/env bash
#
# One-time migration: move the broker's data out of the container's writable layer and into a
# named volume, so that recreating the broker keeps the cluster.
#
# The reason this exists: the broker was started with no volume on its log directory, so the
# KRaft metadata, the topics and the committed offsets live in the container's writable layer.
# `docker compose up` that recreates the broker throws that layer away and the broker comes
# back as a different cluster with an empty log - the offsets are gone and every consumer
# starts from the beginning.
#
# Phases, each one separately runnable and each one verifiable:
#
#   snapshot   record the state that must not change (cluster id, topics, offsets, row counts)
#   migrate    stop the app, stop the broker, back the data up, restore it into the volume,
#              recreate the broker from compose.yaml
#   verify     compare the state after the migration with the snapshot
#   rebuild    recreate the broker once more under the same freeze and verify again - this is
#              what proves the data now lives in the volume and not in the writable layer
#   sample     read-only: record the current offsets and lag without changing anything
#
# Usage: bash scripts/dev/kafka-persist.sh <snapshot|migrate|verify|rebuild|sample>
# Env:   ENV_FILE, PROJECT, BACKUP_DIR, ARTIFACT_DIR
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
PROJECT=${PROJECT:-eventflow-dev}
ENV_FILE=${ENV_FILE:-$ROOT/.env}
if [ ! -f "$ENV_FILE" ] && [ -f ./.env ]; then
  ENV_FILE=./.env
fi
BACKUP_DIR=${BACKUP_DIR:-./backup}
ARTIFACT_DIR=${ARTIFACT_DIR:-./artifacts}
VOLUME=${VOLUME:-eventflow-dev-kafka-data}
KAFKA=eventflow-dev-kafka
APP=eventflow-dev-app
STAMP=${STAMP:-$(date -u +%Y%m%dT%H%M%SZ)}
# A stable name: the phases are separate commands, and the snapshot has to be the one
# the next phase reads. The timestamp lives inside the file.
SNAPSHOT=$BACKUP_DIR/kafka-snapshot.txt
# Where the broker keeps its data. It was the container's writable layer before the
# migration and the named volume afterwards; the variable names the place to read.
CURRENT_LOG_DIR=${CURRENT_LOG_DIR:-/var/lib/kafka/data}

PHASE=${1:-}
[ -n "$PHASE" ] || { sed -n '3,27p' "$0"; exit 2; }

say() { printf '\n== %s\n' "$*"; }
ok()  { printf '   ok  %s\n' "$*"; }
die() { printf '%s\n' "$*" >&2; exit 1; }

compose() {
  docker compose --project-name "$PROJECT" --env-file "$ENV_FILE" \
    -f "$ROOT/compose.yaml" "$@"
}

kafka_run() {
  docker exec "$KAFKA" "$@"
}

# The id of the cluster, read from the broker's own metadata.
#
# It is read here and not copied from the container name or from the compose file because
# the whole point of the number is to say which cluster this data belongs to. A sample that
# cannot name its cluster cannot be compared with anything, so a missing id is a failed
# read and not an empty field.
cluster_id() {
  local id
  id=$(kafka_run cat "${CURRENT_LOG_DIR}/meta.properties" 2>/dev/null \
        | sed -n 's/^cluster.id=//p' || true)
  case "$id" in
    '') die "the cluster id could not be read from ${CURRENT_LOG_DIR}/meta.properties" ;;
  esac
  printf '%s' "$id"
}

# The number of partitions of one topic, as the broker reports it.
#
# The broker prints it on the first line of --describe, tab separated:
#   Topic: <name>	TopicId: <id>	PartitionCount: 3	...
# A count that cannot be read is an error. The earlier version of this script wrote "?"
# for a topic it could not count, and a report with a "?" in it is a hole the next reader
# has to notice - in a record of what a cluster holds, a hole is worse than no record.
partition_count() {
  local topic="$1" count
  count=$(kafka_run /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 \
           --describe --topic "$topic" 2>/dev/null \
           | sed -n '1p' | tr '\t' '\n' | sed -n 's/^PartitionCount: //p' || true)
  case "$count" in
    ''|*[!0-9]*) die "the partition count of $topic could not be read from the broker" ;;
  esac
  [ "$count" -gt 0 ] || die "the broker reports $count partitions for $topic"
  printf '%s' "$count"
}

# The log end offsets of one topic, one line per partition: topic:partition:offset.
#
# kafka-get-offsets.sh prints no header - the output is topic:partition:offset, one line per
# partition. An earlier version of this script piped it through `tail -n +2`, which threw
# away the first line of every topic and with it the offset of partition 0. The partition
# set is now checked against the broker's own list, so a missing line is an error rather
# than a quietly shorter answer.
log_end_offsets() {
  local topic="$1" raw line partition offset expected got
  raw=$(kafka_run /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server localhost:9092 \
        --topic "$topic" 2>/dev/null) || die "kafka-get-offsets.sh failed for $topic"
  [ -n "$raw" ] || die "kafka-get-offsets.sh returned nothing for $topic"

  # The count comes from the broker itself, and it is not optional: a topic whose count
  # cannot be read stops the read here instead of producing a shorter answer.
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

# The committed offsets of the consumer group, one line per topic and partition.
# The consumer group output is a space-aligned table:
#   GROUP TOPIC PARTITION CURRENT-OFFSET LOG-END-OFFSET LAG CONSUMER-ID HOST CLIENT-ID
# The group name and the consumer id name the instance that happened to be connected, and
# they change when the application restarts. The offsets do not, so they are what is kept.
group_offsets() {
  kafka_run /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 \
    --describe --group eventflow-routing 2>/dev/null \
    | awk 'NF >= 6 && $1 != "GROUP" && $1 != "Consumer" {print $2":"$3":"$4}' | sort
}

# The lag of the group for one topic: topic:partition:lag.
#
# The end offsets and the committed offsets are kept apart on purpose. A partition the group
# has never committed is shown with a committed offset of 0, so it does not disappear from
# the report just because nothing has been consumed from it yet.
topic_lag() {
  local topic="$1" ends committed partition end_offset committed_offset
  ends=$(log_end_offsets "$topic")
  # group_offsets prints topic:partition:offset, so the committed offset of one partition is
  # the third field. The comparison below has to look at the second field, the partition.
  committed=$(group_offsets | awk -F: -v t="$topic" '$1 == t {print $2":"$3}')
  while IFS=: read -r _ partition end_offset; do
    [ -n "$partition" ] || continue
    committed_offset=$(printf '%s\n' "$committed" | awk -F: -v p="$partition" '$1 == p {print $2}')
    committed_offset=${committed_offset:-0}
    printf '%s:%s:%s\n' "$topic" "$partition" "$((end_offset - committed_offset))"
  done <<EOF
$ends
EOF
}

write_state() {
  local out=$1
  {
    echo "# kafka state $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo
    echo "## container"
    docker inspect "$KAFKA" --format 'id={{.Id}} image={{.Image}}'
    echo
    echo "## cluster id"
    kafka_run cat "${CURRENT_LOG_DIR}/meta.properties" 2>/dev/null | grep '^cluster.id=' || echo "cluster.id=?"
    echo
    echo "## topics and partitions"
    kafka_run /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list 2>/dev/null | sort
    echo
    echo "## log end offsets"
    # The internal offsets topic is excluded: its own end offset is bookkeeping that moves when
    # a group commits, and the committed offsets themselves are listed below.
    for topic in $(kafka_run /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list 2>/dev/null); do
      [ "$topic" = "__consumer_offsets" ] && continue
      log_end_offsets "$topic"
    done | sort
    echo
    echo "## consumer group offsets"
    # The consumer id and the host are cut off: they name the instance that happened to be
    # connected, and they change when the application restarts. The offsets do not.
    group_offsets
    echo
    echo "## database rows"
    docker exec -e PGPASSWORD="$(grep -m1 '^POSTGRES_PASSWORD=' "$ENV_FILE" | cut -d= -f2-)" \
      "${PROJECT}-postgres" psql -U "$(grep -m1 '^POSTGRES_USER=' "$ENV_FILE" | cut -d= -f2-)" \
      -d "$(grep -m1 '^POSTGRES_DB=' "$ENV_FILE" | cut -d= -f2-)" -tAc \
      "select 'accepted_event=' || (select count(*) from accepted_event)
              || ' outbox=' || (select count(*) from outbox_record)
              || ' delivery=' || (select count(*) from delivery)
              || ' routing_run=' || (select count(*) from routing_run)"
  } >"$out" 2>&1
}

case "$PHASE" in
  snapshot)
    say "recording the state that must not change"
    write_state "$SNAPSHOT"
    ok "state recorded in $SNAPSHOT"
    sed -n '1,40p' "$SNAPSHOT"
    ;;

  migrate)
    say "1. stopping the application"
    docker stop "$APP" >/dev/null || true
    say "2. stopping the broker and backing up its data"
    docker stop -t 60 "$KAFKA" >/dev/null
    mkdir -p "$BACKUP_DIR"
    docker run --rm --pull never \
      -v "${PROJECT}-kafka:/data:ro" \
      -v "$BACKUP_DIR:/backup" \
      postgres:16-alpine \
      sh -c 'cd /data && tar czf /backup/kafka-data-'"$STAMP"'.tgz . && ls -la /backup'
    say "3. the metadata that identifies the cluster"
    docker run --rm --pull never \
      -v "${PROJECT}-kafka:/data:ro" \
      postgres:16-alpine \
      sh -c 'cat /data/meta.properties' | tee "$BACKUP_DIR/kafka-meta-$STAMP.txt"
    say "   meta.properties sha256: $(cat "$BACKUP/../kafka-meta-$STAMP.txt")"

    say "4. creating the volume $VOLUME"
    # The labels compose puts on a volume it created itself. Without them compose warns on
    # every later command that the volume is not its own - and a warning that appears on
    # every command is a warning nobody reads.
    docker volume create \
      --label com.docker.compose.project="$PROJECT" \
      --label com.docker.compose.volume=kafka-data \
      --label com.docker.compose.version="$(docker compose version --short)" \
      "$VOLUME" >/dev/null
    ok "volume created"

    say "5. restoring the data into the volume"
    docker run --rm --pull never \
      -v "$VOLUME":/data \
      -v "$BACKUP":/backup:ro \
      postgres:16-alpine \
      sh -c 'cp -a /backup/. /data/ && chown -R 1000:1000 /data && ls /data | head'
    restored=$(docker run --rm --pull never -v "$VOLUME":/data postgres:16-alpine \
      sh -c 'find /data -type f | wc -l')
    [ "$restored" -ge "$files" ] || die "the volume holds $restored files, the backup holds $files"
    ok "restored $restored files into $VOLUME"

    say "6. recreating the broker from compose.yaml (log dir on the volume)"
    compose up -d --no-deps --pull never --force-recreate kafka
    for _ in $(seq 1 60); do
      state=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$KAFKA" 2>/dev/null || echo missing)
      [ "$state" = healthy ] && break
      sleep 2
    done
    [ "$(docker inspect -f '{{.State.Health.Status}}' "$KAFKA")" = healthy ] \
      || die "the broker did not become healthy after the migration"
    ok "the broker is healthy with its data on $VOLUME"
    ;;

  verify)
    [ -f "$SNAPSHOT" ] || die "no snapshot at $SNAPSHOT"
    AFTER=$BACKUP_DIR/kafka-state-$STAMP.txt
    write_state "$AFTER"
    say "comparing $AFTER with $SNAPSHOT"
    # The container id and the image id are expected to differ: the broker was recreated.
    diff <(grep -v -e '^id=' -e '^# kafka state' "$SNAPSHOT") \
         <(grep -v -e '^id=' -e '^# kafka state' "$AFTER") && ok "the cluster, topics, offsets and row counts are unchanged" \
      || die "the state changed; the diff is above"
    ;;

  rebuild)
    [ -f "$SNAPSHOT" ] || die "no snapshot at $SNAPSHOT"
    say "1. stopping the application"
    docker stop "$APP" >/dev/null || true
    # The state to compare against is taken now, not at the beginning: the application has run
    # since then and has legitimately moved the offsets forward. What has to survive the
    # rebuild is the state as it is at this moment.
    BEFORE=$BACKUP_DIR/kafka-state-before-rebuild-$STAMP.txt
    write_state "$BEFORE"
    ok "state recorded in $BEFORE"
    say "2. stopping and recreating the broker, once more, from the same definition"
    docker stop -t 60 "$KAFKA" >/dev/null
    compose up -d --no-deps --pull never --force-recreate kafka
    for _ in $(seq 1 60); do
      state=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$KAFKA" 2>/dev/null || echo missing)
      [ "$state" = healthy ] && break
      sleep 2
    done
    [ "$(docker inspect -f '{{.State.Health.Status}}' "$KAFKA")" = healthy ] \
      || die "the broker did not become healthy after the rebuild"
    ok "the broker came back healthy"
    AFTER=$BACKUP_DIR/kafka-state-rebuild-$STAMP.txt
    write_state "$AFTER"
    diff <(grep -v -e '^id=' -e '^# kafka state' "$BEFORE") \
         <(grep -v -e '^id=' -e '^# kafka state' "$AFTER") \
      && ok "the cluster, topics, offsets and row counts survived the rebuild" \
      || die "the state changed across the rebuild; the diff is above"
    ;;

  sample)
    # Read-only. It records what the broker looks like now, with the committed offsets, the
    # log end offsets and the lag kept apart: the earlier snapshot recorded the end offsets
    # only, so a reader had to assume where the group was.
    #
    # Everything that can fail is read before the report is opened. A sample that could not
    # be read completely is not a sample with a hole in it - it is a failed sample, and it
    # ends in a non-zero exit code instead of writing a report that looks finished. The
    # earlier version wrote a "?" where the partition count should have been and called the
    # result a sample.
    OUT=$BACKUP_DIR/kafka-sample-$STAMP.txt
    say "recording a read-only sample of the broker"
    mkdir -p "$BACKUP_DIR"

    cluster=$(cluster_id)
    topics=$(kafka_run /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list 2>/dev/null | sort || true)
    [ -n "$topics" ] || die "the broker reported no topics; the sample would describe nothing"

    counts=$(
      topic=""
      count=""
      while IFS= read -r topic; do
        [ -n "$topic" ] || continue
        count=$(partition_count "$topic") || exit 1
        printf '%s:%s\n' "$topic" "$count"
      done <<EOF
$topics
EOF
    )

    ends=$(
      for topic in $topics; do
        [ "$topic" = "__consumer_offsets" ] && continue
        log_end_offsets "$topic"
      done
    )
    committed=$(group_offsets)
    lags=$(
      for topic in $topics; do
        [ "$topic" = "__consumer_offsets" ] && continue
        topic_lag "$topic"
      done
    )
    rows=$(
      docker exec -e PGPASSWORD="$(grep -m1 '^POSTGRES_PASSWORD=' "$ENV_FILE" | cut -d= -f2-)" \
        "${PROJECT}-postgres" psql -U "$(grep -m1 '^POSTGRES_USER=' "$ENV_FILE" | cut -d= -f2-)" \
        -d "$(grep -m1 '^POSTGRES_DB=' "$ENV_FILE" | cut -d= -f2-)" -tAc \
        "select 'accepted_event=' || (select count(*) from accepted_event)
                || ' outbox=' || (select count(*) from outbox_record)
                || ' delivery=' || (select count(*) from delivery)
                || ' routing_run=' || (select count(*) from routing_run)"
    )

    {
      echo "# kafka sample $(date -u +%Y-%m-%dT%H:%M:%SZ)"
      echo "# read-only: nothing was changed, migrated, rebuilt or reset"
      echo
      echo "## cluster id"
      echo "cluster.id=$cluster"
      echo
      echo "## topics and partition counts"
      printf '%s\n' "$counts"
      echo
      echo "## log end offsets (topic:partition:offset)"
      printf '%s\n' "$ends"
      echo
      echo "## committed offsets (topic:partition:offset)"
      printf '%s\n' "$committed"
      echo
      echo "## lag (topic:partition:lag)"
      printf '%s\n' "$lags"
      echo
      echo "## database rows"
      printf '%s\n' "$rows"
    } >"$OUT"
    ok "sample recorded in $OUT"
    cat "$OUT"
    ;;

  *)
    die "unknown phase: $PHASE"
    ;;
esac
