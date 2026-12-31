// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.postgres;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStoreException;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Keeps run journals in a PostgreSQL table, so that a run can pause in one process and resume in
 * another. Uses plain JDBC through the application's {@link DataSource}.
 *
 * <pre>{@code
 * PostgresRunStore store = new PostgresRunStore(dataSource);
 * store.createTableIfMissing();
 * Agent<String> agent = Agent.builder("writer").model(model).store(store).build();
 * }</pre>
 *
 * <p>Each append runs in its own transaction. If two processes append to the same run at the
 * same position, the table's primary key lets only one succeed, and the other gets a
 * {@link ConflictException}.
 */
public final class PostgresRunStore implements RunStore {

    /** The table used unless another is given. */
    public static final String DEFAULT_TABLE = "langbraid_journal";

    private static final Pattern TABLE_NAME =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?");
    /** PostgreSQL's code for a duplicate key. */
    private static final String UNIQUE_VIOLATION = "23505";

    private final DataSource dataSource;
    private final String table;

    public PostgresRunStore(DataSource dataSource) {
        this(dataSource, DEFAULT_TABLE);
    }

    /**
     * @param table the table's name, optionally with its schema, such as {@code app.journal}
     * @throws IllegalArgumentException if the name is not a plain SQL identifier
     */
    public PostgresRunStore(DataSource dataSource, String table) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.table = checkTableName(table);
    }

    /** Table names become part of the SQL, so only plain identifiers are safe. */
    static String checkTableName(String table) {
        if (!TABLE_NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("Not a plain table name: " + table);
        }
        return table;
    }

    /**
     * The SQL that creates the table, for applications that manage their schema with migration
     * tools. The data column is text, not jsonb, because entries must be kept exactly as written.
     */
    public String createTableSql() {
        return "create table if not exists " + table + " ("
                + " run_id text not null,"
                + " sequence bigint not null,"
                + " at timestamptz not null,"
                + " format_version integer not null,"
                + " type text not null,"
                + " data text not null,"
                + " primary key (run_id, sequence))";
    }

    /** Creates the table if it doesn't exist yet. */
    public void createTableIfMissing() {
        try (Connection connection = dataSource.getConnection()) {
            // Pools can hand out connections that don't commit by themselves.
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(true);
            try (Statement statement = connection.createStatement()) {
                statement.execute(createTableSql());
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new RunStoreException("Cannot create table " + table, e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the entries aren't numbered on from
     *     {@code expectedSequence}
     */
    @Override
    public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
        checkNumbered(expectedSequence, entries);
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                long size = size(connection, run);
                if (size != expectedSequence) {
                    connection.rollback();
                    throw new ConflictException(run, expectedSequence, size);
                }
                insert(connection, run, entries);
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                if (isDuplicateKey(e)) {
                    throw new ConflictException(run, expectedSequence, size(connection, run));
                }
                throw e;
            } catch (RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new RunStoreException("Cannot write to run " + run, e);
        }
    }

    @Override
    public List<JournalEntry> read(RunId run) {
        return select(selectSql(""), run, run.value());
    }

    @Override
    public boolean exists(RunId run) {
        try (Connection connection = dataSource.getConnection()) {
            return size(connection, run) > 0;
        } catch (SQLException e) {
            throw new RunStoreException("Cannot read run " + run, e);
        }
    }

    @Override
    public List<JournalEntry> readFromLast(RunId run, String type) {
        return select(selectFromLastSql(), run,
                run.value(), run.value(), type, run.value());
    }

    /**
     * One statement, so that it sees one state of the journal. The subquery walks the primary key
     * backwards and stops at the first match. Without a match it is null, so no row fits.
     *
     * <p>Two things only help the planner, which could otherwise read the whole run. The type is
     * compared inside a case expression, because a type known to be rare is expected to be far
     * from the end. The range also ends at the last entry, because an open one is expected to
     * hold a third of the run.
     */
    String selectFromLastSql() {
        return selectSql(" and sequence >= (select sequence from " + table
                + " where run_id = ? and case when type = ? then true else false end"
                + " order by sequence desc limit 1)"
                + " and sequence <= (" + selectLastSql() + ")");
    }

    @Override
    public void delete(RunId run) {
        String sql = "delete from " + table + " where run_id = ?";
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(true);
            try (PreparedStatement delete = connection.prepareStatement(sql)) {
                delete.setString(1, run.value());
                delete.executeUpdate();
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new RunStoreException("Cannot delete run " + run, e);
        }
    }

    /** @param condition limits a run's entries further, or is empty */
    private String selectSql(String condition) {
        return "select sequence, at, format_version, type, data from " + table
                + " where run_id = ?" + condition + " order by sequence";
    }

    private List<JournalEntry> select(String sql, RunId run, String... parameters) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement select = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                select.setString(i + 1, parameters[i]);
            }
            List<JournalEntry> entries = new ArrayList<>();
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    entries.add(new JournalEntry(
                            rows.getLong(1),
                            rows.getObject(2, OffsetDateTime.class).toInstant(),
                            rows.getInt(3),
                            rows.getString(4),
                            rows.getString(5)));
                }
            }
            return entries;
        } catch (SQLException e) {
            throw new RunStoreException("Cannot read run " + run, e);
        }
    }

    /** Entries are numbered from 0 without gaps, so the last one's number gives the size. */
    private long size(Connection connection, RunId run) throws SQLException {
        try (PreparedStatement last = connection.prepareStatement(selectLastSql())) {
            last.setString(1, run.value());
            try (ResultSet rows = last.executeQuery()) {
                return rows.next() ? rows.getLong(1) + 1 : 0;
            }
        }
    }

    String selectLastSql() {
        return "select sequence from " + table
                + " where run_id = ? order by sequence desc limit 1";
    }

    /** A gap would make the last entry's number differ from the journal's size. */
    private static void checkNumbered(long expectedSequence, List<JournalEntry> entries) {
        long expected = expectedSequence;
        for (JournalEntry entry : entries) {
            if (entry.sequence() != expected) {
                throw new IllegalArgumentException("Entry " + entry.sequence()
                        + " should have the sequence number " + expected);
            }
            expected++;
        }
    }

    private void insert(Connection connection, RunId run, List<JournalEntry> entries)
            throws SQLException {
        if (entries.isEmpty()) {
            return;
        }
        String sql = "insert into " + table
                + " (run_id, sequence, at, format_version, type, data) values (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement insert = connection.prepareStatement(sql)) {
            for (JournalEntry entry : entries) {
                insert.setString(1, run.value());
                insert.setLong(2, entry.sequence());
                insert.setObject(3, OffsetDateTime.ofInstant(entry.at(), ZoneOffset.UTC));
                insert.setInt(4, entry.formatVersion());
                insert.setString(5, entry.type());
                insert.setString(6, entry.dataJson());
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static boolean isDuplicateKey(SQLException failure) {
        for (SQLException e = failure; e != null; e = e.getNextException()) {
            if (UNIQUE_VIOLATION.equals(e.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
