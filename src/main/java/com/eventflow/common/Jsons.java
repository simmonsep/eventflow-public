package com.eventflow.common;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import java.io.IOException;
import java.time.Instant;

/**
 * The mapper for anything that has to write timestamps.
 *
 * <p>The project pins Jackson 2 while Boot 4 ships Jackson 3, so the framework's converter and this
 * mapper are two different objects and neither knows about the other's configuration. A bare
 * {@code new ObjectMapper()} has no Java-time support and fails on the first {@link Instant} it
 * meets — which, in this codebase, is the first diagnosis.</p>
 *
 * <p>One serializer, registered once, rather than the {@code jackson-datatype-jsr310} module: the
 * only type needed is {@code Instant}, the wire format is ISO-8601 either way, and adding a
 * dependency to format one field is a poor trade. Parsing is unaffected — the readers here only ever
 * call {@code readTree}.</p>
 */
public final class Jsons {

    private static final ObjectMapper MAPPER = create();

    private Jsons() {
    }

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /**
     * Turns a Jackson 2 tree into plain maps, lists and scalars.
     *
     * <p>Needed at the HTTP boundary and nowhere else. Boot 4 serialises responses with Jackson 3
     * ({@code tools.jackson}), which does not recognise a {@code com.fasterxml.jackson} {@code
     * JsonNode} — it walks it as a bean and the result is a document with the wrong shape, not an
     * error. Returning plain collections sidesteps the two-Jackson problem entirely: every converter
     * understands a {@code Map}.</p>
     */
    public static Object toPlain(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return MAPPER.convertValue(node, Object.class);
    }

    private static ObjectMapper create() {
        ObjectMapper mapper = new ObjectMapper();
        SimpleModule module = new SimpleModule("eventflow-instant");
        module.addSerializer(Instant.class, new JsonSerializer<>() {
            @Override
            public void serialize(Instant value, JsonGenerator generator, SerializerProvider provider)
                    throws IOException {
                generator.writeString(value.toString());
            }
        });
        mapper.registerModule(module);
        return mapper;
    }
}
