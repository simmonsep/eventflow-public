package com.eventflow.source;

/** Which protocol a source speaks. The adapter decides the signature header and the idempotency key. */
public enum SourceAdapter {
    /** EventFlow's own scheme: timestamped HMAC over {@code <t>.<body>}. */
    GENERIC,
    /** GitHub: {@code X-Hub-Signature-256} over the raw body, delivery id as idempotency key. */
    GITHUB
}
