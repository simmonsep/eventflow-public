package com.eventflow.delivery;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Retry timing.
 *
 * <p>Exponential with jitter: {@code delay = min(base * 2^(attempt-1), cap)} scaled by a random
 * factor in [0.5, 1.0]. The jitter is what stops a receiver that just came back from being hit by
 * every deferred delivery in the same second.</p>
 *
 * <p>A {@code Retry-After} from the receiver wins when it is longer than the computed delay — the
 * receiver knows its own recovery better than we do — but it is still capped, so a hostile or
 * broken header cannot park a delivery for a day.</p>
 */
public final class Backoff {

    public static final Duration BASE = Duration.ofMillis(500);
    public static final Duration CAP = Duration.ofSeconds(30);

    private Backoff() {
    }

    public static Instant next(Instant now, int attempt, Duration retryAfter) {
        Duration computed = compute(attempt);
        if (retryAfter != null && retryAfter.compareTo(computed) > 0) {
            Duration capped = retryAfter.compareTo(CAP) > 0 ? CAP : retryAfter;
            return now.plus(capped);
        }
        return now.plus(computed);
    }

    static Duration compute(int attempt) {
        int exponent = Math.max(0, Math.min(attempt - 1, 16));
        long millis = BASE.toMillis() * (1L << exponent);
        if (millis > CAP.toMillis()) {
            millis = CAP.toMillis();
        }
        double jitter = 0.5 + ThreadLocalRandom.current().nextDouble() * 0.5;
        return Duration.ofMillis(Math.max(1, (long) (millis * jitter)));
    }
}
