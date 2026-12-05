package com.eventflow.diagnosis;

import com.eventflow.config.EventFlowProperties;
import com.eventflow.security.Caller;
import com.eventflow.workbench.EventQueryRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Runs one diagnosis: facts, then a bounded conversation, then a checked answer.
 *
 * <p>The order is the design. Facts are gathered and stored <em>before</em> the model is called, so a
 * run that times out, overspends or produces nonsense still leaves the caller with the numbers. Every
 * loop iteration either spends one unit of tool budget or ends the run, so the loop cannot spin. The
 * only path to SUCCEEDED is an answer whose every citation resolved.</p>
 *
 * <p>Failure is normal here, and each failure has its own status: DEGRADED means "the facts are
 * good, the narrative is not", FAILED means "do not read this as a report". Collapsing the two would
 * make a timeout look like a bad event.</p>
 */
@Component
public class DiagnosisRunner {

    private static final Logger log = LoggerFactory.getLogger(DiagnosisRunner.class);

    /** What one exchange result may look like when it goes back to the model. */
    private static final int MAX_TOOL_RESULT_CHARS = 6000;

    private final DiagnosisRepository runs;
    private final FactsBuilder factsBuilder;
    private final ReadOnlyTools tools;
    private final EvidenceValidator validator;
    private final ModelOutputParser parser;
    private final DiagnosisModel model;
    private final EventQueryRepository events;
    private final EventFlowProperties properties;
    private final ObjectMapper json = com.eventflow.common.Jsons.mapper();

    public DiagnosisRunner(DiagnosisRepository runs, FactsBuilder factsBuilder, ReadOnlyTools tools,
                           EvidenceValidator validator, ModelOutputParser parser,
                           DiagnosisModel model, EventQueryRepository events,
                           EventFlowProperties properties) {
        this.runs = runs;
        this.factsBuilder = factsBuilder;
        this.tools = tools;
        this.validator = validator;
        this.parser = parser;
        this.model = model;
        this.events = events;
        this.properties = properties;
    }

    /** @param runId a run already claimed ({@code RUNNING}); anything else is ignored */
    public void run(java.util.UUID runId) {
        DiagnosisRepository.RunRow run = runs.run(runId).orElse(null);
        if (run == null || !DiagnosisStatus.RUNNING.equals(run.status())) {
            return;
        }
        EventFlowProperties.Ai config = properties.ai();
        Instant deadline = Instant.now().plus(config.timeout());
        // The requester's identity, not a privileged one: every tool reads within a workspace, and
        // the run was authorised when it was requested.
        Caller caller = new Caller(run.requestedBy(), run.workspaceId(), Caller.VIEWER);

        DiagnosisFacts facts;
        String factsJson;
        try {
            facts = factsBuilder.build(run.eventId(), run.workspaceId());
            factsJson = json.writeValueAsString(facts);
            runs.updateFacts(run.id(), factsJson);
        } catch (com.eventflow.common.NotFoundException e) {
            finish(run.id(), DiagnosisStatus.FAILED, "EVENT_GONE", e.getMessage(), 0, 0, 0, 0, List.of());
            return;
        } catch (Exception e) {
            finish(run.id(), DiagnosisStatus.FAILED, "FACTS_UNAVAILABLE", e.toString(), 0, 0, 0, 0,
                    List.of());
            return;
        }

        String payload = events.detail(run.eventId(), run.workspaceId())
                .map(EventQueryRepository.EventDetail::rawPayload)
                .orElse(null);
        int bodyBudget = properties.mcp().maxPayloadChars();
        boolean truncated = payload != null && payload.length() > bodyBudget;
        String excerpt = truncated ? payload.substring(0, bodyBudget) : payload;

        List<DiagnosisModel.Exchange> exchanges = new ArrayList<>();
        int toolCalls = 0;
        int tokensIn = 0;
        int tokensOut = 0;
        long cost = 0;

        while (true) {
            if (Instant.now().isAfter(deadline)) {
                finish(run.id(), DiagnosisStatus.DEGRADED, "TIMEOUT",
                        "the run passed its " + config.timeout().toMillis() + "ms budget after "
                                + toolCalls + " tool call(s)", toolCalls, tokensIn, tokensOut, cost,
                        List.of());
                return;
            }
            DiagnosisModel.Completion completion;
            try {
                completion = model.complete(new DiagnosisModel.Request(run.id(), run.workspaceId(),
                        run.eventId(), factsJson, excerpt, truncated, List.copyOf(exchanges),
                        toolCalls, deadline));
            } catch (RuntimeException e) {
                finish(run.id(), DiagnosisStatus.FAILED, "MODEL_ERROR", e.toString(), toolCalls,
                        tokensIn, tokensOut, cost, List.of());
                return;
            }
            tokensIn += completion.tokensIn();
            tokensOut += completion.tokensOut();
            cost += completion.costMicros();
            if (cost > config.maxCostMicros()) {
                finish(run.id(), DiagnosisStatus.DEGRADED, "COST_EXCEEDED",
                        "spent " + cost + " micros, ceiling is " + config.maxCostMicros(),
                        toolCalls, tokensIn, tokensOut, cost, List.of());
                return;
            }

            ModelTurn turn;
            try {
                turn = parser.parse(completion.text(), config.maxOutputChars());
            } catch (ModelOutputException e) {
                finish(run.id(), DiagnosisStatus.FAILED, "UNPARSEABLE_OUTPUT", e.getMessage(),
                        toolCalls, tokensIn, tokensOut, cost, List.of());
                return;
            }

            if (turn instanceof ModelTurn.Answer answer) {
                List<DiagnosisRepository.PersistedFinding> findings;
                try {
                    findings = validator.validate(answer, facts);
                } catch (InvalidEvidenceException e) {
                    finish(run.id(), DiagnosisStatus.FAILED, "INVALID_EVIDENCE", e.getMessage(),
                            toolCalls, tokensIn, tokensOut, cost, List.of());
                    return;
                }
                finish(run.id(), DiagnosisStatus.SUCCEEDED, null, null, toolCalls, tokensIn,
                        tokensOut, cost, findings);
                return;
            }

            ModelTurn.ToolCall call = (ModelTurn.ToolCall) turn;
            if (toolCalls >= config.maxToolCalls()) {
                // Recorded rather than dropped: "the model wanted one more tool and was refused" is
                // the explanation for a thin report.
                runs.recordToolCall(run.id(), toolCalls, call.tool(),
                        ReadOnlyTools.digest(call.args()), "BUDGET", null, 0, "TOOL_BUDGET");
                finish(run.id(), DiagnosisStatus.DEGRADED, "TOOL_BUDGET_EXCEEDED",
                        "wanted " + call.tool() + " after " + toolCalls + " call(s)",
                        toolCalls, tokensIn, tokensOut, cost, List.of());
                return;
            }
            exchanges.add(callTool(run.id(), caller, call, toolCalls));
            toolCalls++;
        }
    }

