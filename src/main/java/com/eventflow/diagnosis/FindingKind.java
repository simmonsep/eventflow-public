package com.eventflow.diagnosis;

/**
 * What a sentence in the report is.
 *
 * <p>The distinction is not decoration. A reader has to know which sentences are observations the
 * server can prove, which are the model's reading of those observations, and which are advice. A
 * report that mixes them is a report that has to be re-verified by hand, which defeats the purpose
 * of writing it down.</p>
 */
public enum FindingKind {

    /** Directly supported by a stored row. Rendered first, and never phrased as a conclusion. */
    FACT,

    /** A reading of the facts that the facts do not force. Explicitly allowed to be wrong. */
    INFERENCE,

    /** Something the reader could do next. Carries no claim about the past. */
    RECOMMENDATION;

    public static FindingKind parse(String raw) {
        if (raw == null) {
            throw new ModelOutputException("finding without a kind");
        }
        try {
            return valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            // Rejecting an unknown kind is deliberate: guessing would let a model introduce a
            // fourth category that the UI silently renders as a fact.
            throw new ModelOutputException("unknown finding kind: " + raw);
        }
    }
}
