// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.json;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamWriteFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import java.io.IOException;
import java.util.Optional;
import java.util.TreeMap;

/** Reads and writes JSON. */
public final class Json {

    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            // Costs are decimals, which read better as 0.0000015 than 1.5E-6.
            .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
            .addModule(new SimpleModule().addSerializer(new OptionalSerializer()))
            .build();

    private Json() {}

    public static ObjectNode object() {
        return MAPPER.createObjectNode();
    }

    /** @throws InvalidJsonException if the text is not a single JSON value */
    public static JsonNode parse(String json) {
        try {
            JsonNode node = MAPPER.readTree(json);
            if (node == null || node.isMissingNode()) {
                throw new InvalidJsonException("there is no JSON value");
            }
            return node;
        } catch (JsonProcessingException e) {
            throw new InvalidJsonException("not valid JSON: " + e.getOriginalMessage());
        }
    }

    /**
     * Writes a JSON value so that equal values give the same text: without spaces, and with the
     * fields of every object in order.
     *
     * @throws InvalidJsonException if the text is not a single JSON value
     */
    public static String canonical(String json) {
        try {
            // Decimals stay exact, so that two different numbers never look the same.
            // The usual plain notation fails for numbers such as 1e-10000.
            return MAPPER.writer()
                    .without(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
                    .writeValueAsString(sorted(MAPPER.reader()
                            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                            .readTree(json)));
        } catch (JsonProcessingException e) {
            throw new InvalidJsonException("not valid JSON: " + e.getOriginalMessage());
        }
    }

    private static JsonNode sorted(JsonNode node) {
        if (node.isObject()) {
            TreeMap<String, JsonNode> fields = new TreeMap<>();
            node.fieldNames().forEachRemaining(
                    name -> fields.put(name, sorted(node.get(name))));
            ObjectNode object = object();
            fields.forEach(object::set);
            return object;
        }
        if (node.isArray()) {
            ArrayNode array = MAPPER.createArrayNode();
            node.forEach(item -> array.add(sorted(item)));
            return array;
        }
        return node;
    }

    /** Whether this is a whole number. JSON Schema counts 5.0 as one, so this does too. */
    public static boolean isWholeNumber(JsonNode node) {
        return node.isIntegralNumber()
                || isFiniteNumber(node) && node.doubleValue() == Math.rint(node.doubleValue());
    }

    /** Whether this is a number that a {@code double} can hold. */
    public static boolean isFiniteNumber(JsonNode node) {
        return node.isNumber() && Double.isFinite(node.doubleValue());
    }

    public static JsonNode toNode(Object value) {
        return MAPPER.valueToTree(value);
    }

    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Cannot write " + value.getClass() + " as JSON", e);
        }
    }

    /** Writes an empty optional as null, without needing another Jackson module. */
    private static final class OptionalSerializer extends StdSerializer<Optional<?>> {

        private static final long serialVersionUID = 1L;

        private OptionalSerializer() {
            super(Optional.class, false);
        }

        @Override
        public void serialize(Optional<?> value, JsonGenerator out, SerializerProvider provider)
                throws IOException {
            provider.defaultSerializeValue(value.orElse(null), out);
        }
    }
}
