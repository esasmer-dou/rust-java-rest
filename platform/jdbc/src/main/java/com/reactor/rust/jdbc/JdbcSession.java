package com.reactor.rust.jdbc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** Borrowed, thread-confined connection. Valid only inside the transaction callback. */
public final class JdbcSession {
    private final Connection connection;
    private final int timeoutSeconds;
    private final Thread owner = Thread.currentThread();
    private boolean active = true;

    JdbcSession(Connection connection, int timeoutSeconds) {
        this.connection = connection;
        this.timeoutSeconds = timeoutSeconds;
    }

    /** Opens a timeout-bound PreparedStatement on the active callback thread (zero-lambda generated repo fast path). */
    public PreparedStatement openStatement(String sql) throws SQLException {
        if (!active || owner != Thread.currentThread())
            throw new IllegalStateException("JdbcSession is valid only on its transaction callback thread");
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            statement.setQueryTimeout(timeoutSeconds);
            return statement;
        } catch (Throwable error) {
            try { statement.close(); } catch (Throwable close) { error.addSuppressed(close); }
            throw error;
        }
    }

    public int update(String sql, Binder binder) throws SQLException {
        try (PreparedStatement statement = prepare(sql, binder)) {
            return statement.executeUpdate();
        }
    }

    /** Executes batched DML on a single PreparedStatement in chunks of up to 256 rows. */
    public <T> int updateBatch(String sql, List<T> items, BatchBinder<T> binder) throws SQLException {
        if (items == null || items.isEmpty()) return 0;
        if (!active || owner != Thread.currentThread())
            throw new IllegalStateException("JdbcSession is valid only on its transaction callback thread");
        int total = 0;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(timeoutSeconds);
            int pending = 0;
            for (int i = 0; i < items.size(); i++) {
                binder.bind(statement, items.get(i));
                statement.addBatch();
                if (++pending == 256) {
                    total += sumBatchCounts(statement.executeBatch());
                    pending = 0;
                }
            }
            if (pending > 0) {
                total += sumBatchCounts(statement.executeBatch());
            }
        }
        return total;
    }

    public static int sumBatchCounts(int[] counts) {
        int sum = 0;
        for (int count : counts) {
            if (count > 0) sum += count;
            else if (count == java.sql.Statement.SUCCESS_NO_INFO) sum += 1;
        }
        return sum;
    }

    public <T> T queryOne(String sql, Binder binder, Mapper<T> mapper, T missing) throws SQLException {
        try (PreparedStatement statement = prepare(sql, binder)) {
            statement.setMaxRows(1);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? mapper.map(rows) : missing;
            }
        }
    }

    public <T> List<T> query(String sql, Binder binder, Mapper<T> mapper, int maxRows) throws SQLException {
        if (maxRows < 1) throw new IllegalArgumentException("maxRows must be positive");
        try (PreparedStatement statement = prepare(sql, binder)) {
            statement.setMaxRows(maxRows);
            try (ResultSet rows = statement.executeQuery()) {
                List<T> result = new ArrayList<>(Math.min(maxRows, 64));
                while (rows.next()) result.add(mapper.map(rows));
                return result;
            }
        }
    }

    /** Binds column ordinals once per ResultSet before iterating rows. */
    public <T> List<T> queryMapped(String sql, Binder binder, MapperFactory<T> mapperFactory, int maxRows) throws SQLException {
        if (maxRows < 1) throw new IllegalArgumentException("maxRows must be positive");
        try (PreparedStatement statement = prepare(sql, binder)) {
            statement.setMaxRows(maxRows);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return new ArrayList<>(0);
                Mapper<T> mapper = mapperFactory.bind(rows);
                List<T> result = new ArrayList<>(Math.min(maxRows, 64));
                do {
                    result.add(mapper.map(rows));
                } while (rows.next());
                return result;
            }
        }
    }

    /** Cursor is closed even when the sink fails or cancels. No intermediate List. */
    public <T> long forEach(String sql, Binder binder, Mapper<T> mapper, int fetchSize,
                           RowSink<T> sink) throws Exception {
        if (fetchSize < 1) throw new IllegalArgumentException("fetchSize must be positive");
        try (PreparedStatement statement = prepare(sql, binder)) {
            statement.setFetchSize(fetchSize);
            try (ResultSet rows = statement.executeQuery()) {
                long count = 0;
                while (rows.next()) {
                    if (!sink.accept(mapper.map(rows))) break;
                    count++;
                }
                return count;
            }
        }
    }

    /** Cursor with one-time per-ResultSet ordinal binding. No intermediate List. */
    public <T> long forEachMapped(String sql, Binder binder, MapperFactory<T> mapperFactory, int fetchSize,
                                  RowSink<T> sink) throws Exception {
        if (fetchSize < 1) throw new IllegalArgumentException("fetchSize must be positive");
        try (PreparedStatement statement = prepare(sql, binder)) {
            statement.setFetchSize(fetchSize);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return 0;
                Mapper<T> mapper = mapperFactory.bind(rows);
                long count = 0;
                do {
                    if (!sink.accept(mapper.map(rows))) break;
                    count++;
                } while (rows.next());
                return count;
            }
        }
    }

    void invalidate() { active = false; }

    private PreparedStatement prepare(String sql, Binder binder) throws SQLException {
        if (!active || owner != Thread.currentThread())
            throw new IllegalStateException("JdbcSession is valid only on its transaction callback thread");
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            statement.setQueryTimeout(timeoutSeconds);
            binder.bind(statement);
            return statement;
        } catch (Throwable error) {
            try { statement.close(); } catch (Throwable close) { error.addSuppressed(close); }
            throw error;
        }
    }

    @FunctionalInterface public interface Binder {
        Binder NONE = new Binder() {
            @Override public void bind(PreparedStatement statement) {}
        };
        void bind(PreparedStatement statement) throws SQLException;
    }
    @FunctionalInterface public interface BatchBinder<T> {
        void bind(PreparedStatement statement, T item) throws SQLException;
    }
    @FunctionalInterface public interface Mapper<T> { T map(ResultSet row) throws SQLException; }
    @FunctionalInterface public interface MapperFactory<T> { Mapper<T> bind(ResultSet rows) throws SQLException; }
    @FunctionalInterface public interface RowSink<T> { boolean accept(T row) throws Exception; }
}
