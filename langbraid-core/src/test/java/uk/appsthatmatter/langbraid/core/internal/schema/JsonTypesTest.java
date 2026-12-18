// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.schema.Description;

class JsonTypesTest {

    enum Level { LOW, HIGH }

    record Inner(boolean on) {}

    record Everything(
            @Description("A name") String name,
            int count,
            long big,
            double ratio,
            Level level,
            List<Inner> inners,
            Optional<String> note) {}

    record Positive(int value) {
        Positive {
            if (value < 1) {
                throw new IllegalArgumentException("value must be positive");
            }
        }
    }

    record Looping(List<Looping> children) {}

    record Unsupported(Map<String, String> values) {}

    private static final String VALID = """
            {"name":"a","count":1,"big":5000000000,"ratio":2,"level":"HIGH",\
            "inners":[{"on":true}]}""";

    @Test
    void describesARecordAsJsonSchema() {
        String expected = """
                {"type":"object","properties":{\
                "name":{"type":"string","description":"A name"},\
                "count":{"type":"integer"},\
                "big":{"type":"integer"},\
                "ratio":{"type":"number"},\
                "level":{"type":"string","enum":["LOW","HIGH"]},\
                "inners":{"type":"array","items":{"type":"object",\
                "properties":{"on":{"type":"boolean"}},"required":["on"],\
                "additionalProperties":false}},\
                "note":{"type":"string"}},\
                "required":["name","count","big","ratio","level","inners"],\
                "additionalProperties":false}""";
        assertEquals(expected, Json.write(JsonTypes.of(Everything.class).schema()));
    }

    @Test
    void readsEverySupportedType() {
        assertEquals(
                new Everything("a", 1, 5_000_000_000L, 2.0, Level.HIGH,
                        List.of(new Inner(true)), Optional.empty()),
                read(Everything.class, VALID));
    }

    @Test
    void saysWhereTheProblemIs() {
        assertProblem("count is missing", Everything.class, "{\"name\":\"a\"}");
        assertProblem("inners[0].on must be true or false", Everything.class,
                VALID.replace("true", "1"));
        assertProblem("level must be one of [LOW, HIGH]", Everything.class,
                VALID.replace("HIGH", "high"));
        assertProblem("has unknown fields [extra]", Inner.class, "{\"on\":true,\"extra\":1}");
        assertProblem("is not valid: value must be positive", Positive.class, "{\"value\":0}");
    }

    @Test
    void acceptsOnlyWholeNumbersThatFit() {
        assertEquals(new Positive(5), read(Positive.class, "{\"value\":5.0}"));
        assertProblem("value must be a whole number", Positive.class, "{\"value\":5.5}");
        assertProblem("value is out of range", Positive.class, "{\"value\":5000000000}");
        assertProblem("value must be a whole number", Positive.class, "{\"value\":1e999999999}");
    }

    @Test
    void rejectsUnsupportedTypesWhenTheAgentIsBuilt() {
        assertThrows(IllegalArgumentException.class, () -> JsonTypes.of(Looping.class));
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class, () -> JsonTypes.of(Unsupported.class));
        assertTrue(e.getMessage().startsWith("Unsupported.values has unsupported type"));
    }

    private static Object read(Class<? extends Record> type, String json) {
        return JsonTypes.of(type).read(Json.parse(json), "");
    }

    private static void assertProblem(
            String expected, Class<? extends Record> type, String json) {
        assertEquals(expected,
                assertThrows(InvalidJsonException.class, () -> read(type, json)).getMessage());
    }
}
