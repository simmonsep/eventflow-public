package com.eventflow.delivery;

import java.util.UUID;

/**
 * A delivery target as the worker needs it: the URL to call, the secret to sign with, and the
 * limits that keep one slow receiver from starving the rest.
 *
 * <p>{@code signingSecret} is the decrypted value. It is deliberately kept out of {@code toString}
 * so a stray log line cannot leak it.</p>
 */
public record DeliveryTarget(
        UUID id,
        UUID workspaceId,
        String targetKey,
        String name,
        String kind,
        String url,
        String signingSecret,
        String authHeaderName,
        String authHeaderValue,
        String bodyMode,
        boolean enabled,
        int maxConcurrency,
        int timeoutMs,
        int maxAttempts) {

    /** True when this target authenticates to its receiver, rather than only signing for it. */
    public boolean hasAuthHeader() {
        return authHeaderName != null && authHeaderValue != null;
    }

    /** True when the receiver wants the payload itself, not EventFlow's envelope around it. */
    public boolean sendsRawPayload() {
        return "PAYLOAD".equals(bodyMode);
    }

    @Override
    public String toString() {
        return "DeliveryTarget[" + targetKey + " " + kind + " " + url + " enabled=" + enabled + "]";
    }
}
