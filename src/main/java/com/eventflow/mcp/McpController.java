package com.eventflow.mcp;

import com.eventflow.config.EventFlowProperties;
import com.eventflow.diagnosis.ReadOnlyTools;
import com.eventflow.diagnosis.ToolException;
import com.eventflow.security.Caller;
import com.eventflow.security.CallerContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * MCP over Streamable HTTP, JSON responses only.
 *
 * <p>The protocol is implemented directly rather than through a framework because the surface is
 * four methods. It also keeps the authorisation story in one place: the bearer token is verified by
 * the same filter as the REST API, the workspace comes from that token, and every tool the model can
 * reach here is the same read-only registry the diagnosis loop uses. There is no write tool to
 * disable, because none was written.</p>
 *
 * <p>No session state and no server-initiated stream, so {@code GET} answers 405 as the specification
 * allows. An agent that wants to poll can call a tool again.</p>
 */
@RestController
public class McpController {

    /** The revision this server implements; echoed on initialize, not negotiated downward. */
    static final String PROTOCOL_VERSION = "2025-06-18";

    private final ReadOnlyTools tools;
    private final CallerRateLimiter limiter;
    private final ObjectMapper json = com.eventflow.common.Jsons.mapper();
    private final boolean enabled;
    private final int maxCallsPerMinute;

    public McpController(ReadOnlyTools tools, CallerRateLimiter limiter,
                         EventFlowProperties properties) {
        this.tools = tools;
        this.limiter = limiter;
        this.enabled = properties.mcp().enabled();
        this.maxCallsPerMinute = properties.mcp().maxCallsPerMinute();
    }

    @PostMapping(path = "/mcp", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> handle(@RequestBody(required = false) String raw) {
        if (!enabled) {
            return fail(HttpStatus.SERVICE_UNAVAILABLE, error(null, -32000, "MCP is disabled on this instance"));
        }
        Caller caller = CallerContext.require();
        // Taken as text and parsed here on purpose: the MVC converter is Jackson 3 and cannot
        // deserialise into this project's Jackson 2 tree, and JSON-RPC has its own answer for a
        // body that is not JSON at all.
        JsonNode body;
        try {
            body = raw == null || raw.isBlank() ? null : json.readTree(raw);
        } catch (Exception e) {
            return fail(HttpStatus.BAD_REQUEST, error(null, -32700, "parse error"));
        }
        if (body == null || !body.isObject()) {
            return fail(HttpStatus.BAD_REQUEST, error(null, -32600, "expected a JSON-RPC object"));
        }
        if (!limiter.tryAcquire(caller.subject(), maxCallsPerMinute)) {
            // 429 rather than a JSON-RPC error: the request never reached the protocol layer, and a
            // client should back off rather than reinterpret a method failure.
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", "60")
                    .body(plain(error(idOf(body), -32005, "rate limit: " + maxCallsPerMinute
                            + " calls per minute for " + caller.subject())));
        }

        JsonNode id = idOf(body);
        String method = body.path("method").asText("");
        if (id == null) {
            // A notification. Nothing to answer, by definition.
            return ResponseEntity.accepted().build();
        }
        return switch (method) {
            case "initialize" -> ok(initialize(id));
            case "ping" -> ok(result(id, json.createObjectNode()));
            case "tools/list" -> ok(listTools(id));
            case "tools/call" -> ok(callTool(id, body.path("params"), caller));
            default -> ok(error(id, -32601, "unknown method: " + method));
        };
    }

    /** No server-initiated stream. The specification permits this answer for a stateless server. */
    @GetMapping("/mcp")
    public ResponseEntity<Object> notStreaming() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .header("Allow", "POST")
                .body(plain(error(null, -32000, "this endpoint answers POST with JSON; it has no event stream")));
    }

    /**
     * Boot 4 serialises responses with Jackson 3, which does not understand a Jackson 2 tree. Every
     * response leaves through here so the envelope is a plain map by the time the converter sees it.
     */
    private static Object plain(ObjectNode node) {
        return com.eventflow.common.Jsons.toPlain(node);
    }

