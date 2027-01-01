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
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;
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
