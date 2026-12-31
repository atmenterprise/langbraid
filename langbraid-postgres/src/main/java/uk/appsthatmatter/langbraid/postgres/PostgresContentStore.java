// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.postgres;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import uk.appsthatmatter.langbraid.core.content.ContentRef;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.content.ContentStoreException;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Keeps large content in a PostgreSQL table of its own, so that a run can resume in another
 * process. Uses plain JDBC through the application's {@link DataSource}.
 *
 * <pre>{@code
 * PostgresContentStore contents = new PostgresContentStore(dataSource);
 * contents.createTableIfMissing();
 * }</pre>
 *
 * <p>Content is saved in its own transaction. PostgreSQL limits one content to less than 1 GB.
 */
public final class PostgresContentStore implements ContentStore {

    /** The table used unless another is given. */
    public static final String DEFAULT_TABLE = "langbraid_content";

    private final DataSource dataSource;
    private final String table;

    public PostgresContentStore(DataSource dataSource) {
        this(dataSource, DEFAULT_TABLE);
    }

    /**
     * @param table the table's name, optionally with its schema, such as {@code app.content}. It
     *     must not be the table of a {@link PostgresRunStore}
     * @throws IllegalArgumentException if the name is not a plain SQL identifier
     */
    public PostgresContentStore(DataSource dataSource, String table) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.table = PostgresRunStore.checkTableName(table);
    }

    /**
     * The SQL that creates the table, for applications that manage their schema with migration
     * tools. The data column is bytea, not text, because text columns can't hold NUL characters.
     */
    public String createTableSql() {
        return "create table if not exists " + table + " ("
                + " run_id text not null,"
                + " content_id text not null,"
                + " data bytea not null,"
                + " primary key (run_id, content_id))";
    }

    /** Creates the table if it doesn't exist yet. */
    public void createTableIfMissing() {
        try {
            update(createTableSql(), statement -> { });
        } catch (SQLException e) {
            throw new ContentStoreException("Cannot create table " + table, e);
        }
    }

    @Override
    public void saveBytes(RunId run, ContentRef ref, byte[] utf8) {
        // Content that is already there is not written again.
        String sql = "insert into " + table + " as stored (run_id, content_id, data)"
                + " values (?, ?, ?) on conflict (run_id, content_id)"
                + " do update set data = excluded.data where stored.data <> excluded.data";
        try {
            update(sql, statement -> {
                statement.setString(1, run.value());
                statement.setString(2, ref.id());
                statement.setBytes(3, utf8);
            });
        } catch (SQLException e) {
            throw new ContentStoreException(
                    "Cannot save content " + ref.id() + " of run " + run, e);
        }
    }

    @Override
    public Optional<StoredBytes> readBytes(RunId run, ContentRef ref, long offset, int length) {
        String sql = "select octet_length(data), substring(data from ? for ?) from " + table
                + " where run_id = ? and content_id = ?";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement select = connection.prepareStatement(sql)) {
            // SQL counts from 1. No bytea is long enough for the limit to matter.
            select.setInt(1, (int) Math.min(offset, Integer.MAX_VALUE - 1) + 1);
            select.setInt(2, length);
            select.setString(3, run.value());
            select.setString(4, ref.id());
            try (ResultSet rows = select.executeQuery()) {
                return rows.next()
                        ? Optional.of(new StoredBytes(rows.getLong(1), rows.getBytes(2)))
                        : Optional.empty();
            }
        } catch (SQLException e) {
            throw new ContentStoreException(
                    "Cannot read content " + ref.id() + " of run " + run, e);
        }
    }

    @Override
    public void delete(RunId run) {
        try {
            update("delete from " + table + " where run_id = ?",
                    statement -> statement.setString(1, run.value()));
        } catch (SQLException e) {
            throw new ContentStoreException("Cannot delete the content of run " + run, e);
        }
    }

    /** Pools can hand out connections that don't commit by themselves. */
    private void update(String sql, Parameters parameters) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(true);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                parameters.set(statement);
                statement.executeUpdate();
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        }
    }

    private interface Parameters {
        void set(PreparedStatement statement) throws SQLException;
    }
}
