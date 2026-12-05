package com.eventflow.workbench;

import com.eventflow.common.NotFoundException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * Read model for the workbench.
 *
 * <p>Deliberately not the domain repositories: the inbox is a projection with counts per row, and
 * putting those subqueries into {@code AcceptedEventRepository} would make the ingest path pay for
 * the dashboard's conveniences. Reads here are allowed to be a little wider than writes, and every
 * query starts with the workspace id — there is no unscoped method in this class.</p>
 */
@Repository
public class EventQueryRepository {

    private final JdbcTemplate jdbc;

    public EventQueryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param eventType glob-ish filter: {@code ci.*} becomes a prefix match, {@code *} matches all
     */
    public record Filter(String sourceKey, String eventType, String status, Instant before, int limit) {
    }

    private static final RowMapper<EventRow> EVENT_ROW = (rs, rowNum) -> new EventRow(
            rs.getObject("id", UUID.class),
            rs.getString("event_type"),
            rs.getString("status"),
            rs.getTimestamp("received_at").toInstant(),
            rs.getTimestamp("occurred_at") == null ? null : rs.getTimestamp("occurred_at").toInstant(),
            rs.getString("correlation_id"),
            rs.getInt("payload_bytes"),
            rs.getString("source_key"),
            rs.getString("source_name"),
            rs.getInt("matched_rules"),
            rs.getInt("deliveries"),
            rs.getInt("succeeded"),
            rs.getInt("failed"),
            rs.getInt("pending"));

    public List<EventRow> list(UUID workspaceId, Filter filter) {
        StringBuilder sql = new StringBuilder("""
                select e.id, e.event_type, e.status, e.received_at, e.occurred_at,
                       e.correlation_id, e.payload_bytes,
                       s.source_key, s.name as source_name,
                       (select count(*) from route_decision d where d.event_id = e.id) as matched_rules,
                       (select count(*) from delivery dl
                         where dl.event_id = e.id and dl.replay_batch_id is null) as deliveries,
                       (select count(*) from delivery dl
                         where dl.event_id = e.id and dl.replay_batch_id is null
                           and dl.status = 'SUCCEEDED') as succeeded,
                       (select count(*) from delivery dl
                         where dl.event_id = e.id and dl.replay_batch_id is null
                           and dl.status = 'FAILED') as failed,
                       (select count(*) from delivery dl
                         where dl.event_id = e.id and dl.replay_batch_id is null
                           and dl.status in ('PENDING', 'DELIVERING')) as pending
                from accepted_event e
                join event_source s on s.id = e.source_id
                where e.workspace_id = ?
                """);
        List<Object> args = new ArrayList<>();
        args.add(workspaceId);
        if (filter.sourceKey() != null && !filter.sourceKey().isBlank()) {
            sql.append(" and s.source_key = ?");
            args.add(filter.sourceKey());
        }
        if (filter.eventType() != null && !filter.eventType().isBlank()
                && !"*".equals(filter.eventType())) {
            sql.append(" and e.event_type like ?");
            args.add(toLike(filter.eventType()));
        }
        if (filter.status() != null && !filter.status().isBlank()) {
            sql.append(" and e.status = ?");
            args.add(filter.status().toUpperCase(java.util.Locale.ROOT));
        }
        if (filter.before() != null) {
            sql.append(" and e.received_at < ?");
            args.add(Timestamp.from(filter.before()));
        }
        sql.append(" order by e.received_at desc, e.id desc limit ?");
        args.add(filter.limit());
        return jdbc.query(sql.toString(), EVENT_ROW, args.toArray());
    }

    public Optional<EventDetail> detail(UUID eventId, UUID workspaceId) {
        return jdbc.query("""
                        select e.id, e.event_type, e.event_version, e.status, e.received_at,
                               e.occurred_at, e.correlation_id, e.payload_bytes, e.payload_digest,
                               e.raw_payload::text as raw_payload,
                               s.source_key, s.name as source_name, s.adapter
                        from accepted_event e
                        join event_source s on s.id = e.source_id
                        where e.id = ? and e.workspace_id = ?
                        """,
                (rs, rowNum) -> new EventDetail(
                        rs.getObject("id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("event_version"),
                        rs.getString("status"),
                        rs.getTimestamp("received_at").toInstant(),
                        rs.getTimestamp("occurred_at") == null ? null
                                : rs.getTimestamp("occurred_at").toInstant(),
                        rs.getString("correlation_id"),
                        rs.getInt("payload_bytes"),
                        rs.getString("payload_digest"),
                        rs.getString("raw_payload"),
                        rs.getString("source_key"),
                        rs.getString("source_name"),
                        rs.getString("adapter")),
                eventId, workspaceId).stream().findFirst();
    }

    public List<DecisionRow> decisions(UUID eventId) {
        return jdbc.query("""
                        select d.id, d.rule_id, coalesce(r.name, '(deleted rule)') as rule_name,
                               d.rule_version, t.target_key, d.target_url_snapshot, d.reason,
                               d.decided_at, dl.id as delivery_id, dl.status as delivery_status
                        from route_decision d
                        left join routing_rule r on r.id = d.rule_id
                        join delivery_target t on t.id = d.target_id
                        left join delivery dl
                               on dl.route_decision_id = d.id and dl.replay_batch_id is null
                        where d.event_id = ?
                        order by d.decided_at, t.target_key
                        """,
                (rs, rowNum) -> new DecisionRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("rule_id", UUID.class),
                        rs.getString("rule_name"),
                        rs.getInt("rule_version"),
                        rs.getString("target_key"),
                        rs.getString("target_url_snapshot"),
                        rs.getString("reason"),
                        rs.getTimestamp("decided_at").toInstant(),
                        rs.getObject("delivery_id", UUID.class),
                        rs.getString("delivery_status")),
                eventId);
    }

