package com.eventflow.diagnosis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Storage for diagnosis runs.
 *
 * <p>Claiming follows the same shape as the outbox and the delivery worker — {@code for update skip
 * locked}, one row at a time — because the failure it prevents is the same: two workers taking the
 * same job and both paying for the same model call.</p>
 *
 * <p>Completion is a single transaction. A run that ended with findings but no status, or a status
 * with only half its findings, would be worse than no run at all: the report is the product here.</p>
 */
@Repository
public class DiagnosisRepository {

    private final JdbcTemplate jdbc;
    private final ObjectMapper json = com.eventflow.common.Jsons.mapper();

    public DiagnosisRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record RunRow(
            UUID id,
            UUID workspaceId,
            UUID eventId,
            String status,
            String requestedBy,
            String modelId,
            String promptVersion,
            int toolCalls,
            int tokensIn,
            int tokensOut,
            long costMicros,
            String errorClass,
            String errorDetail,
            String facts,
            int attempts,
            Instant requestedAt,
            Instant startedAt,
            Instant finishedAt) {
    }

    public record EvidenceRow(String kind, String ref, String label) {
    }

    public record FindingRow(UUID id, int ordinal, String kind, String text, List<EvidenceRow> evidence) {
    }

    public record ToolCallRow(int ordinal, String tool, String status, Integer rows,
                              Integer durationMs, String errorClass) {
    }

    /**
     * @param facts plain maps and lists, not a Jackson tree — the HTTP layer uses Jackson 3 and does
     *              not understand a Jackson 2 {@code JsonNode}
     */
    public record DiagnosisView(RunRow run, Object facts, List<FindingRow> findings,
                                List<ToolCallRow> toolCalls) {
    }

    /** What the runner hands over to be written once the answer is final. */
    public record PersistedFinding(String kind, String text, List<EvidenceRow> evidence) {
    }

    private static final RowMapper<RunRow> RUN_ROW = (rs, rowNum) -> new RunRow(
            rs.getObject("id", UUID.class),
            rs.getObject("workspace_id", UUID.class),
            rs.getObject("event_id", UUID.class),
            rs.getString("status"),
            rs.getString("requested_by"),
            rs.getString("model_id"),
            rs.getString("prompt_version"),
            rs.getInt("tool_calls"),
            rs.getInt("tokens_in"),
            rs.getInt("tokens_out"),
            rs.getLong("cost_micros"),
            rs.getString("error_class"),
            rs.getString("error_detail"),
            rs.getString("facts"),
            rs.getInt("attempts"),
            rs.getTimestamp("requested_at").toInstant(),
            rs.getTimestamp("started_at") == null ? null : rs.getTimestamp("started_at").toInstant(),
            rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toInstant());

    public void insertQueued(UUID id, UUID workspaceId, UUID eventId, String requestedBy,
                             String modelId, String promptVersion) {
        jdbc.update("""
                insert into diagnosis_run (id, workspace_id, event_id, status, requested_by,
                                           model_id, prompt_version)
                values (?, ?, ?, ?, ?, ?, ?)
                """,
                id, workspaceId, eventId, DiagnosisStatus.QUEUED, requestedBy, modelId, promptVersion);
    }

    /**
     * Takes the oldest queued run.
     *
     * @return empty when the queue is empty, which is the normal state
     */
    public Optional<UUID> claimNext() {
        return jdbc.query("""
                        update diagnosis_run r
                        set status = 'RUNNING', started_at = now(), attempts = r.attempts + 1
                        from (select id from diagnosis_run
                               where status = 'QUEUED'
                               order by requested_at
                               limit 1
                               for update skip locked) queued
                        where r.id = queued.id
                        returning r.id
                        """,
                (rs, rowNum) -> rs.getObject("id", UUID.class)).stream().findFirst();
    }

    public void updateFacts(UUID runId, String factsJson) {
        jdbc.update("update diagnosis_run set facts = ?::jsonb where id = ?", factsJson, runId);
    }

