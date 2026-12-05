package com.eventflow.ingress;

import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpHeaders;

/** Header names of both supported dialects, plus the lookup helpers the verifiers share. */
public final class IngressHeaders {

    // EventFlow's own dialect.
    public static final String SIGNATURE = "X-EventFlow-Signature";
    public static final String IDEMPOTENCY_KEY = "X-EventFlow-Idempotency-Key";
    public static final String EVENT_TYPE = "X-EventFlow-Event-Type";
    public static final String EVENT_VERSION = "X-EventFlow-Event-Version";
    public static final String OCCURRED_AT = "X-EventFlow-Occurred-At";
    public static final String CORRELATION_ID = "X-EventFlow-Correlation-Id";

    // GitHub dialect.
    public static final String GITHUB_SIGNATURE = "X-Hub-Signature-256";
    public static final String GITHUB_DELIVERY = "X-GitHub-Delivery";
    public static final String GITHUB_EVENT = "X-GitHub-Event";

    private IngressHeaders() {
    }

    public static Optional<String> first(HttpHeaders headers, String name) {
        List<String> values = headers.get(name);
        if (values == null || values.isEmpty()) {
            return Optional.empty();
        }
        String value = values.get(0);
        return value == null || value.isBlank() ? Optional.empty() : Optional.of(value.trim());
    }

    /** Trims to the column width so a hostile header cannot blow up the insert. */
    public static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
