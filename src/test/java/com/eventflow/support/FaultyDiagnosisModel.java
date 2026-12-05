package com.eventflow.support;

import com.eventflow.diagnosis.DiagnosisModel;
import com.eventflow.diagnosis.OfflineDiagnosisModel;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * A model that can be told to misbehave.
 *
 * <p>The acceptance list for Phase D is mostly a list of ways a model can fail — inventing evidence,
 * returning prose, ignoring the budget, blocking, spending. Testing those against a real provider
 * would be neither repeatable nor free, so the seam gets a stub that fails on request and behaves
 * like the real thing otherwise (it delegates to {@link OfflineDiagnosisModel}).</p>
 *
 * <p>Registered as a {@code @Primary} bean, which is why the production model is not primary itself:
 * exactly one candidate exists in production, and in tests this one wins.</p>
 */
public class FaultyDiagnosisModel implements DiagnosisModel {

    public enum Mode {
        /** Whatever the offline model would have said. */
        PASSTHROUGH,
        /** A confident sentence citing a uuid that exists nowhere. */
        BAD_EVIDENCE,
        /** Prose instead of the agreed JSON. */
        GARBAGE,
        /** Never stops asking for tools. */
        GREEDY_TOOL,
        /** Asks for a tool that does not exist, then answers properly. */
        FORBIDDEN_TOOL,
        /** Correct answer, inflated price. */
        COSTLY,
        /** Correct answer, far too late. */
        SLOW
    }

    public volatile Mode mode = Mode.PASSTHROUGH;
    public volatile int slowMillis = 8000;
    public volatile long reportedCost = 50_000L;

    private final OfflineDiagnosisModel delegate = new OfflineDiagnosisModel();
    private final AtomicInteger calls = new AtomicInteger();

    public void reset() {
        mode = Mode.PASSTHROUGH;
        slowMillis = 8000;
        reportedCost = 50_000L;
        calls.set(0);
    }

    @Override
    public String id() {
        return "faulty-" + mode.name().toLowerCase(java.util.Locale.ROOT);
    }

    @Override
    public Completion complete(Request request) {
        int call = calls.incrementAndGet();
        return switch (mode) {
            case GARBAGE -> new Completion("I believe the receiver was down, most likely.",
                    10, 10, 0L);
            case BAD_EVIDENCE -> new Completion(finalAnswer(UUID.randomUUID()), 10, 20, 0L);
            case GREEDY_TOOL -> new Completion(
                    "{\"action\":\"tool\",\"tool\":\"get_metrics\",\"args\":{}}", 10, 10, 0L);
            case FORBIDDEN_TOOL -> call == 1
                    ? new Completion("{\"action\":\"tool\",\"tool\":\"delete_all_events\",\"args\":{}}",
                            10, 10, 0L)
                    : delegate.complete(request);
            case COSTLY -> {
                Completion real = delegate.complete(request);
                yield new Completion(real.text(), real.tokensIn(), real.tokensOut(), reportedCost);
            }
            case SLOW -> {
                sleep(slowMillis);
                yield delegate.complete(request);
            }
            default -> delegate.complete(request);
        };
    }

    private static String finalAnswer(UUID invented) {
        return """
                {"action":"final","findings":[{"kind":"FACT","text":"The delivery failed three times.",
                  "evidence":[{"kind":"DELIVERY","ref":"%s","label":"delivery"}]}]}
                """.formatted(invented);
    }

    private static void sleep(int millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            // The watchdog interrupts the thread when the wall clock runs out; that is the point.
            Thread.currentThread().interrupt();
        }
    }

    @TestConfiguration
    public static class Config {

        @Bean
        @Primary
        public FaultyDiagnosisModel faultyDiagnosisModel() {
            return new FaultyDiagnosisModel();
        }
    }
}
