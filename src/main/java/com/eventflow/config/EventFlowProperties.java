package com.eventflow.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Everything the ingest, routing and delivery paths can be tuned by. Defaults live in
 * application.yml; the record exists so that the values are visible in one place instead of being
 * scattered as {@code @Value} strings.
 *
 * <p>Every nested record is defaulted in the compact constructor: a property file that omits a
 * whole block still yields a usable object, and a missing block never turns into an NPE deep in a
 * worker thread.</p>
 */
@ConfigurationProperties(prefix = "eventflow")
public record EventFlowProperties(
        String topic,
        Security security,
        Ingress ingress,
        Outbox outbox,
        Routing routing,
        Delivery delivery,
        Outbound outbound,
        Ai ai,
        Mcp mcp,
        Demo demo) {

    public EventFlowProperties {
        topic = topic == null || topic.isBlank() ? "eventflow.events.v1" : topic;
        security = security == null
                ? new Security(null, null, Duration.ofHours(12), true, List.of())
                : security;
        ingress = ingress == null ? new Ingress(2000) : ingress;
        outbox = outbox == null
                ? new Outbox(true, Duration.ofMillis(300), 50, Duration.ofSeconds(30),
                        Duration.ofSeconds(10), 10, Duration.ofMillis(500), Duration.ofSeconds(30))
                : outbox;
        routing = routing == null ? new Routing(true, 2) : routing;
        delivery = delivery == null
                ? new Delivery(true, Duration.ofMillis(300), 20, Duration.ofSeconds(30), Duration.ofSeconds(60))
                : delivery;
        outbound = outbound == null
                ? new Outbound(false, false, List.of(), false, 65536, Duration.ofSeconds(3), Duration.ofSeconds(8))
                : outbound;
        demo = demo == null ? new Demo(false, false) : demo;
        ai = ai == null
                ? new Ai(true, true, 2, Duration.ofMillis(500), Duration.ofSeconds(20),
                        Duration.ofMinutes(5), 6, 8000, 5000L, "offline-rule-v1")
                : ai;
        mcp = mcp == null ? new Mcp(true, 120, 168, 2000) : mcp;
    }

    /**
     * @param secretKey   master key for stored webhook secrets; also the fallback material for the
     *                    token signing key when {@code jwtSecret} is unset
     * @param jwtSecret   separate key for bearer tokens, so rotating one does not rotate the other
     * @param requireAuth false only for a throwaway local run; the management API is open then and
     *                    the startup log says so
     * @param users       accounts the login endpoint accepts; when empty, startup fails if
     *                    {@code requireAuth} is true, because an installation nobody can log into
     *                    is a deployment error, not something to paper over with a password in the
     *                    log
     */
    public record Security(
            String secretKey,
            String jwtSecret,
            Duration tokenTtl,
            boolean requireAuth,
            List<ApiUser> users) {

        public Security {
            tokenTtl = tokenTtl == null ? Duration.ofHours(12) : tokenTtl;
            users = users == null ? List.of() : List.copyOf(users);
        }
    }

    /**
     * One workbench account.
     *
     * <p>{@code passwordHash} is the production form. {@code password} exists so a development
     * environment can be configured from a single environment variable without a hashing step; it
     * is hashed in memory at startup and never compared against the raw value after that.</p>
     *
     * @param workspace the workspace slug this account's tokens are scoped to
     */
    public record ApiUser(
            String username,
            String password,
            String passwordHash,
            String role,
            String workspace) {

        public ApiUser {
            role = role == null || role.isBlank() ? "VIEWER" : role.toUpperCase(java.util.Locale.ROOT);
            workspace = workspace == null || workspace.isBlank() ? "demo" : workspace;
        }
    }

    public record Ingress(int maxPendingOutbox) {
    }

    public record Outbox(
            boolean relayEnabled,
            Duration pollInterval,
            int batchSize,
            Duration leaseDuration,
            Duration publishTimeout,
            int maxAttempts,
            Duration backoffBase,
            Duration backoffMax) {
    }

    /** Turning the consumer off leaves messages on the topic; the offset is not committed. */
    public record Routing(boolean consumerEnabled, int concurrency) {
    }

    /**
     * @param leaseDuration   how long a claimed delivery stays owned by one worker before another
     *                        may take it over — a crashed worker must not park a delivery forever
     * @param maxTotalLifetime the wall-clock ceiling for one delivery including all automatic
     *                        retries, so a receiver that is down forever does not retry forever
     */
    public record Delivery(
            boolean workerEnabled,
            Duration pollInterval,
            int batchSize,
            Duration leaseDuration,
            Duration maxTotalLifetime) {
    }

    /**
     * The outbound boundary. Defaults are the safe ones: HTTPS only, no private addresses, no
     * redirects. The development receiver is reachable only by listing it explicitly, which is
     * what makes "the test target is local" a deliberate configuration rather than a hole.
     *
     * @param hostAllowlist exact host names that skip the private-address check; never a CIDR, so
     *                      a DNS answer cannot widen it
     */
    public record Outbound(
            boolean allowInsecureHttp,
            boolean followRedirects,
            List<String> hostAllowlist,
            boolean internalOnly,
            int maxResponseBytes,
            Duration connectTimeout,
            Duration readTimeout) {
    }

    public record Demo(boolean seed, boolean logSecrets) {
    }

    /**
     * The diagnosis budget. Every limit here exists because the alternative is a request that can
     * hold a worker, a database connection or an invoice for an unbounded amount of time.
     *
     * @param timeout        wall-clock ceiling for one run, including every tool round trip; the
     *                       run is marked DEGRADED when it is hit, not left RUNNING
     * @param staleAfter     a RUNNING row older than this is considered abandoned by a dead worker
     *                       and is failed by the reaper, so the queue cannot silently drain into
     *                       nothing
     * @param maxToolCalls   tool round trips one run may make before the model is told to answer
     *                       with what it has
     * @param maxOutputChars ceiling on one model response; a model that ignores it is truncated and
     *                       the run is failed as unparseable rather than parsed halfway
     * @param maxCostMicros  spend ceiling in millionths of a currency unit; the offline model costs
     *                       nothing, but the accounting is real so a paid provider cannot surprise
     *                       anyone
     */
    public record Ai(
            boolean enabled,
            boolean workerEnabled,
            int maxConcurrency,
            Duration pollInterval,
            Duration timeout,
            Duration staleAfter,
            int maxToolCalls,
            int maxOutputChars,
            long maxCostMicros,
            String modelId) {

        public Ai {
            pollInterval = pollInterval == null ? Duration.ofMillis(500) : pollInterval;
            timeout = timeout == null ? Duration.ofSeconds(20) : timeout;
            staleAfter = staleAfter == null ? Duration.ofMinutes(5) : staleAfter;
            maxConcurrency = maxConcurrency < 1 ? 1 : maxConcurrency;
            maxToolCalls = maxToolCalls < 0 ? 0 : maxToolCalls;
            maxOutputChars = maxOutputChars <= 0 ? 8000 : maxOutputChars;
            modelId = modelId == null || modelId.isBlank() ? "offline-rule-v1" : modelId;
        }
    }

    /**
     * The read-only MCP surface.
     *
     * @param maxCallsPerMinute per caller, so one agent cannot turn a dashboard into a load test
     * @param maxWindowHours    the widest time window a tool may ask about; a longer request is
     *                          clamped rather than refused, and the effective window is echoed back
     * @param maxPayloadChars   how much of an event body a tool will return, because the body is
     *                          attacker-authored text
     */
    public record Mcp(boolean enabled, int maxCallsPerMinute, int maxWindowHours, int maxPayloadChars) {

        public Mcp {
            maxCallsPerMinute = maxCallsPerMinute <= 0 ? 120 : maxCallsPerMinute;
            maxWindowHours = maxWindowHours <= 0 ? 168 : maxWindowHours;
            maxPayloadChars = maxPayloadChars <= 0 ? 2000 : maxPayloadChars;
        }
    }
}
