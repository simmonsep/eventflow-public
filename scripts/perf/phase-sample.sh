#!/usr/bin/env bash
#
# Samples the pipeline's backlog and the process's cost while one measurement window runs.
#
# A capacity number without its backlog is a number about the client: a run that queues everything
# and finishes the last delivery an hour later has the same "requests per second" as one that keeps
# up. So every window is sampled at a fixed interval, and the samples are kept next to the summary
# rather than averaged into it.
#
# What is sampled, and from where:
#
#   * backlog - the database, because it is the record of what has not happened yet. Outbox rows
#     waiting for the broker with the age of the oldest one, and open deliveries per target with
#     their oldest age. One query, so the sampler cannot disagree with itself between columns.
#   * Kafka lag - the broker, every Nth sample. Each call starts a JVM inside the broker container,
#     which is real CPU on a four-core host, so it is deliberately not every sample; the column is
#     empty in between and says so in the header.
#   * cost - the application container's cgroup and the JVM's own meters. CPU is read as the
#     difference of cumulative microseconds between two samples, so it is cores actually used, not
#     a percentage of one core.
#
# The sampler is part of the experiment, not outside it: it costs a psql connection, a scrape and
# a cgroup read every interval. The interval and what one sample costs are both printed into the
# run record so the number can be discounted rather than trusted blindly.
#
# Usage:
#   phase-sample.sh --out FILE --stop FILE --phase NAME --app CONTAINER --pg CONTAINER \
#                   --base URL [--interval 5] [--kafka CONTAINER] [--group NAME] \
#                   [--healthy-key perf-healthy] [--slow-key perf-slow]
set -uo pipefail

OUT=""
STOP=""
PHASE=""
APP=""
PG=""
BASE=""
KAFKA=""
GROUP="eventflow-routing"
INTERVAL=5
KAFKA_EVERY=6
HEALTHY_KEY="perf-healthy"
SLOW_KEY="perf-slow"

while [ $# -gt 0 ]; do
  case "$1" in
    --out) OUT=$2; shift 2 ;;
    --stop) STOP=$2; shift 2 ;;
    --phase) PHASE=$2; shift 2 ;;
    --app) APP=$2; shift 2 ;;
    --pg) PG=$2; shift 2 ;;
    --base) BASE=$2; shift 2 ;;
    --kafka) KAFKA=$2; shift 2 ;;
    --group) GROUP=$2; shift 2 ;;
    --interval) INTERVAL=$2; shift 2 ;;
    --healthy-key) HEALTHY_KEY=$2; shift 2 ;;
    --slow-key) SLOW_KEY=$2; shift 2 ;;
    *) printf 'unknown argument: %s\n' "$1" >&2; exit 2 ;;
  esac
done

[ -n "$OUT" ] && [ -n "$STOP" ] && [ -n "$PHASE" ] || {
  printf 'usage: phase-sample.sh --out FILE --stop FILE --phase NAME --app C --pg C --base URL\n' >&2
  exit 2
}

: "${POSTGRES_USER:?POSTGRES_USER must be in the environment}"
: "${POSTGRES_PASSWORD:?POSTGRES_PASSWORD must be in the environment}"
: "${POSTGRES_DB:?POSTGRES_DB must be in the environment}"

if [ ! -s "$OUT" ]; then
  printf '%s\n' "ts,phase,elapsed_s,outbox_pending,outbox_oldest_s,delivery_open,delivery_oldest_s,${HEALTHY_KEY}_open,${SLOW_KEY}_open,pg_conns,pg_active,app_cores,app_mem_mib,heap_mib,gc_count,gc_ms,accepted_total,duplicate_total,conflict_total,rejected_total,published_total,delivered_total,failed_total,retried_total,kafka_lag,kafka_lag_max" >"$OUT"
fi

psql_row() {
  docker exec -e PGPASSWORD="$POSTGRES_PASSWORD" "$PG" psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" \
    -tA -F',' -c "$1" 2>/dev/null
}

# One query for the whole backlog: separate queries per column would sample different instants and
# produce a row that never existed.
BACKLOG_SQL="
select
  (select count(*) from outbox_record where status = 'PENDING'),
  (select coalesce(round(extract(epoch from (now() - min(created_at)))::numeric, 0), 0)
     from outbox_record where status = 'PENDING'),
  (select count(*) from delivery where status in ('PENDING', 'DELIVERING')),
  (select coalesce(round(extract(epoch from (now() - min(created_at)))::numeric, 0), 0)
     from delivery where status in ('PENDING', 'DELIVERING')),
  (select count(*) from delivery d join delivery_target t on t.id = d.target_id
     where d.status in ('PENDING', 'DELIVERING') and t.target_key = '$HEALTHY_KEY'),
  (select count(*) from delivery d join delivery_target t on t.id = d.target_id
     where d.status in ('PENDING', 'DELIVERING') and t.target_key = '$SLOW_KEY'),
  (select count(*) from pg_stat_activity where datname = current_database()),
  (select count(*) from pg_stat_activity where datname = current_database() and state = 'active')"

