package com.eventflow.diagnosis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/**
 * The default model: deterministic, offline, and deliberately unimpressive.
 *
 * <p>It exists so that the interesting parts of this phase — budgets, tool protocol, evidence
 * checking, degradation — can be verified without a network, a key or a bill. It reads the facts the
 * server computed and writes sentences that cite them; it never counts, never guesses an id and
 * <strong>never reads the event body</strong>. That last property is the point: a payload that
 * contains instructions is simply a string this class does not open, so an injection has nothing to
 * act on.</p>
 *
 * <p>Two turns at most: ask for the failure aggregate when something failed, then answer. Anything
 * more elaborate belongs in a real provider, behind the same interface.</p>
 */
@Component
public class OfflineDiagnosisModel implements DiagnosisModel {

    public static final String ID = "offline-rule-v1";

    private final ObjectMapper json = com.eventflow.common.Jsons.mapper();

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Completion complete(Request request) {
        JsonNode facts = read(request.factsJson());
        JsonNode aggregate = facts.path("aggregate");
        int failed = aggregate.path("failed").asInt();
        // "Failed" is the state of a delivery now; failureClasses is the history of attempts. An
        // event whose delivery was retried into success still has a story, so the aggregate is
        // worth one round trip whenever anything actually failed along the way.
        boolean failuresRecorded = failed > 0 || !aggregate.path("failureClasses").isEmpty();

        if (request.exchanges().isEmpty() && failuresRecorded) {
            // One tool round trip, because a report about failures should show that it looked at
            // the aggregate rather than only at the rows it was handed.
            ObjectNode call = json.createObjectNode();
            call.put("action", "tool");
            call.put("tool", "aggregate_failures");
            call.putObject("args").put("windowHours", 24);
            String text = call.toString();
            return new Completion(text, estimate(request.factsJson()), estimate(text), 0L);
        }

        String answer = answer(facts);
        return new Completion(answer, estimate(request.factsJson()), estimate(answer), 0L);
    }

    private String answer(JsonNode facts) {
        ObjectNode root = json.createObjectNode();
        root.put("action", "final");
        ArrayNode findings = root.putArray("findings");

        JsonNode aggregate = facts.path("aggregate");
        JsonNode routing = facts.get("routing");
        JsonNode deliveries = facts.path("deliveries");
        String eventId = facts.path("eventId").asText();

        if (routing == null || routing.isNull()) {
            fact(findings, "The event has been stored but not routed yet, so no delivery exists for it.",
                    evidence("EVENT", eventId, "event"));
            recommendation(findings,
                    "Wait for the relay and the routing consumer to catch up, then run the diagnosis again.",
                    evidence("EVENT", eventId, "event"));
            return root.toString();
        }

        int matched = routing.path("matched").asInt();
        if (matched == 0) {
            fact(findings, "Routing evaluated " + routing.path("rulesEvaluated").asInt()
                            + " rule(s) and matched none, so the event produced no deliveries.",
                    evidence("ROUTING_RUN", eventId, "routing run"));
            recommendation(findings, "Check that an enabled rule matches the event type "
                            + facts.path("eventType").asText() + " in this workspace.",
                    evidence("ROUTING_RUN", eventId, "routing run"));
            return root.toString();
        }

        int total = aggregate.path("deliveries").asInt();
        int succeeded = aggregate.path("succeeded").asInt();
        int pending = aggregate.path("pending").asInt();
        Double rate = aggregate.path("successRate").isNumber() ? aggregate.path("successRate").asDouble() : null;
        fact(findings, succeeded + " of " + total + " deliveries finished successfully"
                        + (rate == null ? "." : " (" + percent(rate) + " of finished deliveries)."),
                new Object[][]{
                        {"METRIC", "success_rate", "24h success rate"},
                        {"METRIC", "deliveries", "delivery count"}});

        for (JsonNode delivery : deliveries) {
            deliveryFinding(findings, delivery);
        }

        inference(findings, aggregate, deliveries);
        recommendationForOutcome(findings, aggregate, deliveries, succeeded, pending);
        return root.toString();
    }

