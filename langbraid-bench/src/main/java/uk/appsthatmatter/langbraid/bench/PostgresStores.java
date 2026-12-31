// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.postgres.PostgresRunStore;

/** Stores in a PostgreSQL started in Docker, reached through a connection pool. */
final class PostgresStores implements Stores, AutoCloseable {

    static final String IMAGE = "postgres:17-alpine";

    private static final int CONNECTIONS = 16;

    private final PostgreSQLContainer database;
    private final HikariDataSource connections;
    private int tables;

    private PostgresStores(PostgreSQLContainer database, HikariDataSource connections) {
        this.database = database;
        this.connections = connections;
    }

    static boolean isAvailable() {
        return DockerClientFactory.instance().isDockerAvailable();
    }

    static PostgresStores start() {
        PostgreSQLContainer database = new PostgreSQLContainer(IMAGE);
        try {
            database.start();
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(database.getJdbcUrl());
            config.setUsername(database.getUsername());
            config.setPassword(database.getPassword());
            config.setMaximumPoolSize(CONNECTIONS);
            // With 500 runs at once, a run can wait a long time for a connection.
            config.setConnectionTimeout(Duration.ofMinutes(5).toMillis());
            return new PostgresStores(database, new HikariDataSource(config));
        } catch (RuntimeException e) {
            database.stop();
            throw e;
        }
    }

    @Override
    public String name() {
        return "PostgreSQL";
    }

    /** Each store has its own table. */
    @Override
    public RunStore create() {
        PostgresRunStore store = new PostgresRunStore(connections, "bench_" + tables++);
        store.createTableIfMissing();
        return store;
    }

    @Override
    public int appendsPerSample() {
        return 1;
    }

    /** Does now what PostgreSQL would otherwise do in the background while we measure. */
    @Override
    public void settle() {
        try (Connection connection = connections.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("vacuum analyze");
            statement.execute("checkpoint");
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot prepare the database", e);
        }
    }

    @Override
    public void close() {
        connections.close();
        database.stop();
    }
}
