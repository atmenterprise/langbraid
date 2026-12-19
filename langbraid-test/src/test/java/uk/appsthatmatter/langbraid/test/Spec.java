// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.run.RunId;

/** Checks JSON against the published schemas. */
final class Spec {

    private static final ObjectMapper JSON = new ObjectMapper();

    private Spec() {}

    /**
     * Returns the parsed JSON if it matches {@code spec/<name>.schema.json}, and the schema
     * that LangBraid 0.1.0 published, if it had one, so that readers written for 0.1.0 can
     * still read it.
     */
    static JsonNode check(String name, String json) {
        JsonNode value = validate(Path.of("..", "spec", name + ".schema.json"), json);
        Path old = Path.of("..", "spec", "compat", "v0.1.0", name + ".schema.json");
        if (old.toFile().exists()) {
            validate(old, json);
        }
        return value;
    }

    private static JsonNode validate(Path schema, String json) {
        try {
            JsonNode value = JSON.readTree(json);
            var errors = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(schema.toFile()))
                    .validate(value);
            assertTrue(errors.isEmpty(), () -> schema + ": " + errors + "\n" + json);
            return value;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Exports a run and checks it. */
    static JsonNode record(Agent<?> agent, RunId run) {
        return check("run-record", agent.runRecord(run).toJson());
    }

    /** Exports a graph's run and checks it. */
    static JsonNode record(Graph<?> graph, RunId run) {
        return check("run-record", graph.runRecord(run).toJson());
    }
}
