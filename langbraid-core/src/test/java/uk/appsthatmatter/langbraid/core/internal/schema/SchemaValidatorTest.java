// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.schema;

import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;

class SchemaValidatorTest {

    private static final String SCHEMA = """
            {"type":"object","required":["city"],"additionalProperties":false,"properties":{
              "city":{"type":"string","enum":["Leeds","York"]},
              "floors":{"type":"array","items":{"type":"integer"}},
              "note":{"type":["string","null"]}}}""";

    @ParameterizedTest
    @ValueSource(strings = {
        "{'city':'Leeds'}",
        "{'city':'York','floors':[1,2.0],'note':null}"
    })
    void acceptsMatchingValues(String json) {
        validate(json);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[]",
        "{}",
        "{'city':'Hull'}",
        "{'city':'Leeds','floors':['1']}",
        "{'city':'Leeds','note':1}",
        "{'city':'Leeds','extra':1}"
    })
    void rejectsOtherValues(String json) {
        assertThrows(InvalidJsonException.class, () -> validate(json));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "{} {}", "nope"})
    void rejectsTextThatIsNotOneJsonValue(String json) {
        assertThrows(InvalidJsonException.class, () -> Json.parse(json));
    }

    private static void validate(String json) {
        SchemaValidator.validate(Json.parse(SCHEMA), Json.parse(json.replace('\'', '"')));
    }
}
