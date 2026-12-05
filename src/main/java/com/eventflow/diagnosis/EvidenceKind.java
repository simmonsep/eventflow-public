package com.eventflow.diagnosis;

/**
 * What a citation points at.
 *
 * <p>Every kind except {@link #METRIC} names a row that the workbench can open, so "click the
 * evidence" is a real gesture rather than a footnote. {@link #METRIC} names a key inside the stored
 * facts, because an aggregate has no row of its own — the number is recomputed and compared when the
 * citation is validated.</p>
 */
public enum EvidenceKind {

    EVENT,
    ROUTING_RUN,
    DECISION,
    DELIVERY,
    ATTEMPT,
    METRIC;

    public static EvidenceKind parse(String raw) {
        if (raw == null) {
            throw new ModelOutputException("evidence without a kind");
        }
        try {
            return valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ModelOutputException("unknown evidence kind: " + raw);
        }
    }
}