# The JVM's own view, in one scrape. Micrometer's outbox gauges run a count() per scrape, so this
# call is not free either - it is the reason the interval is seconds and not milliseconds.
PROM_SQL='
  /^jvm_memory_used_bytes\{/ && /area="heap"/ { heap += $NF }
  /^jvm_gc_pause_seconds_count\{/ { gc += $NF }
  /^jvm_gc_pause_seconds_sum\{/ { gcms += $NF * 1000 }
  /^eventflow_ingress_accepted_total\{/ { acc += $NF }
  /^eventflow_ingress_duplicate_total\{/ { dup += $NF }
  /^eventflow_ingress_conflict_total\{/ { con += $NF }
  /^eventflow_ingress_rejected_total\{/ { rej += $NF }
  /^eventflow_outbox_published_total\{/ { pub += $NF }
  /^eventflow_delivery_succeeded_total\{/ { ok += $NF }
  /^eventflow_delivery_failed_total\{/ { bad += $NF }
  /^eventflow_delivery_retried_total\{/ { retry += $NF }
  END {
    printf "%.0f %.0f %.0f %.0f %.0f %.0f %.0f %.0f %.0f %.0f %.0f",
      heap/1048576, gc, gcms, acc, dup, con, rej, pub, ok, bad, retry
  }'

cgroup_usage_usec() {
  docker exec "$APP" sh -c 'cat /sys/fs/cgroup/cpu.stat 2>/dev/null' 2>/dev/null \
    | awk '/^usage_usec/ { print $2 }'
}

cgroup_mem_bytes() {
  docker exec "$APP" sh -c 'cat /sys/fs/cgroup/memory.current 2>/dev/null' 2>/dev/null \
    | tr -d '\r'
}

# Sum and maximum lag across partitions, or nothing when the broker was not asked. Printing two
# space-separated numbers (rather than a pre-joined CSV fragment) lets the row assembler keep every
# column in one place.
kafka_lag() {
  [ -n "$KAFKA" ] || return 0
  docker exec "$KAFKA" /opt/kafka/bin/kafka-consumer-groups.sh \
    --bootstrap-server 127.0.0.1:9092 --describe --group "$GROUP" 2>/dev/null \
    | awk '$3 ~ /^[0-9]+$/ && $6 ~ /^[0-9]+$/ { count++; sum += $6; if ($6 > max) max = $6 }
           END { if (count > 0) printf "%d %d", sum, max }'
}

started=$(date +%s)
prev_usage=$(cgroup_usage_usec)
prev_ts=$(date +%s)
iteration=0

while [ ! -f "$STOP" ]; do
  now=$(date +%s)
  elapsed=$((now - started))
  interval=$((now - prev_ts))
  [ "$interval" -lt 1 ] && interval=1

  backlog=$(psql_row "$BACKLOG_SQL")
  prom=$(curl -s --max-time 5 "$BASE/actuator/prometheus" 2>/dev/null | awk "$PROM_SQL")
  # Read into named variables, then printed in the header's order: a row assembled from one string
  # of comma-joined values drifts from its header the first time a column is added.
  heap="" gc_count="" gc_ms="" accepted="" dup="" conflict="" rejected=""
  published="" delivered="" failed="" retried=""
  read -r heap gc_count gc_ms accepted dup conflict rejected published delivered failed retried <<<"$prom"
  usage=$(cgroup_usage_usec)
  mem=$(cgroup_mem_bytes)
  cores=""
  if [ -n "$usage" ] && [ -n "$prev_usage" ] && [ "$usage" -ge "$prev_usage" ]; then
    cores=$(awk -v a="$usage" -v b="$prev_usage" -v d="$interval" 'BEGIN { printf "%.2f", (a-b)/1000000/d }')
  fi
  prev_usage=${usage:-$prev_usage}
  prev_ts=$now
  mem_mib=""
  [ -n "$mem" ] && mem_mib=$(awk -v b="$mem" 'BEGIN { printf "%.0f", b/1048576 }')

  iteration=$((iteration + 1))
  lag_sum=""
  lag_max=""
  if [ $((iteration % KAFKA_EVERY)) -eq 1 ]; then
    read -r lag_sum lag_max <<<"$(kafka_lag)"
  fi

  # Every column is written once, in the header's order. The first version put the Kafka columns in
  # the header in the middle and in the row at the end, which is a table that lies about itself.
  printf '%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s\n' \
    "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$PHASE" "$elapsed" "$backlog" \
    "${cores:--}" "${mem_mib:--}" \
    "${heap:--}" "${gc_count:--}" "${gc_ms:--}" \
    "${accepted:--}" "${dup:--}" "${conflict:--}" "${rejected:--}" \
    "${published:--}" "${delivered:--}" "${failed:--}" "${retried:--}" \
    "$lag_sum" "$lag_max" >>"$OUT"

  sleep "$INTERVAL"
done
