// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.postgres;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;

/**
 * A table that another version created, with runs in it: by default 0.1.1, with the SQL in
 * {@code compat/v0.1.1-table.sql} and the runs of {@code langbraid-test}'s stored run tests.
 *
 * <p>{@code compat/run-rolling.sh} also compiles this class and {@link StoredTableTest} against the
 * 0.1.1 release, so they may use only what 0.1.1 has.
 */
final class StoredTable implements AutoCloseable {

    static final String NAME = "langbraid_compat.journal";

    record Item(String id) {}

    final PGSimpleDataSource dataSource = new PGSimpleDataSource();
    /** Every run in the table. */
    final Map<RunId, List<JournalEntry>> journals = new LinkedHashMap<>();
    /** The items that {@link #filer} saved. */
    final List<String> saved = new ArrayList<>();
    private PostgreSQLContainer database;

    private StoredTable() {}

    /** Skips the test if there is no database. */
    static StoredTable create() throws SQLException, IOException {
        StoredTable table = new StoredTable();
        String url = System.getenv("LANGBRAID_POSTGRES_URL");
        if (url != null) {
            table.dataSource.setURL(url);
        } else {
            assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not running");
            table.database = new PostgreSQLContainer("postgres:17-alpine");
            table.database.start();
            table.dataSource.setURL(table.database.getJdbcUrl());
            table.dataSource.setUser(table.database.getUsername());
            table.dataSource.setPassword(table.database.getPassword());
        }
        String sql = Files.readString(Path.of(System.getProperty("langbraid.stored-runs.table",
                "src/test/resources/compat/v0.1.1-table.sql")));
        try (Connection connection = table.dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("drop schema if exists langbraid_compat cascade");
            statement.execute("create schema langbraid_compat");
            statement.execute(sql);
            table.insert(connection);
        }
        return table;
    }

    private void insert(Connection connection) throws SQLException, IOException {
        JsonNode scenarios = new ObjectMapper().readTree(Path.of(
                System.getProperty("langbraid.stored-runs.read",
                        "../langbraid-test/src/test/resources/compat/v0.1.1-journals.json"))
                .toFile());
        try (PreparedStatement insert = connection.prepareStatement("insert into " + NAME
                + " (run_id, sequence, at, format_version, type, data)"
                + " values (?, ?, ?, ?, ?, ?)")) {
            for (JsonNode scenario : scenarios) {
                for (Map.Entry<String, JsonNode> journal
                        : scenario.path("journals").properties()) {
                    List<JournalEntry> entries = new ArrayList<>();
                    for (JsonNode json : journal.getValue()) {
                        JournalEntry entry = new JournalEntry(entries.size(),
                                Instant.parse(json.path("at").asText()),
                                json.path("formatVersion").asInt(), json.path("type").asText(),
                                json.path("dataJson").asText());
                        entries.add(entry);
                        insert.setString(1, journal.getKey());
                        insert.setLong(2, entry.sequence());
                        insert.setObject(3, OffsetDateTime.ofInstant(entry.at(), ZoneOffset.UTC));
                        insert.setInt(4, entry.formatVersion());
                        insert.setString(5, entry.type());
                        insert.setString(6, entry.dataJson());
                        insert.addBatch();
                    }
                    journals.put(new RunId(journal.getKey()), entries);
                }
            }
            insert.executeBatch();
        }
    }

    /** The table's columns and indexes. */
    List<String> definition() throws SQLException {
        List<String> parts = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(
                        "select column_name || ' ' || data_type from information_schema.columns"
                                + " where table_schema = 'langbraid_compat'"
                                + " union all select indexdef from pg_indexes"
                                + " where schemaname = 'langbraid_compat' order by 1")) {
            while (rows.next()) {
                parts.add(rows.getString(1));
            }
        }
        return parts;
    }

    /** As the agent that made the stored run {@code paused}. */
    Agent<String> filer(PostgresRunStore store) {
        return Agent.builder("filer").instructions("File what you are given.")
                .model(ScriptedModel.byTurn(ScriptedReply.toolCalls(
                        ScriptedReply.toolCall("c1", "save", "{\"id\":\"7\"}")),
                        ScriptedReply.text("Filed")))
                .tools(Tools.of("save", "Saves an item", Item.class, ToolEffect.SIDE_EFFECT,
                        (item, context) -> {
                            saved.add(item.id());
                            return "saved " + item.id();
                        }))
                .requireApproval("save").store(store).build();
    }

    @Override
    public void close() {
        if (database != null) {
            database.stop();
        }
    }
}
