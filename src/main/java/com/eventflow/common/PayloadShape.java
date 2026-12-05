package com.eventflow.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The shape of a webhook body, without its values.
 *
 * <p>A body is the sender's data. It is stored byte for byte and stays that way — the delivery
 * worker needs it, the diagnosis prompt needs it — but it is not something a read interface should
 * hand out by default, and "the page folds it" is not a boundary: a folded field is still on the
 * wire, in the browser's memory, in a screenshot of the network tab.</p>
 *
 * <p>So what a reader gets is the shape: one entry per leaf with its path, its type, and for strings
 * its length. No masking rule, because a masking rule is a list of names that has to be right about
 * somebody else's schema, and being wrong once is a leak. There is nothing to be wrong about here.</p>
 */
public final class PayloadShape {

    /** How deep the description goes. Three levels answers "is environment a string or an object?". */
    private static final int MAX_DEPTH = 3;
    /** How many leaves before it says it stopped. A body with 500 fields is described by its first 40. */
    private static final int MAX_FIELDS = 40;
    /** Array elements described before the rest are counted but not named. */
    private static final int MAX_ELEMENTS = 3;

    /**
     * Owned here rather than passed in: this class parses with Jackson 2 while the web layer
     * converts with Jackson 3, and an ObjectMapper parameter would invite the wrong one.
     */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PayloadShape() {
    }

    /**
     * @param raw the stored body, or null
     * @return a map with {@code redacted}, {@code bytes}, {@code digest}, {@code json},
     *     {@code fields}, {@code truncated} and {@code note}
     */
    public static Map<String, Object> of(String raw, int bytes, String digest) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("redacted", true);
        summary.put("bytes", bytes);
        summary.put("digest", digest);
        JsonNode root = null;
        try {
            root = raw == null ? null : MAPPER.readTree(raw);
        } catch (Exception e) {
            // The ingest path only stores JSON, but a row written by hand must not break the reader.
        }
        summary.put("json", root != null);
        List<Map<String, Object>> fields = new ArrayList<>();
        boolean truncated = root != null && describe(root, "", fields, 0);
        summary.put("fields", fields);
        summary.put("truncated", truncated);
        summary.put("note", "Shape only: path, type and string length. Values are not returned.");
        return summary;
    }

    private static boolean describe(JsonNode node, String path, List<Map<String, Object>> out, int depth) {
        if (out.size() >= MAX_FIELDS) {
            return true;
        }
        if (node.isObject()) {
            if (depth >= MAX_DEPTH) {
                return add(out, path, "object");
            }
            boolean cut = false;
            var fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String child = path.isEmpty() ? entry.getKey() : path + "." + entry.getKey();
                cut |= describe(entry.getValue(), child, out, depth + 1);
            }
            return cut || out.size() >= MAX_FIELDS;
        }
        if (node.isArray()) {
            int shown = Math.min(node.size(), MAX_ELEMENTS);
            boolean cut = node.size() > shown;
            for (int i = 0; i < shown; i++) {
                cut |= describe(node.get(i), path + "[" + i + "]", out, depth + 1);
            }
            return cut;
        }
        return add(out, path, leafType(node));
    }

    private static boolean add(List<Map<String, Object>> out, String path, String type) {
        if (out.size() >= MAX_FIELDS) {
            return true;
        }
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("path", path.isEmpty() ? "(root)" : path);
        field.put("type", type);
        out.add(field);
        return out.size() >= MAX_FIELDS;
    }

    /** Type and, for strings only, how long — a length is a shape, not a secret. */
    private static String leafType(JsonNode node) {
        if (node.isTextual()) {
            return "string(" + node.asText().length() + ")";
        }
        if (node.isNumber()) {
            return "number";
        }
        if (node.isBoolean()) {
            return "boolean";
        }
        if (node.isNull()) {
            return "null";
        }
        return "value";
    }
}