    private void deliveryFinding(ArrayNode findings, JsonNode delivery) {
        String id = delivery.path("id").asText();
        String target = delivery.path("targetKey").asText();
        String state = delivery.path("state").asText();
        int attempts = delivery.path("attempts").asInt();
        int logged = delivery.path("attemptLog").size();
        JsonNode last = logged == 0 ? null : delivery.path("attemptLog").get(logged - 1);

        switch (state) {
            case "SUCCEEDED" -> fact(findings, "Delivery " + shortId(id) + " to " + target
                            + " succeeded after " + attempts + " attempt(s).",
                    withAttempts(new Object[][]{{"DELIVERY", id, "delivery to " + target}}, delivery));
            case "FAILED" -> {
                String status = last == null || last.path("statusCode").isNull()
                        ? "no HTTP status"
                        : "HTTP " + last.path("statusCode").asInt();
                String errorClass = last == null ? "unclassified" : last.path("errorClass").asText("unclassified");
                fact(findings, "Delivery " + shortId(id) + " to " + target + " is FAILED after "
                                + attempts + " attempt(s); the last attempt ended with " + status
                                + " classified " + errorClass + ".",
                        withAttempts(new Object[][]{{"DELIVERY", id, "delivery to " + target}}, delivery));
            }
            default -> fact(findings, "Delivery " + shortId(id) + " to " + target + " is still "
                            + state + " with " + attempts + " attempt(s) recorded so far.",
                    new Object[][]{{"DELIVERY", id, "delivery to " + target}});
        }
    }

    private void inference(ArrayNode findings, JsonNode aggregate, JsonNode deliveries) {
        Map<String, Integer> classes = new LinkedHashMap<>();
        List<String> attemptIds = new ArrayList<>();
        boolean statusSeenEverywhere = true;
        for (JsonNode delivery : deliveries) {
            for (JsonNode attempt : delivery.path("attemptLog")) {
                // SUCCESS is the only outcome that is not a failure; the rest say how it failed.
                if ("SUCCESS".equalsIgnoreCase(attempt.path("outcome").asText())) {
                    continue;
                }
                String errorClass = attempt.path("errorClass").asText("UNCLASSIFIED");
                classes.merge(errorClass, 1, Integer::sum);
                if (attemptIds.size() < 4 && !attempt.path("id").isNull()) {
                    attemptIds.add(attempt.path("id").asText());
                }
                if (attempt.path("statusCode").isNull()) {
                    statusSeenEverywhere = false;
                }
            }
        }
        if (classes.isEmpty()) {
            return;
        }
        Object[][] cites = attemptIds.isEmpty()
                ? new Object[][]{{"METRIC", "failure_classes", "failure classifications"}}
                : attemptIds.stream()
                        .map(id -> new Object[]{"ATTEMPT", id, "attempt"})
                        .toArray(Object[][]::new);

        if (classes.size() == 1) {
            String only = classes.keySet().iterator().next();
            if (statusSeenEverywhere && (only.startsWith("HTTP_4") || only.startsWith("HTTP_5"))) {
                inference(findings, "Every failed attempt was answered with an HTTP status ("
                        + only + "), so the receiver was reachable and rejected the request.", cites);
            } else {
                inference(findings, "No HTTP status was recorded on the failed attempts (" + only
                        + "), which points at connectivity or the receiver being unavailable rather than at the payload.",
                        cites);
            }
        } else {
            inference(findings, "Failures span more than one classification ("
                    + String.join(", ", new TreeSet<>(classes.keySet()))
                    + "), which suggests the receiver's behaviour changed during the window rather than one bad request.",
                    new Object[][]{{"METRIC", "failure_classes", "failure classifications"}});
        }

        if (aggregate.path("pending").asInt() > 0) {
            inference(findings, "Pending deliveries are still inside their retry budget, so the failure count is not final.",
                    new Object[][]{{"METRIC", "pending", "pending deliveries"}});
        }
    }