    /**
     * Writes the outcome, the findings and their citations together.
     *
     * <p>Only a run still in RUNNING can be finished here. That guard is what stops the watchdog and
     * the runner from both finalising: when the wall clock fires, the watchdog marks the run DEGRADED
     * and interrupts the model thread — but an interrupted thread still returns, and without this
     * condition a run that had been written off would come back and overwrite itself with
     * SUCCEEDED a few seconds later.</p>
     *
     * @param status one of {@link DiagnosisStatus}; a FAILED or DEGRADED run is expected to pass an
     *               empty finding list, and a SUCCEEDED run is expected not to
     * @return false when the run had already been finalised, in which case nothing was written
     */
    @Transactional
    public boolean complete(UUID runId, String status, String errorClass, String errorDetail,
                            int toolCalls, int tokensIn, int tokensOut, long costMicros,
                            List<PersistedFinding> findings) {
        int updated = jdbc.update("""
                update diagnosis_run
                set status = ?, error_class = ?, error_detail = ?, tool_calls = ?, tokens_in = ?,
                    tokens_out = ?, cost_micros = ?, finished_at = now()
                where id = ? and status = 'RUNNING'
                """,
                status, truncate(errorClass, 120), truncate(errorDetail, 1000), toolCalls, tokensIn,
                tokensOut, costMicros, runId);
        if (updated == 0) {
            return false;
        }
        int ordinal = 0;
        for (PersistedFinding finding : findings) {
            UUID findingId = UUID.randomUUID();
            jdbc.update("""
                    insert into diagnosis_finding (id, run_id, ordinal, kind, text)
                    values (?, ?, ?, ?, ?)
                    """, findingId, runId, ordinal++, finding.kind(), finding.text());
            for (EvidenceRow evidence : finding.evidence()) {
                jdbc.update("""
                        insert into diagnosis_evidence (id, run_id, finding_id, kind, ref, label)
                        values (?, ?, ?, ?, ?, ?)
                        on conflict (finding_id, kind, ref) do nothing
                        """, UUID.randomUUID(), runId, findingId, evidence.kind(), evidence.ref(),
                        truncate(evidence.label(), 200));
            }
        }
        return true;
    }