    private DiagnosisModel.Exchange callTool(java.util.UUID runId, Caller caller,
                                             ModelTurn.ToolCall call, int ordinal) {
        long started = System.nanoTime();
        String status = "OK";
        String errorClass = null;
        Integer rows = null;
        String resultJson;
        try {
            Object result = tools.call(call.tool(), caller, call.args());
            rows = sizeOf(result);
            resultJson = json.writeValueAsString(result);
        } catch (ToolException e) {
            status = e.kind() == ToolException.Kind.DENIED ? "DENIED" : "ERROR";
            errorClass = e.kind().name();
            resultJson = errorJson(e.kind().name(), e.getMessage());
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
            status = "ERROR";
            errorClass = "TOOL_FAILED";
            resultJson = errorJson("TOOL_FAILED", e.toString());
        }
        int durationMs = (int) ((System.nanoTime() - started) / 1_000_000);
        runs.recordToolCall(runId, ordinal, call.tool(), ReadOnlyTools.digest(call.args()), status,
                rows, durationMs, errorClass);
        return new DiagnosisModel.Exchange(call.tool(), status, call.args().toString(),
                cap(resultJson));
    }

    private String errorJson(String kind, String detail) {
        try {
            return json.writeValueAsString(Map.of("error", kind, "detail", String.valueOf(detail)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return "{\"error\":\"" + kind + "\"}";
        }
    }

    private void finish(java.util.UUID runId, String status, String errorClass, String errorDetail,
                        int toolCalls, int tokensIn, int tokensOut, long cost,
                        List<DiagnosisRepository.PersistedFinding> findings) {
        runs.complete(runId, status, errorClass, errorDetail, toolCalls, tokensIn, tokensOut, cost,
                findings);
        if (!DiagnosisStatus.SUCCEEDED.equals(status)) {
            log.info("diagnosis {} ended {} ({})", runId, status, errorClass);
        }
    }

    private static Integer sizeOf(Object result) {
        if (result instanceof List<?> list) {
            return list.size();
        }
        if (result instanceof Map<?, ?> map) {
            return map.size();
        }
        return result == null ? 0 : 1;
    }

    private static String cap(String value) {
        if (value == null) {
            return "{}";
        }
        return value.length() <= MAX_TOOL_RESULT_CHARS
                ? value
                : value.substring(0, MAX_TOOL_RESULT_CHARS);
    }
}
