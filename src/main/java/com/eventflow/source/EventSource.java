package com.eventflow.source;

import java.util.UUID;

/**
 * A configured inbound source. {@code signingSecret} is already decrypted: the repository is the
 * only place that touches the ciphertext column.
 */
public record EventSource(
        UUID id,
        UUID workspaceId,
        String key,
        String name,
        SourceAdapter adapter,
        String signingSecret,
        int timestampToleranceSeconds,
        int dedupWindowHours,
        int maxPayloadBytes,
        boolean enabled) {
}