    /** @return empty when the event has not been routed yet — distinct from "routed to nothing" */
    public Optional<RoutingRunRow> routingRun(UUID eventId) {
        return jdbc.query("""
                        select rules_evaluated, matched_count, routed_at
                        from routing_run where event_id = ?
                        """,
                (rs, rowNum) -> new RoutingRunRow(
                        rs.getInt("rules_evaluated"),
                        rs.getInt("matched_count"),
                        rs.getTimestamp("routed_at").toInstant()),
                eventId).stream().findFirst();
    }

    public Overview overview(UUID workspaceId) {
        return jdbc.queryForObject("""
                        select
                          (select count(*) from accepted_event
                            where workspace_id = ? and received_at > now() - interval '24 hours') as accepted_24h,
                          (select count(*) from accepted_event e
                            where e.workspace_id = ?
                              and e.received_at > now() - interval '24 hours'
                              and exists (select 1 from routing_run r
                                           where r.event_id = e.id and r.matched_count = 0)) as no_route_24h,
                          (select count(*) from delivery
                            where workspace_id = ? and status in ('PENDING', 'DELIVERING')) as pending,
                          (select count(*) from delivery
                            where workspace_id = ? and status = 'FAILED') as failed,
                          (select count(*) from delivery
                            where workspace_id = ? and status = 'SUCCEEDED'
                              and completed_at > now() - interval '24 hours') as succeeded_24h,
                          (select count(*) from delivery
                            where workspace_id = ? and status = 'FAILED'
                              and updated_at > now() - interval '24 hours') as failed_24h,
                          (select coalesce(max(extract(epoch from (now() - next_attempt_at))), 0)
                             from delivery
                            where workspace_id = ? and status in ('PENDING', 'DELIVERING')) as oldest_pending_seconds,
                          (select count(*) from outbox_record where status = 'PENDING') as outbox_pending,
                          (select count(*) from routing_rule where workspace_id = ? and enabled) as rules,
                          (select count(*) from delivery_target where workspace_id = ? and enabled) as targets,
                          (select count(*) from event_source where workspace_id = ? and enabled) as sources
                        """,
                (rs, rowNum) -> {
                    long succeeded = rs.getLong("succeeded_24h");
                    long failed = rs.getLong("failed_24h");
                    long attempted = succeeded + failed;
                    return new Overview(
                            rs.getLong("accepted_24h"),
                            rs.getLong("no_route_24h"),
                            rs.getLong("pending"),
                            rs.getLong("failed"),
                            succeeded,
                            failed,
                            attempted == 0 ? null : (double) succeeded / attempted,
                            (long) rs.getDouble("oldest_pending_seconds"),
                            rs.getLong("outbox_pending"),
                            rs.getInt("rules"),
                            rs.getInt("targets"),
                            rs.getInt("sources"));
                },
                workspaceId, workspaceId, workspaceId, workspaceId, workspaceId,
                workspaceId, workspaceId, workspaceId, workspaceId, workspaceId);
    }

    /** Throws rather than returning empty: callers already checked ownership before calling. */
    public EventDetail requireDetail(UUID eventId, UUID workspaceId) {
        return detail(eventId, workspaceId)
                .orElseThrow(() -> new NotFoundException("event " + eventId + " not found"));
    }

    public List<FailureRow> recentFailures(UUID workspaceId, int limit) {
        return jdbc.query("""
                        select d.id, d.event_id, e.event_type, t.target_key, d.attempts,
                               d.last_status_code, d.last_error, d.updated_at
                        from delivery d
                        join accepted_event e on e.id = d.event_id
                        join delivery_target t on t.id = d.target_id
                        where d.workspace_id = ? and d.status = 'FAILED'
                        order by d.updated_at desc
                        limit ?
                        """,
                (rs, rowNum) -> new FailureRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("event_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("target_key"),
                        rs.getInt("attempts"),
                        (Integer) rs.getObject("last_status_code"),
                        rs.getString("last_error"),
                        rs.getTimestamp("updated_at").toInstant()),
                workspaceId, limit);
    }

