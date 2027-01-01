// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * The journals of {@link StoredRuns} in a JSON file, with the run record that the version which
 * wrote them exported. By default it is {@code compat/v0.1.1-journals.json}, written by 0.1.1.
 */
final class StoredRunsFile {

    /** What 0.1.1 wrote. */
    static final Path FROM_V011 =
            Path.of("src", "test", "resources", "compat", "v0.1.1-journals.json");
    /** The file to read instead, which {@code compat/run-rolling.sh} sets. */
    private static final String READ = System.getProperty("langbraid.stored-runs.read");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JsonNode scenarios;

    private StoredRunsFile(JsonNode scenarios) {
        this.scenarios = scenarios;
    }

    static StoredRunsFile read() {
        try {
            return new StoredRunsFile(
                    JSON.readTree((READ == null ? FROM_V011 : Path.of(READ)).toFile()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    List<String> scenarios() {
        List<String> names = new ArrayList<>();
        scenarios.fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** Puts a scenario's journals in the store as they are. Its run's ID is its name. */
    RunId load(String scenario, RunStore store) {
        journals(scenario).forEach((run, entries) -> store.append(run, 0, entries));
        return new RunId(scenario);
    }

    /** In the order the runs were started. */
    Map<RunId, List<JournalEntry>> journals(String scenario) {
        Map<RunId, List<JournalEntry>> journals = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> journal
                : scenarios.path(scenario).path("journals").properties()) {
            List<JournalEntry> entries = new ArrayList<>();
            for (JsonNode entry : journal.getValue()) {
                entries.add(new JournalEntry(entries.size(),
                        Instant.parse(entry.path("at").asText()),
                        entry.path("formatVersion").asInt(), entry.path("type").asText(),
                        entry.path("dataJson").asText()));
            }
            journals.put(new RunId(journal.getKey()), entries);
        }
        if (journals.isEmpty()) {
            throw new AssertionError("No journals for " + scenario);
        }
        return journals;
    }

    /** The run record that the version that wrote the journals exported. */
    JsonNode record(String scenario) {
        return scenarios.path(scenario).path("record");
    }

    /** Runs the scenarios with the version in use, and saves what it wrote. */
    static void write(
            Path file, Map<String, BiConsumer<StoredRuns, RunOptions>> scenarios) {
        ObjectNode all = JSON.createObjectNode();
        try {
            for (var each : scenarios.entrySet()) {
                String scenario = each.getKey();
                InMemoryRunStore store = new InMemoryRunStore();
                ObjectNode saved = all.putObject(scenario);
                ObjectNode journals = saved.putObject("journals");
                for (var journal : StoredRuns.journals(
                        scenario, each.getValue()).entrySet()) {
                    store.append(journal.getKey(), 0, journal.getValue());
                    ArrayNode entries = journals.putArray(journal.getKey().value());
                    for (JournalEntry entry : journal.getValue()) {
                        entries.addObject()
                                .put("at", entry.at().toString())
                                .put("formatVersion", entry.formatVersion())
                                .put("type", entry.type())
                                .put("dataJson", entry.dataJson());
                    }
                }
                saved.set("record", JSON.readTree(new StoredRuns(store).filer()
                        .runRecord(new RunId(scenario)).toJson()));
            }
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, JSON.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(all) + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
