package com.eventflow.mcp;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * A per-caller ceiling on MCP traffic.
 *
 * <p>An MCP client is an agent, and an agent in a retry loop is a load generator. The limit is a
 * fixed window per minute per subject, which is coarse on purpose: it needs to be cheap enough to run
 * on every request and obvious enough that a client hitting it can predict when it clears.</p>
 *
 * <p>In memory and per instance. Behind more than one instance each one would allow the full rate,
 * which is fine for a ceiling that exists to stop a runaway loop rather than to meter billing.</p>
 */
@Component
public class CallerRateLimiter {

    private static final int MAX_TRACKED_CALLERS = 10_000;

    private record Window(long minute, AtomicInteger count) {
    }

    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    /**
     * @return true when the call is allowed; false when the caller is over its minute
     */
    public boolean tryAcquire(String subject, int maxPerMinute) {
        long minute = System.currentTimeMillis() / 60_000L;
        if (windows.size() > MAX_TRACKED_CALLERS) {
            // Callers are cheap to forget: the worst outcome is one extra minute of allowance.
            windows.entrySet().removeIf(entry -> entry.getValue().minute() != minute);
        }
        Window window = windows.compute(subject, (key, existing) ->
                existing == null || existing.minute() != minute
                        ? new Window(minute, new AtomicInteger())
                        : existing);
        return window.count().incrementAndGet() <= maxPerMinute;
    }
}
