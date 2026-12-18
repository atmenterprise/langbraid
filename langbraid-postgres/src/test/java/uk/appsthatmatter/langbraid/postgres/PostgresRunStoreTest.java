// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.postgres;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.SQLException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.test.contract.RunStoreContract;

/**
 * Runs the store contract, including the crash tests, against PostgreSQL. Uses the database in
 * LANGBRAID_POSTGRES_URL if it is set, or starts one in Docker. Skipped if neither is available.
 */
class PostgresRunStoreTest extends RunStoreContract {

    private static PostgreSQLContainer database;
    private static PostgresRunStore store;

    @BeforeAll
    static void startDatabase() {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        String url = System.getenv("LANGBRAID_POSTGRES_URL");
        if (url != null) {
            dataSource.setUrl(url);
        } else {
            assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not running");
            database = new PostgreSQLContainer("postgres:17-alpine");
            database.start();
            dataSource.setUrl(database.getJdbcUrl());
            dataSource.setUser(database.getUsername());
            dataSource.setPassword(database.getPassword());
        }
        store = new PostgresRunStore(dataSource, "langbraid_test.journal");
        try (Connection connection = dataSource.getConnection()) {
            connection.createStatement().execute("create schema if not exists langbraid_test");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        store.createTableIfMissing();
    }

    @AfterAll
    static void stopDatabase() {
        if (database != null) {
            database.stop();
        }
    }

    @Override
    protected RunStore store() {
        return store;
    }

    @Test
    void refusesTableNamesThatArentPlainIdentifiers() {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        assertThrows(IllegalArgumentException.class,
                () -> new PostgresRunStore(dataSource, "journal; drop table x"));
    }
}
