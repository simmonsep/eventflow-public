package com.eventflow.ingress;

/** Outcome of a request that was authenticated. A refused request never reaches this enum. */
public enum IngestStatus {
    /** New event and its outbox record are committed. */
    ACCEPTED,
    /** The same idempotency key and the same body were seen before: the original event id is returned. */
    DUPLICATE
}
