package com.eventflow.diagnosis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Strict parsing of the model's reply.
 *
 * <p>Every rejection here is a run that ends in FAILED with the reason recorded, rather than a
 * half-understood answer rendered as if it were a report. This is the single place where "the model
 * said something we did not ask for" becomes a first-class outcome.</p>
 */
@Component
public class ModelOutputParser {

    static final int MAX_FINDINGS = 20;
    static final int MAX_TEXT = 2000;
    static final int MAX_EVIDENCE_PER_FINDING = 10;

    private final ObjectMapper json = com.eventflow.common.Jsons.mapper();

    /**
     * @param maxChars ceiling on the raw text; a longer reply is a protocol violation, not something
     *                 to slice up and hope for the best
     * @throws ModelOutputException when the reply is not the agreed JSON
     */
    public ModelTurn parse(String text, int maxChars) {
        if (text == null || text.isBlank()) {
            throw new ModelOutputException("empty model reply");
        }
        if (text.length() > maxChars) {
            throw new ModelOutputException("model reply is " + text.length()
                    + " chars, over the " + maxChars + " char ceiling");
        }
        JsonNode root = read(stripFences(text.trim()));
        if (!root.isObject()) {
            throw new ModelOutputException("model reply is not a JSON object");
        }
        String action = text(root, "action");
        return switch (action) {
            case "tool" -> parseToolCall(root);
            case "final" -> parseAnswer(root);
            default -> throw new ModelOutputException("unknown action: " + action);
        };
    }

    private ModelTurn parseToolCall(JsonNode root) {
        String tool = text(root, "tool");
        JsonNode args = root.get("args");
        if (args == null || args.isNull()) {
            args = json.createObjectNode();
        }
        if (!args.isObject()) {
            throw new ModelOutputException("tool args is not an object");
        }
        return new ModelTurn.ToolCall(tool, args);
    }

    private ModelTurn parseAnswer(JsonNode root) {
        JsonNode findings = root.get("findings");
        if (findings == null || !findings.isArray() || findings.isEmpty()) {
            throw new ModelOutputException("final answer without findings");
        }
        if (findings.size() > MAX_FINDINGS) {
            throw new ModelOutputException("final answer has " + findings.size()
                    + " findings, over the limit of " + MAX_FINDINGS);
        }
        List<ModelTurn.RawFinding> parsed = new ArrayList<>(findings.size());
        for (JsonNode node : findings) {
            parsed.add(parseFinding(node));
        }
        return new ModelTurn.Answer(List.copyOf(parsed));
    }

    private ModelTurn.RawFinding parseFinding(JsonNode node) {
        if (!node.isObject()) {
            throw new ModelOutputException("finding is not an object");
        }
        FindingKind kind = FindingKind.parse(text(node, "kind"));
        String sentence = text(node, "text").trim();
        if (sentence.isEmpty()) {
            throw new ModelOutputException("finding has empty text");
        }
        if (sentence.length() > MAX_TEXT) {
            throw new ModelOutputException("finding text is " + sentence.length()
                    + " chars, over the " + MAX_TEXT + " char limit");
        }
        JsonNode evidence = node.get("evidence");
        if (evidence == null || !evidence.isArray() || evidence.isEmpty()) {
            // A sentence with no citation is exactly what this phase exists to prevent, so it is a
            // structural failure and not a finding that gets filtered out later.
            throw new ModelOutputException("finding has no evidence: " + sentence);
        }
        if (evidence.size() > MAX_EVIDENCE_PER_FINDING) {
            throw new ModelOutputException("finding has " + evidence.size() + " citations, over the "
                    + MAX_EVIDENCE_PER_FINDING + " limit");
        }
        List<ModelTurn.RawEvidence> citations = new ArrayList<>(evidence.size());
        for (JsonNode cite : evidence) {
            if (!cite.isObject()) {
                throw new ModelOutputException("evidence is not an object");
            }
            EvidenceKind citeKind = EvidenceKind.parse(text(cite, "kind"));
            String ref = text(cite, "ref").trim();
            if (ref.isEmpty()) {
                throw new ModelOutputException("evidence without a ref");
            }
            JsonNode label = cite.get("label");
            citations.add(new ModelTurn.RawEvidence(citeKind, ref,
                    label == null || label.isNull() ? null : label.asText()));
        }
        return new ModelTurn.RawFinding(kind, sentence, List.copyOf(citations));
    }

    private JsonNode read(String text) {
        try {
            return json.readTree(text);
        } catch (Exception e) {
            throw new ModelOutputException("model reply is not JSON: " + e.getMessage());
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || !value.isTextual()) {
            throw new ModelOutputException("missing string field: " + field);
        }
        return value.asText();
    }

    /**
     * Tolerates a model that wraps its JSON in a markdown fence. That is a formatting habit, not a
     * semantic disagreement, and failing a run over it would be pedantry; anything else is refused.
     */
    private static String stripFences(String text) {
        if (!text.startsWith("```")) {
            return text;
        }
        int firstNewline = text.indexOf('\n');
        if (firstNewline < 0) {
            return text;
        }
        String body = text.substring(firstNewline + 1);
        int closing = body.lastIndexOf("```");
        return closing < 0 ? body : body.substring(0, closing);
    }
}
