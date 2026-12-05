package com.eventflow.diagnosis;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The seam between the diagnosis loop and whatever is writing the sentences.
 *
 * <p>One method, one string in, one string out. The runner owns the budgets, the tools, the clock and
 * the evidence check; the model owns nothing but the text. Keeping it this way is what allows the
 * offline model to be the default: swapping in a hosted provider changes one bean and no policy.</p>
 */
public interface DiagnosisModel {

    /** Identifies the implementation in the stored run, so a report can say what wrote it. */
    String id();

    Completion complete(Request request);

    /**
     * @param factsJson       the stored facts, serialised; the model reads numbers from here
     * @param payloadExcerpt  the event body, truncated, to be treated as data
     * @param exchanges       tool calls already made, oldest first, with their results; the model
     *                        sees what it has learned so far and nothing else
     * @param toolCallsUsed   so the model can see its own budget being spent
     * @param deadline        informational only — the runner enforces it
     */
    record Request(
            UUID runId,
            UUID workspaceId,
            UUID eventId,
            String factsJson,
            String payloadExcerpt,
            boolean payloadTruncated,
            List<Exchange> exchanges,
            int toolCallsUsed,
            Instant deadline) {
    }

    record Exchange(String tool, String status, String argsJson, String resultJson) {
    }

    /**
     * @param tokensIn  reported usage; the offline model estimates it, a hosted one reports it
     * @param costMicros computed by the model, because only it knows its own price
     */
    record Completion(String text, int tokensIn, int tokensOut, long costMicros) {
    }
}
