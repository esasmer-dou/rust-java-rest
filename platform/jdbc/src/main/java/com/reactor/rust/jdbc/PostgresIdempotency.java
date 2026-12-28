package com.reactor.rust.jdbc;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Objects;

/** Durable local-DB command deduplication. Install the schema through a migration. */
public final class PostgresIdempotency {
    public static final String SCHEMA = """
            CREATE TABLE reactor_command_result (
              scope varchar(160) NOT NULL, request_key varchar(160) NOT NULL,
              digest bytea NOT NULL CHECK (octet_length(digest) = 32),
              result bytea, expires_at timestamptz NOT NULL,
              PRIMARY KEY(scope, request_key))
            """;
    public static final String EXPIRY_INDEX =
            "CREATE INDEX reactor_command_result_expiry ON reactor_command_result(expires_at)";
    private final JdbcTransactions transactions;
    private final JdbcTransactions.Options options;
    private final long retentionMillis;
    private final int maxResultBytes;

    public PostgresIdempotency(JdbcTransactions transactions, int timeoutSeconds,
                               long retentionMillis, int maxResultBytes) {
        this.transactions = Objects.requireNonNull(transactions);
        this.options = JdbcTransactions.Options.write(timeoutSeconds);
        if (retentionMillis < 1 || maxResultBytes < 1 || maxResultBytes > 1_048_576)
            throw new IllegalArgumentException("Positive retention and maxResultBytes <= 1048576 required");
        this.retentionMillis = retentionMillis;
        this.maxResultBytes = maxResultBytes;
    }

    /** digest is SHA-256 of canonical business input; scope includes tenant and operation version. */
    public byte[] execute(String scope, String key, byte[] digest, Command command) throws Exception {
        requireKey(scope, "scope");
        requireKey(key, "key");
        if (digest == null || digest.length != 32) throw new IllegalArgumentException("SHA-256 digest required");
        Objects.requireNonNull(command);
        byte[] stableDigest = digest.clone();
        JdbcTransactions.ManagedTx tx = transactions.openManaged(options);
        try {
            JdbcSession session = tx.session();
            int claimed;
            try (PreparedStatement stmt = session.openStatement(
                    "INSERT INTO reactor_command_result(scope,request_key,digest,expires_at) "
                            + "VALUES(?,?,?,clock_timestamp() + (? * interval '1 millisecond')) "
                            + "ON CONFLICT (scope, request_key) DO UPDATE SET digest=EXCLUDED.digest, result=NULL, "
                            + "expires_at=EXCLUDED.expires_at WHERE reactor_command_result.expires_at <= clock_timestamp()")) {
                stmt.setString(1, scope);
                stmt.setString(2, key);
                stmt.setBytes(3, stableDigest);
                stmt.setLong(4, retentionMillis);
                claimed = stmt.executeUpdate();
            }
            byte[] result;
            if (claimed == 0) {
                byte[] storedDigest = null;
                byte[] storedResult = null;
                try (PreparedStatement stmt = session.openStatement(
                        "SELECT digest,result FROM reactor_command_result WHERE scope=? AND request_key=? FOR UPDATE")) {
                    stmt.setMaxRows(1);
                    stmt.setString(1, scope);
                    stmt.setString(2, key);
                    try (ResultSet rows = stmt.executeQuery()) {
                        if (rows.next()) {
                            storedDigest = rows.getBytes(1);
                            storedResult = rows.getBytes(2);
                        }
                    }
                }
                if (storedResult == null) {
                    throw new IllegalStateException("Command result is unavailable; retry using the same key");
                }
                if (!constantTimeEquals(storedDigest, stableDigest)) throw new KeyConflictException();
                result = storedResult;
            } else {
                result = Objects.requireNonNull(command.execute(session), "command result");
                if (result.length > maxResultBytes) throw new IllegalArgumentException("Command result exceeds maxResultBytes");
                try (PreparedStatement stmt = session.openStatement(
                        "UPDATE reactor_command_result SET result=?, expires_at=clock_timestamp() + (? * interval '1 millisecond') WHERE scope=? AND request_key=?")) {
                    stmt.setBytes(1, result);
                    stmt.setLong(2, retentionMillis);
                    stmt.setString(3, scope);
                    stmt.setString(4, key);
                    stmt.executeUpdate();
                }
            }
            tx.commit();
            return result;
        } catch (Throwable error) {
            tx.recordFailure(error);
            throw error;
        } finally {
            tx.finish();
        }
    }

    /** Run from an existing maintenance scheduler; no thread is created by this library. */
    public int deleteExpired(int batchSize) throws Exception {
        if (batchSize < 1 || batchSize > 10_000) throw new IllegalArgumentException("batchSize must be 1..10000");
        JdbcTransactions.ManagedTx tx = transactions.openManaged(options);
        try {
            int deleted;
            try (PreparedStatement stmt = tx.session().openStatement(
                    "DELETE FROM reactor_command_result WHERE (scope,request_key) IN "
                            + "(SELECT scope,request_key FROM reactor_command_result WHERE expires_at <= clock_timestamp() "
                            + "ORDER BY expires_at LIMIT ? FOR UPDATE SKIP LOCKED)")) {
                stmt.setInt(1, batchSize);
                deleted = stmt.executeUpdate();
            }
            tx.commit();
            return deleted;
        } catch (Throwable error) {
            tx.recordFailure(error);
            throw error;
        } finally {
            tx.finish();
        }
    }

    private static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == b) return true;
        if (a == null || b == null || a.length != b.length) return false;
        int diff = 0;
        for (int i = 0; i < a.length; i++) {
            diff |= (a[i] ^ b[i]);
        }
        return diff == 0;
    }

    private static void requireKey(String value, String name) {
        if (value == null || value.isBlank() || value.length() > 160)
            throw new IllegalArgumentException(name + " must contain 1..160 characters");
    }
    @FunctionalInterface public interface Command { byte[] execute(JdbcSession session) throws Exception; }
    public static final class KeyConflictException extends RuntimeException {
        public KeyConflictException() { super("Idempotency key was already used with different input"); }
    }
}