    private void recommendationForOutcome(ArrayNode findings, JsonNode aggregate, JsonNode deliveries,
                                          int succeeded, int pending) {
        List<String> failedIds = new ArrayList<>();
        List<String> pendingIds = new ArrayList<>();
        for (JsonNode delivery : deliveries) {
            String state = delivery.path("state").asText();
            if ("FAILED".equals(state)) {
                failedIds.add(delivery.path("id").asText());
            } else if (!"SUCCEEDED".equals(state)) {
                pendingIds.add(delivery.path("id").asText());
            }
        }
        if (!failedIds.isEmpty()) {
            recommendation(findings, "Retry the failed delivery from the event page once the receiver is healthy; "
                            + "the delivery id is reused, so a receiver that deduplicates will not process it twice.",
                    failedIds.stream().limit(3)
                            .map(id -> new Object[]{"DELIVERY", id, "delivery to retry"})
                            .toArray(Object[][]::new));
        }
        if (!pendingIds.isEmpty()) {
            recommendation(findings, "Wait for the scheduled attempts instead of retrying now; a manual retry would race the automatic one.",
                    pendingIds.stream().limit(3)
                            .map(id -> new Object[]{"DELIVERY", id, "delivery still in flight"})
                            .toArray(Object[][]::new));
        }
        if (failedIds.isEmpty() && pendingIds.isEmpty() && succeeded > 0) {
            recommendation(findings, "No action needed; the deliveries finished and the timeline holds the per-attempt detail.",
                    new Object[][]{{"METRIC", "success_rate", "24h success rate"}});
        }
    }

    private static Object[][] withAttempts(Object[][] base, JsonNode delivery) {
        List<Object[]> all = new ArrayList<>(List.of(base));
        for (JsonNode attempt : delivery.path("attemptLog")) {
            if (!attempt.path("id").isNull()) {
                all.add(new Object[]{"ATTEMPT", attempt.path("id").asText(), "attempt"});
            }
            if (all.size() >= 4) {
                break;
            }
        }
        return all.toArray(Object[][]::new);
    }

    private void fact(ArrayNode findings, String text, Object[][] cites) {
        finding(findings, "FACT", text, cites);
    }

    private void inference(ArrayNode findings, String text, Object[][] cites) {
        finding(findings, "INFERENCE", text, cites);
    }

    private void recommendation(ArrayNode findings, String text, Object[][] cites) {
        finding(findings, "RECOMMENDATION", text, cites);
    }

    private void finding(ArrayNode findings, String kind, String text, Object[][] cites) {
        ObjectNode finding = findings.addObject();
        finding.put("kind", kind);
        finding.put("text", text);
        ArrayNode evidence = finding.putArray("evidence");
        for (Object[] cite : cites) {
            ObjectNode node = evidence.addObject();
            node.put("kind", (String) cite[0]);
            node.put("ref", (String) cite[1]);
            node.put("label", (String) cite[2]);
        }
    }

    private static Object[][] evidence(String kind, String ref, String label) {
        return new Object[][]{{kind, ref, label}};
    }

    private JsonNode read(String value) {
        try {
            return json.readTree(value);
        } catch (Exception e) {
            throw new ModelOutputException("facts are not JSON: " + e.getMessage());
        }
    }

    private static String percent(double rate) {
        return Math.round(rate * 100) + "%";
    }

    private static String shortId(String id) {
        return id.length() <= 8 ? id : id.substring(0, 8);
    }

    /** Four characters per token is the usual rough ratio; the offline model has no tokeniser. */
    static int estimate(String text) {
        return text == null ? 0 : Math.max(1, text.length() / 4);
    }
}
