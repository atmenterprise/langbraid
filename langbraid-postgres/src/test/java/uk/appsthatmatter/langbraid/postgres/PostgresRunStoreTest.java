// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.journal.JournalEnd;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.retention.Retention;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;
import uk.appsthatmatter.langbraid.test.contract.RunStoreContract;

/**
 * Runs the store contract, including the crash tests, against PostgreSQL. Uses the database in
 * LANGBRAID_POSTGRES_URL if it is set, or starts one in Docker. Skipped if neither is available.
 */
class PostgresRunStoreTest extends RunStoreContract {

    private static PostgreSQLContainer database;
    private static final String TABLE = "langbraid_test.journal";

    /** Pooled, as in an application: opening a connection takes far longer than using one. */
    private static HikariDataSource dataSource;
    private static PostgresRunStore store;
    private static PostgresContentStore contentStore;

    @BeforeAll
    static void startDatabase() {
        dataSource = new HikariDataSource();
        String url = System.getenv("LANGBRAID_POSTGRES_URL");
        if (url != null) {
            dataSource.setJdbcUrl(url);
        } else {
            assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not running");
            database = new PostgreSQLContainer("postgres:17-alpine");
            database.start();
            dataSource.setJdbcUrl(database.getJdbcUrl());
            dataSource.setUsername(database.getUsername());
            dataSource.setPassword(database.getPassword());
        }
        store = new PostgresRunStore(dataSource, TABLE);
        try (Connection connection = dataSource.getConnection()) {
            connection.createStatement().execute("create schema if not exists langbraid_test");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        store.createTableIfMissing();
        contentStore = new PostgresContentStore(dataSource, "langbraid_test.run_content");
        contentStore.createTableIfMissing();
    }

    @Override
    protected ContentStore contentStore() {
        return contentStore;
    }

    @AfterAll
    static void stopDatabase() {
        if (dataSource != null) {
            dataSource.close();
        }
        if (database != null) {
            database.stop();
        }
    }

    @Override
    protected RunStore store() {
        return store;
    }

    @Test
    void refusesEntriesWithTheWrongNumber() {
        RunId run = RunId.random();
        assertThrows(IllegalArgumentException.class,
                () -> store.append(run, 0, List.of(entry(0), entry(2))));
        assertEquals(List.of(), store.read(run));
    }

    @Test
    void createsItsTableThroughAConnectionWithoutAutoCommit() {
        DataSource manual = (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, arguments) -> {
                    Connection connection = dataSource.getConnection();
                    connection.setAutoCommit(false);
                    return connection;
                });
        String table = "langbraid_test.manual_journal";
        new PostgresRunStore(manual, table).createTableIfMissing();
        assertFalse(new PostgresRunStore(dataSource, table).exists(RunId.random()));
    }

