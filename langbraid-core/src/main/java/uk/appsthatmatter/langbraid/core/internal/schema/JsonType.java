// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.schema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;

/** A supported Java type: describes itself as JSON Schema and reads matching JSON strictly. */
public sealed interface JsonType {

    ObjectNode schema();

    /**
     * Converts JSON to the Java type.
     *
     * @param path where this value is, for error messages
     * @throws InvalidJsonException if the JSON does not match
     */
    Object read(JsonNode json, String path);

    private static ObjectNode schemaOf(String type) {
        return Json.object().put("type", type);
    }

    record Text() implements JsonType {
        @Override
        public ObjectNode schema() {
            return schemaOf("string");
        }

        @Override
        public Object read(JsonNode json, String path) {
            if (!json.isTextual()) {
                throw InvalidJsonException.at(path, "must be a string");
            }
            return json.textValue();
        }
    }

    record Bool() implements JsonType {
        @Override
        public ObjectNode schema() {
            return schemaOf("boolean");
        }

        @Override
        public Object read(JsonNode json, String path) {
            if (!json.isBoolean()) {
                throw InvalidJsonException.at(path, "must be true or false");
            }
            return json.booleanValue();
        }
    }

    /** An {@code int} or {@code long}. */
    record Whole(boolean fitsInt) implements JsonType {
        @Override
        public ObjectNode schema() {
            return schemaOf("integer");
        }

        @Override
        public Object read(JsonNode json, String path) {
            if (!Json.isWholeNumber(json)) {
                throw InvalidJsonException.at(path, "must be a whole number");
            }
            if (fitsInt ? !json.canConvertToInt() : !json.canConvertToLong()) {
                throw InvalidJsonException.at(path, "is out of range");
            }
            if (fitsInt) {
                return json.intValue();
            }
            return json.longValue();
        }
    }

    record Decimal() implements JsonType {
        @Override
        public ObjectNode schema() {
            return schemaOf("number");
        }

        @Override
        public Object read(JsonNode json, String path) {
            if (!Json.isFiniteNumber(json)) {
                throw InvalidJsonException.at(path, "must be a number");
            }
            return json.doubleValue();
        }
    }

    record Choice(List<? extends Enum<?>> constants) implements JsonType {
        @Override
        public ObjectNode schema() {
            ObjectNode schema = schemaOf("string");
            ArrayNode values = schema.putArray("enum");
            constants.forEach(constant -> values.add(constant.name()));
            return schema;
        }

        @Override
        public Object read(JsonNode json, String path) {
            for (Enum<?> constant : constants) {
                if (json.isTextual() && constant.name().equals(json.textValue())) {
                    return constant;
                }
            }
            throw InvalidJsonException.at(
                    path, "must be one of " + constants.stream().map(Enum::name).toList());
        }
    }

    record Array(JsonType element) implements JsonType {
        @Override
        public ObjectNode schema() {
            ObjectNode schema = schemaOf("array");
            schema.set("items", element.schema());
            return schema;
        }

        @Override
        public Object read(JsonNode json, String path) {
            if (!json.isArray()) {
                throw InvalidJsonException.at(path, "must be a list");
            }
            List<Object> values = new ArrayList<>();
            for (int i = 0; i < json.size(); i++) {
                values.add(element.read(json.get(i), path + "[" + i + "]"));
            }
            return List.copyOf(values);
        }
    }

    record Structure(Constructor<?> constructor, List<Field> fields) implements JsonType {

        /** @param description text for the model, or null */
        public record Field(String name, JsonType type, boolean required, String description) {}

        @Override
        public ObjectNode schema() {
            ObjectNode schema = schemaOf("object");
            ObjectNode properties = schema.putObject("properties");
            ArrayNode required = schema.putArray("required");
            for (Field field : fields) {
                ObjectNode property = field.type().schema();
                if (field.description() != null) {
                    property.put("description", field.description());
                }
                properties.set(field.name(), property);
                if (field.required()) {
                    required.add(field.name());
                }
            }
            return schema.put("additionalProperties", false);
        }

        @Override
        public Object read(JsonNode json, String path) {
            if (!json.isObject()) {
                throw InvalidJsonException.at(path, "must be an object");
            }
            rejectUnknownFields(json, path);
            Object[] values = new Object[fields.size()];
            for (int i = 0; i < values.length; i++) {
                values[i] = readField(json, fields.get(i), path);
            }
            return create(values, path);
        }

        private void rejectUnknownFields(JsonNode json, String path) {
            Set<String> unknown = new HashSet<>();
            json.fieldNames().forEachRemaining(unknown::add);
            fields.forEach(field -> unknown.remove(field.name()));
            if (!unknown.isEmpty()) {
                throw InvalidJsonException.at(path, "has unknown fields " + unknown);
            }
        }

        private static Object readField(JsonNode json, Field field, String path) {
            String fieldPath = path.isEmpty() ? field.name() : path + "." + field.name();
            JsonNode value = json.get(field.name());
            boolean absent = value == null || value.isNull();
            if (field.required()) {
                if (absent) {
                    throw InvalidJsonException.at(fieldPath, "is missing");
                }
                return field.type().read(value, fieldPath);
            }
            return absent
                    ? Optional.empty()
                    : Optional.of(field.type().read(value, fieldPath));
        }

        private Object create(Object[] values, String path) {
            try {
                return constructor.newInstance(values);
            } catch (InvocationTargetException e) {
                // The record's own checks rejected the values.
                throw InvalidJsonException.at(
                        path, "is not valid: " + e.getCause().getMessage());
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot create " + constructor, e);
            }
        }
    }
}
