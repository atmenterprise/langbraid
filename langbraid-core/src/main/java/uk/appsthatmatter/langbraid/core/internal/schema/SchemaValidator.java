// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.schema;

import com.fasterxml.jackson.databind.JsonNode;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;

/**
 * Checks tool arguments against a JSON Schema before the tool sees them.
 *
 * <p>Covers the keywords that tool schemas commonly use: {@code type}, {@code enum},
 * {@code properties}, {@code required}, {@code additionalProperties} and {@code items}. Others
 * are ignored, so a tool with a hand-written schema must check anything more itself.
 */
public final class SchemaValidator {

    private SchemaValidator() {}

    /** @throws InvalidJsonException describing the first problem found */
    public static void validate(JsonNode schema, JsonNode value) {
        validate(schema, value, "");
    }

    private static void validate(JsonNode schema, JsonNode value, String path) {
        JsonNode type = schema.path("type");
        if (!type.isMissingNode() && !matchesType(type, value)) {
            throw InvalidJsonException.at(path, "must be of type " + type);
        }
        JsonNode choices = schema.path("enum");
        if (choices.isArray() && !contains(choices, value)) {
            throw InvalidJsonException.at(path, "must be one of " + choices);
        }
        if (value.isObject()) {
            validateObject(schema, value, path);
        }
        if (value.isArray() && schema.path("items").isObject()) {
            for (int i = 0; i < value.size(); i++) {
                validate(schema.get("items"), value.get(i), path + "[" + i + "]");
            }
        }
    }

    private static void validateObject(JsonNode schema, JsonNode value, String path) {
        String prefix = path.isEmpty() ? "" : path + ".";
        for (JsonNode name : schema.path("required")) {
            if (!value.has(name.asText())) {
                throw InvalidJsonException.at(prefix + name.asText(), "is missing");
            }
        }
        JsonNode properties = schema.path("properties");
        JsonNode others = schema.path("additionalProperties");
        for (var field : value.properties()) {
            String fieldPath = prefix + field.getKey();
            if (properties.has(field.getKey())) {
                validate(properties.get(field.getKey()), field.getValue(), fieldPath);
            } else if (others.isBoolean() && !others.booleanValue()) {
                throw InvalidJsonException.at(fieldPath, "is not a known field");
            } else if (others.isObject()) {
                validate(others, field.getValue(), fieldPath);
            }
        }
    }

    private static boolean matchesType(JsonNode type, JsonNode value) {
        if (type.isArray()) {
            for (JsonNode option : type) {
                if (matchesType(option, value)) {
                    return true;
                }
            }
            return false;
        }
        return switch (type.asText()) {
            case "string" -> value.isTextual();
            case "boolean" -> value.isBoolean();
            case "number" -> value.isNumber();
            case "integer" -> Json.isWholeNumber(value);
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "null" -> value.isNull();
            default -> true;
        };
    }

    private static boolean contains(JsonNode choices, JsonNode value) {
        for (JsonNode choice : choices) {
            if (choice.equals(value)) {
                return true;
            }
        }
        return false;
    }
}