    /** Pools can hand out connections that don't commit by themselves. */
    @Test
    void deletesThroughAConnectionWithoutAutoCommit() {
        DataSource manual = (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, arguments) -> {
                    Connection connection = dataSource.getConnection();
                    connection.setAutoCommit(false);
                    return connection;
                });
        RunId run = RunId.random();
        store.append(run, 0, List.of(entry(0)));
        new PostgresRunStore(manual, TABLE).delete(run);
        assertFalse(store.exists(run));
    }

    /** Appending to a long run and reading its end must not read the whole run. */
    @Test
    void findsTheEndOfALongRunThroughThePrimaryKey() throws SQLException {
        RunId run = RunId.random();
        List<JournalEntry> entries = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            entries.add(entry(i, i % 9_990 == 0 ? "mark" : "test"));
        }
        store.append(run, 0, entries);
        try (Connection connection = dataSource.getConnection()) {
            connection.createStatement().execute("analyze " + TABLE);
            String append = plan(connection, store.selectLastSql(), run.value());
            String readEnd = plan(connection, store.selectFromLastSql(),
                    run.value(), run.value(), "mark", run.value());
            for (String plan : List.of(append, readEnd)) {
                assertTrue(plan.contains("Backward"), plan);
                assertFalse(plan.contains("Seq Scan"), plan);
            }
        }
        assertEquals(entries.subList(9_990, 10_000), store.readFromLast(run, "mark"));
        store.append(run, 10_000, List.of(entry(10_000)));
    }

    /** A page of old runs must not read the whole table, with and without a start. */
    @Test
    void listsOldRunsThroughTheIndex() throws SQLException {
        String table = "langbraid_test.many_runs";
        PostgresRunStore many = new PostgresRunStore(dataSource, table);
        many.createTableIfMissing();
        try (Connection connection = dataSource.getConnection()) {
            connection.createStatement().execute("insert into " + table
                    + " select 'run-' || r, s, timestamptz '2020-01-01' + r * interval '1 second',"
                    + " 1, case s when 4 then 'run_finished' else 'test' end, '{}'"
                    + " from generate_series(1, 20000) r, generate_series(0, 4) s");
            connection.createStatement().execute("analyze " + table);
            for (boolean after : List.of(false, true)) {
                StringBuilder plan = new StringBuilder();
                try (PreparedStatement explain = connection.prepareStatement(
                        "explain analyze " + many.listSql("run_finished", after))) {
                    int next = 1;
                    explain.setObject(next++, OffsetDateTime.parse("2030-01-01T00:00:00Z"));
                    if (after) {
                        explain.setObject(next++, OffsetDateTime.parse("2020-01-01T01:00:00Z"));
                        explain.setString(next++, "run-3600");
                    }
                    explain.setInt(next, 100);
                    try (ResultSet rows = explain.executeQuery()) {
                        while (rows.next()) {
                            plan.append(rows.getString(1)).append('\n');
                        }
                    }
                }
                assertTrue(plan.toString().contains("many_runs_ends"), plan::toString);
                assertFalse(plan.toString().contains("Seq Scan"), plan::toString);
                assertFalse(plan.toString().contains("Sort"), plan::toString);
            }
        }
        JournalEnd last = null;
        int found = 0;
        List<JournalEnd> page;
        do {
            page = many.listByLastEntry("run_finished", Instant.now(), last, 1000);
            found += page.size();
            last = page.isEmpty() ? last : page.getLast();
        } while (!page.isEmpty());
        assertEquals(20_000, found);
    }

    /** A table from before 0.1.2 is not changed until the application creates the index. */
    @Test
    void anExistingTableWorksWithoutTheIndexAndCanGetIt() throws SQLException {
        // So long that PostgreSQL would cut off the name of its index.
        String table = "langbraid_test.old_journal_" + "x".repeat(50);
        PostgresRunStore old = new PostgresRunStore(dataSource, table);
        try (Connection connection = dataSource.getConnection()) {
            connection.createStatement().execute(old.createTableSql());
            RunId run = RunId.random();
            old.append(run, 0, List.of(entry(0, "run_finished")));
            old.createTableIfMissing();
            assertEquals(1, indexes(connection, table), "only the primary key");
            assertEquals(List.of(run), old.listByLastEntry("run_finished", Instant.now(), null, 5)
                    .stream().map(JournalEnd::run).toList());

            connection.createStatement().execute(old.createIndexSql()
                    .replace("create index", "create index concurrently"));
            connection.createStatement().execute(old.createIndexSql());

            assertEquals(2, indexes(connection, table));
            old.append(run, 1, List.of(entry(1, "test")));
            assertEquals(List.of(), old.listByLastEntry("run_finished", Instant.now(), null, 5));
        }
    }

    /** As when each tenant has a schema of its own before a shared one. */
    @Test
    void createsItsTableInTheCurrentSchemaAlthoughAnotherHasOne() throws SQLException {
        new PostgresRunStore(dataSource, "public.same_name").createTableIfMissing();
        try (HikariDataSource tenant = new HikariDataSource()) {
            tenant.setJdbcUrl(dataSource.getJdbcUrl());
            tenant.setUsername(dataSource.getUsername());
            tenant.setPassword(dataSource.getPassword());
            tenant.addDataSourceProperty("currentSchema", "langbraid_test,public");
            new PostgresRunStore(tenant, "same_name").createTableIfMissing();
        }
        try (Connection connection = dataSource.getConnection()) {
            assertEquals(2, indexes(connection, "langbraid_test.same_name"));
        }
    }

    private static int indexes(Connection connection, String table) throws SQLException {
        try (ResultSet rows = connection.createStatement().executeQuery(
                "select count(*) from pg_index where indrelid = '" + table + "'::regclass")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    /** Looks for the text in the tables themselves. */
    @Test
    void retentionLeavesNothingInTheTables() throws SQLException {
        String marker = "marker-" + RunId.random();
        Tool large = Tools.of("large", "Returns much", Item.class, ToolEffect.READ_ONLY,
                (item, context) -> marker.repeat(200));
        ScriptedReply call =
                ScriptedReply.toolCalls(ScriptedReply.toolCall("1", "large", "{\"id\":\"1\"}"));
        Agent<String> agent = Agent.builder("agent").store(store).contentStore(contentStore)
                .contextPolicy(ContextPolicy.defaults().withResultSize(2048, 512)).tools(large)
                .model(ScriptedModel.byTurn(call, ScriptedReply.text(marker),
                        call, ScriptedReply.text(marker))).build();
        ConversationId conversation = new ConversationId(marker);
        agent.run(marker, RunOptions.defaults().withConversation(conversation));
        agent.run(marker, RunOptions.defaults().withConversation(conversation));
        RunId alone = agent.run(marker).run();
        assertTrue(rowsWith(marker) > 10);

        Retention retention = new Retention(store).withContent(contentStore);
        assertEquals(1, retention.deleteRun(alone).runs());
        assertEquals(1, retention.deleteConversation(conversation).conversations());

        assertEquals(0, rowsWith(marker));
    }

    record Item(String id) {}

    private static int rowsWith(String text) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement count = connection.prepareStatement("select (select count(*) from "
                        + TABLE + " where run_id like ? or data like ?) + (select count(*) from"
                        + " langbraid_test.run_content where convert_from(data, 'UTF8') like ?)")) {
            for (int i = 1; i <= 3; i++) {
                count.setString(i, "%" + text + "%");
            }
            try (ResultSet rows = count.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static String plan(Connection connection, String sql, String... parameters)
            throws SQLException {
        try (PreparedStatement explain = connection.prepareStatement("explain analyze " + sql)) {
            for (int i = 0; i < parameters.length; i++) {
                explain.setString(i + 1, parameters[i]);
            }
            StringBuilder plan = new StringBuilder();
            try (ResultSet rows = explain.executeQuery()) {
                while (rows.next()) {
                    plan.append(rows.getString(1)).append('\n');
                }
            }
            return plan.toString();
        }
    }

    private static JournalEntry entry(long sequence) {
        return entry(sequence, "test");
    }

    private static JournalEntry entry(long sequence, String type) {
        return new JournalEntry(sequence, Instant.EPOCH, 1, type, "{}");
    }

    @Test
    void refusesTableNamesThatArentPlainIdentifiers() {
        HikariDataSource unused = new HikariDataSource();
        assertThrows(IllegalArgumentException.class,
                () -> new PostgresRunStore(unused, "journal; drop table x"));
    }
}