    /**
     * Failures grouped by classification over a bounded window.
     *
     * <p>This is the shape a diagnosis and an MCP tool both want: not the individual failures but
     * their distribution. The window is a parameter and the caller clamps it — a query that scans
     * the whole retention period because an agent asked for a year is a query that runs at the wrong
     * time.</p>
     *
     * @param hours how far back to look; already clamped by the caller
     */
    public FailureAggregate failureAggregate(UUID workspaceId, int hours) {
        List<ClassCount> byClass = jdbc.query("""
                        select coalesce(d.last_error, 'UNCLASSIFIED') as error_class,
                               count(*) as failed,
                               coalesce(sum(d.attempts), 0) as attempts
                        from delivery d
                        where d.workspace_id = ? and d.status = 'FAILED'
                          and d.updated_at > now() - (?::int * interval '1 hour')
                        group by 1
                        order by 2 desc
                        limit 20
                        """,
                (rs, rowNum) -> new ClassCount(rs.getString("error_class"), rs.getLong("failed"),
                        rs.getLong("attempts")),
                workspaceId, hours);

        List<StatusCount> byStatus = jdbc.query("""
                        select d.last_status_code as status_code, count(*) as failed
                        from delivery d
                        where d.workspace_id = ? and d.status = 'FAILED'
                          and d.updated_at > now() - (?::int * interval '1 hour')
                        group by 1
                        order by 2 desc
                        limit 20
                        """,
                (rs, rowNum) -> new StatusCount((Integer) rs.getObject("status_code"),
                        rs.getLong("failed")),
                workspaceId, hours);

        long[] totals = jdbc.queryForObject("""
                        select count(*) as failed, count(distinct d.event_id) as events
                        from delivery d
                        where d.workspace_id = ? and d.status = 'FAILED'
                          and d.updated_at > now() - (?::int * interval '1 hour')
                        """,
                (rs, rowNum) -> new long[]{rs.getLong("failed"), rs.getLong("events")},
                workspaceId, hours);

        return new FailureAggregate(hours, totals == null ? 0 : totals[0],
                totals == null ? 0 : totals[1], byClass, byStatus);
    }

    private static String toLike(String pattern) {
        String escaped = pattern.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return escaped.replace('*', '%');
    }

    public record EventRow(
            UUID id,
            String eventType,
            String status,
            Instant receivedAt,
            Instant occurredAt,
            String correlationId,
            int payloadBytes,
            String sourceKey,
            String sourceName,
            int matchedRules,
            int deliveries,
            int succeeded,
            int failed,
            int pending) {
    }

    public record EventDetail(
            UUID id,
            String eventType,
            String eventVersion,
            String status,
            Instant receivedAt,
            Instant occurredAt,
            String correlationId,
            int payloadBytes,
            String payloadDigest,
            String rawPayload,
            String sourceKey,
            String sourceName,
            String adapter) {
    }

    public record DecisionRow(
            UUID id,
            UUID ruleId,
            String ruleName,
            int ruleVersion,
            String targetKey,
            String targetUrl,
            String reason,
            Instant decidedAt,
            UUID deliveryId,
            String deliveryStatus) {
    }

    public record RoutingRunRow(int rulesEvaluated, int matchedCount, Instant routedAt) {
    }

    public record FailureRow(
            UUID deliveryId,
            UUID eventId,
            String eventType,
            String targetKey,
            int attempts,
            Integer lastStatusCode,
            String lastError,
            Instant updatedAt) {
    }

    /** @param nextBefore cursor for the next page, null when the page was not full */
    public record Page(List<EventRow> events, Instant nextBefore) {
    }

    public record FailureAggregate(
            int windowHours,
            long failedDeliveries,
            long affectedEvents,
            List<ClassCount> byErrorClass,
            List<StatusCount> byStatusCode) {
    }

    /** @param errorClass the classifier's verdict, or UNCLASSIFIED when none was recorded */
    public record ClassCount(String errorClass, long failed, long attempts) {
    }

    /** @param statusCode null groups the attempts that never got an HTTP status */
    public record StatusCount(Integer statusCode, long failed) {
    }

    public record Overview(
            long accepted24h,
            long noRoute24h,
            long pendingDeliveries,
            long failedDeliveries,
            long succeeded24h,
            long failed24h,
            Double successRate24h,
            long oldestPendingSeconds,
            long outboxPending,
            int rules,
            int targets,
            int sources) {
    }
}