    private static ResponseEntity<Object> ok(ObjectNode node) {
        return ResponseEntity.ok(plain(node));
    }

    private static ResponseEntity<Object> fail(HttpStatus status, ObjectNode node) {
        return ResponseEntity.status(status).body(plain(node));
    }

    private ObjectNode initialize(JsonNode id) {
        ObjectNode result = json.createObjectNode();
        result.put("protocolVersion", PROTOCOL_VERSION);
        ObjectNode capabilities = result.putObject("capabilities");
        capabilities.putObject("tools").put("listChanged", false);
        ObjectNode server = result.putObject("serverInfo");
        server.put("name", "eventflow");
        server.put("version", "0.4.0");
        result.put("instructions",
                "Read-only access to one EventFlow workspace. Every tool reads; replay, retry and "
                        + "configuration are workbench actions and are not exposed here.");
        return result(id, result);
    }

    private ObjectNode listTools(JsonNode id) {
        ObjectNode result = json.createObjectNode();
        ArrayNode array = result.putArray("tools");
        for (ReadOnlyTools.ToolSpec spec : tools.list()) {
            ObjectNode tool = array.addObject();
            tool.put("name", spec.name());
            tool.put("description", spec.description());
            try {
                tool.set("inputSchema", json.readTree(spec.inputSchema()));
            } catch (Exception e) {
                tool.putObject("inputSchema").put("type", "object");
            }
            // Says what the registry already guarantees, so a client can skip a confirmation prompt
            // it would otherwise show for a write.
            tool.putObject("annotations").put("readOnlyHint", true);
        }
        return result(id, result);
    }

    private ObjectNode callTool(JsonNode id, JsonNode params, Caller caller) {
        String name = params.path("name").asText("");
        if (name.isBlank()) {
            return error(id, -32602, "tools/call requires a name");
        }
        JsonNode args = params.get("arguments");
        if (args != null && !args.isNull() && !args.isObject()) {
            return error(id, -32602, "arguments must be an object");
        }
        if (!tools.knows(name)) {
            // A name outside the registry is a protocol-level mistake, not a tool result: there is
            // no such capability to report a failure from.
            return error(id, -32602, "unknown tool: " + name);
        }
        try {
            Object value = tools.call(name, caller, args == null ? json.createObjectNode() : args);
            String text = json.writeValueAsString(value);
            ObjectNode result = json.createObjectNode();
            ArrayNode content = result.putArray("content");
            content.addObject().put("type", "text").put("text", text);
            if (value instanceof JsonNode node) {
                result.set("structuredContent", node);
            } else {
                result.set("structuredContent", json.valueToTree(value));
            }
            result.put("isError", false);
            return result(id, result);
        } catch (ToolException e) {
            // NOT_FOUND covers "another workspace's resource", which must look exactly like "no such
            // resource" — hence the message the exception already carries and nothing more.
            return toolError(id, e.getMessage());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return error(id, -32603, "could not serialise the tool result");
        } catch (RuntimeException e) {
            // Never the stack trace: an internal message can name a table or a host.
            return toolError(id, "tool failed");
        }
    }

    private ObjectNode toolError(JsonNode id, String message) {
        ObjectNode result = json.createObjectNode();
        ArrayNode content = result.putArray("content");
        content.addObject().put("type", "text").put("text", message);
        result.put("isError", true);
        return result(id, result);
    }

    private ObjectNode result(JsonNode id, JsonNode result) {
        ObjectNode envelope = json.createObjectNode();
        envelope.put("jsonrpc", "2.0");
        envelope.set("id", id == null ? json.nullNode() : id);
        envelope.set("result", result);
        return envelope;
    }

    private ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode envelope = json.createObjectNode();
        envelope.put("jsonrpc", "2.0");
        envelope.set("id", id == null ? json.nullNode() : id);
        ObjectNode error = envelope.putObject("error");
        error.put("code", code);
        error.put("message", message);
        return envelope;
    }

    private static JsonNode idOf(JsonNode body) {
        JsonNode id = body.get("id");
        return id == null || id.isNull() ? null : id;
    }
}
