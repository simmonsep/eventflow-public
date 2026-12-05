package com.eventflow.diagnosis;

/**
 * The lifecycle of one diagnosis.
 *
 * <p>Four outcomes, and the difference between the last two matters to whoever is looking at the
 * screen: {@link #DEGRADED} means the facts were gathered and are trustworthy but the narrative is
 * missing or partial, {@link #FAILED} means the run produced nothing you should read as a report.</p>
 */
public final class DiagnosisStatus {

    public static final String QUEUED = "QUEUED";
    public static final String RUNNING = "RUNNING";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String DEGRADED = "DEGRADED";
    public static final String FAILED = "FAILED";

    private DiagnosisStatus() {
    }

    /** True while the row can still change on its own; the UI polls exactly then. */
    public static boolean inFlight(String status) {
        return QUEUED.equals(status) || RUNNING.equals(status);
    }
}