    public void recordToolCall(UUID runId, int ordinal, String tool, String argsDigest,
                               String status, Integer rows, Integer durationMs, String errorClass) {
        jdbc.update("""
                insert into diagnosis_tool_call (id, run_id, ordinal, tool, args_digest, status,
                                                 rows, duration_ms, error_class)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), runId, ordinal, tool, argsDigest, status, rows, durationMs,
                truncate(errorClass, 120));
    }

    public List<RunRow> listByEvent(UUID eventId, UUID workspaceId) {
        return jdbc.query("""
                        select * from diagnosis_run
                        where event_id = ? and workspace_id = ?
                        order by requested_at desc
                        limit 20
                        """, RUN_ROW, eventId, workspaceId);
    }

    /**
     * The run already queued or running for this event, if any.
     *
     * <p>Two clicks on "diagnose" should cost one model call, and a queued run is already the
     * answer to the second click.</p>
     */
    public Optional<RunRow> inFlight(UUID eventId, UUID workspaceId) {
        return jdbc.query("""
                        select * from diagnosis_run
                        where event_id = ? and workspace_id = ? and status in ('QUEUED', 'RUNNING')
                        order by requested_at desc
                        limit 1
                        """, RUN_ROW, eventId, workspaceId).stream().findFirst();
    }

    public Optional<RunRow> run(UUID runId) {
        return jdbc.query("select * from diagnosis_run where id = ?", RUN_ROW, runId)
                .stream().findFirst();
    }

    /** @return empty when the run belongs to another workspace — the caller then answers 404 */
    public Optional<DiagnosisView> view(UUID runId, UUID workspaceId) {
        Optional<RunRow> row = jdbc.query("select * from diagnosis_run where id = ? and workspace_id = ?",
                RUN_ROW, runId, workspaceId).stream().findFirst();
        return row.map(run -> new DiagnosisView(run, parseFacts(run.facts()), findings(runId),
                toolCalls(runId)));
    }

    public List<FindingRow> findings(UUID runId) {
        Map<UUID, List<EvidenceRow>> evidence = new LinkedHashMap<>();
        jdbc.query("""
                        select finding_id, kind, ref, label from diagnosis_evidence
                        where run_id = ? order by kind, ref
                        """,
                (rs) -> {
                    evidence.computeIfAbsent(rs.getObject("finding_id", UUID.class),
                            id -> new ArrayList<>())
                            .add(new EvidenceRow(rs.getString("kind"), rs.getString("ref"),
                                    rs.getString("label")));
                }, runId);
        return jdbc.query("""
                        select id, ordinal, kind, text from diagnosis_finding
                        where run_id = ? order by ordinal
                        """,
                (rs, rowNum) -> new FindingRow(
                        rs.getObject("id", UUID.class),
                        rs.getInt("ordinal"),
                        rs.getString("kind"),
                        rs.getString("text"),
                        evidence.getOrDefault(rs.getObject("id", UUID.class), List.of())),
                runId);
    }

    public List<ToolCallRow> toolCalls(UUID runId) {
        return jdbc.query("""
                        select ordinal, tool, status, rows, duration_ms, error_class
                        from diagnosis_tool_call where run_id = ? order by ordinal
                        """,
                (rs, rowNum) -> new ToolCallRow(
                        rs.getInt("ordinal"),
                        rs.getString("tool"),
                        rs.getString("status"),
                        (Integer) rs.getObject("rows"),
                        (Integer) rs.getObject("duration_ms"),
                        rs.getString("error_class")),
                runId);
    }

    /**
     * Writes a terminal status only if the run is still RUNNING.
     *
     * <p>Used by the watchdog: a run that hit its wall clock is marked DEGRADED, but a run that
     * finished on its own a millisecond earlier must not be overwritten by the timeout path.</p>
     *
     * @return false when the run had already finished
     */
    public boolean finishIfRunning(UUID runId, String status, String errorClass, String errorDetail,
                                   int toolCalls) {
        return jdbc.update("""
                update diagnosis_run
                set status = ?, finished_at = now(), error_class = ?, error_detail = ?,
                    tool_calls = greatest(tool_calls, ?)
                where id = ? and status = 'RUNNING'
                """, status, truncate(errorClass, 120), truncate(errorDetail, 1000), toolCalls, runId) > 0;
    }

    /**
     * Fails runs whose worker disappeared.
     *
     * @return how many were reaped; logged by the caller because a non-zero number means something
     *         crashed, which is worth noticing even when the queue recovers on its own
     */
    public int reapStale(Instant olderThan) {
        return jdbc.update("""
                update diagnosis_run
                set status = 'FAILED', finished_at = now(), error_class = 'STALE',
                    error_detail = 'the worker did not finish this run within the stale window'
                where status = 'RUNNING' and started_at < ?
                """, Timestamp.from(olderThan));
    }

    private Object parseFacts(String facts) {
        if (facts == null || facts.isBlank()) {
            return java.util.Map.of();
        }
        try {
            return com.eventflow.common.Jsons.toPlain(json.readTree(facts));
        } catch (Exception e) {
            return java.util.Map.of();
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** Only for tests and diagnostics; the API never deletes a run. */
    public int countByEvent(UUID eventId) {
        Integer count = jdbc.queryForObject("select count(*) from diagnosis_run where event_id = ?",
                Integer.class, eventId);
        return count == null ? 0 : count;
    }

    /** @return the seconds a run has been in flight, for the timeout watchdog in the worker */
    public Duration ageOf(UUID runId) {
        RunRow row = run(runId).orElseThrow();
        Instant from = row.startedAt() == null ? row.requestedAt() : row.startedAt();
        return Duration.between(from, Instant.now());
    }
}
