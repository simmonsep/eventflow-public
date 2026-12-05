package com.eventflow.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A receiver the tests own completely: it decides what status to return, how long to take, and it
 * records every request it saw.
 *
 * <p>This is the "isolated receiver" the brief asks for. It is a real HTTP server on loopback, not a
 * mock of one, so the delivery path exercises the same client code it will use in production —
 * including redirects being refused and the response body being drained.</p>
 */
public final class InboundReceiver implements AutoCloseable {

    /** One request as the receiver saw it. */
    public record Received(
            String deliveryId,
            String eventId,
            String attempt,
            String signature,
            String timestamp,
            String body,
            Map<String, String> headers,
            Instant receivedAt) {

        /** HTTP header names are case-insensitive; the map is keyed lower-case to match. */
        public String header(String name) {
            return headers.get(name.toLowerCase(java.util.Locale.ROOT));
        }
    }

    private final HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final Map<String, AtomicInteger> perDelivery = new ConcurrentHashMap<>();
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger delayMillis = new AtomicInteger(0);
    private final Map<String, String> extraHeaders = new ConcurrentHashMap<>();

    public InboundReceiver() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", this::handle);
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
    }

    public void respondWith(int statusCode) {
        status.set(statusCode);
        extraHeaders.clear();
    }

    public void respondWith(int statusCode, String headerName, String headerValue) {
        status.set(statusCode);
        extraHeaders.put(headerName, headerValue);
    }

    public void delay(int millis) {
        delayMillis.set(millis);
    }

    public List<Received> requests() {
        return List.copyOf(received);
    }

    public int countFor(String deliveryId) {
        AtomicInteger counter = perDelivery.get(deliveryId);
        return counter == null ? 0 : counter.get();
    }

    public int totalRequests() {
        return received.size();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body;
        try (InputStream in = exchange.getRequestBody()) {
            body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String deliveryId = header(exchange, "X-EventFlow-Delivery-Id");
        Map<String, String> headers = new java.util.TreeMap<>();
        exchange.getRequestHeaders().forEach((name, values) -> {
            if (values != null && !values.isEmpty()) {
                headers.put(name.toLowerCase(java.util.Locale.ROOT), values.get(0));
            }
        });
        received.add(new Received(
                deliveryId,
                header(exchange, "X-EventFlow-Event-Id"),
                header(exchange, "X-EventFlow-Attempt"),
                header(exchange, "X-EventFlow-Signature"),
                header(exchange, "X-EventFlow-Timestamp"),
                body,
                Map.copyOf(headers),
                Instant.now()));
        if (deliveryId != null) {
            perDelivery.computeIfAbsent(deliveryId, key -> new AtomicInteger()).incrementAndGet();
        }
        int delay = delayMillis.get();
        if (delay > 0) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        extraHeaders.forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
        byte[] response = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status.get(), response.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(response);
        }
    }

    private static String header(HttpExchange exchange, String name) {
        return exchange.getRequestHeaders().getFirst(name);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
