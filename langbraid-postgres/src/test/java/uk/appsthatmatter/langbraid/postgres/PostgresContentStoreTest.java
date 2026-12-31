// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.appsthatmatter.langbraid.core.content.ContentRef;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.content.ContentStoreException;
import uk.appsthatmatter.langbraid.core.content.MissingContentException;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.test.contract.ContentStoreContract;

/**
 * Runs the content store contract against PostgreSQL. Uses the database in LANGBRAID_POSTGRES_URL
 * if it is set, or starts one in Docker. Skipped if neither is available.
 */
class PostgresContentStoreTest extends ContentStoreContract {

    private static final String TABLE = "langbraid_test.content";

    private static PostgreSQLContainer database;
    /** Pooled, as in an application: opening a connection takes far longer than using one. */
    private static HikariDataSource dataSource;
    private static PostgresContentStore store;

    @BeforeAll
    static void startDatabase() throws SQLException {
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
        try (Connection connection = dataSource.getConnection()) {
            connection.createStatement().execute("create schema if not exists langbraid_test");
        }
        store = new PostgresContentStore(dataSource, TABLE);
        store.createTableIfMissing();
        store.createTableIfMissing();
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
    protected ContentStore store() {
        return store;
    }

    /** Pools can hand out connections that don't commit by themselves. */
    @Test
    void worksThroughAConnectionWithoutAutoCommit() {
        DataSource manual = (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, arguments) -> {
                    Connection connection = dataSource.getConnection();
                    connection.setAutoCommit(false);
                    return connection;
                });
        String table = "langbraid_test.manual";
        PostgresContentStore manualStore = new PostgresContentStore(manual, table);
        manualStore.createTableIfMissing();
        ContentStore store = new PostgresContentStore(dataSource, table);
        RunId run = RunId.random();
        ContentRef ref = manualStore.save(run, "text");
        assertEquals("text", store.read(run, ref));
        manualStore.delete(run);
        assertThrows(MissingContentException.class, () -> store.read(run, ref));
    }

    /** A missing table is a failure of the store, not missing content. */
    @Test
    void failsClearlyWithoutItsTable() {
        ContentStore broken = new PostgresContentStore(dataSource, "langbraid_test.absent");
        RunId run = RunId.random();
        ContentRef ref = store.save(run, "text");
        for (Runnable action : new Runnable[] {
                () -> broken.save(run, "text"), () -> broken.read(run, ref),
                () -> broken.delete(run)}) {
            assertEquals(ContentStoreException.class,
                    assertThrows(ContentStoreException.class, action::run).getClass());
        }
    }

    @Test
    void refusesTableNamesThatArentPlainIdentifiers() {
        assertThrows(IllegalArgumentException.class,
                () -> new PostgresContentStore(dataSource, "content; drop table x"));
    }
}
