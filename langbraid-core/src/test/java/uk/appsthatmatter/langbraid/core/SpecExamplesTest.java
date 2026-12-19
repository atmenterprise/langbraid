// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class SpecExamplesTest {

    private static final Path SPEC = Path.of("..", "spec");
    private static final ObjectMapper JSON = new ObjectMapper();

    static List<Path> examples() throws IOException {
        try (Stream<Path> files = Files.walk(SPEC.resolve("examples"))) {
            List<Path> found = files.filter(f -> f.toString().endsWith(".json")).sorted().toList();
            assertFalse(found.isEmpty(), "no examples found");
            return found;
        }
    }

    @ParameterizedTest
    @MethodSource("examples")
    void exampleMatchesItsName(Path example) throws IOException {
        String kind = example.getParent().getFileName().toString();
        Schema schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                .getSchema(JSON.readTree(SPEC.resolve(kind + ".schema.json").toFile()));
        var errors = schema.validate(JSON.readTree(example.toFile()));
        boolean shouldBeValid = example.getFileName().toString().startsWith("valid-");
        assertEquals(shouldBeValid, errors.isEmpty(), () -> example + ": " + errors);
    }

    /** Readers written for LangBraid 0.1.0 can read everything valid now. */
    @ParameterizedTest
    @MethodSource("examples")
    void aValidExampleIsValidForReadersOfVersion010(Path example) throws IOException {
        String kind = example.getParent().getFileName().toString();
        Path old = SPEC.resolve("compat/v0.1.0/" + kind + ".schema.json");
        if (!example.getFileName().toString().startsWith("valid-") || !Files.exists(old)) {
            return;
        }
        var errors = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                .getSchema(JSON.readTree(old.toFile()))
                .validate(JSON.readTree(example.toFile()));
        assertTrue(errors.isEmpty(), () -> example + ": " + errors);
    }
}
