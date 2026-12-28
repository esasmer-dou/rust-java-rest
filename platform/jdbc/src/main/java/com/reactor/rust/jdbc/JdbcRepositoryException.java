package com.reactor.rust.jdbc;

import java.sql.SQLException;

/** Unchecked data access exception wrapping SQL failures from generated repositories. */
public final class JdbcRepositoryException extends RuntimeException {
    private final String sqlState;
    private final int vendorCode;

    public JdbcRepositoryException(String message, SQLException cause) {
        super(message, cause);
        this.sqlState = cause == null ? null : cause.getSQLState();
        this.vendorCode = cause == null ? 0 : cause.getErrorCode();
    }

    public JdbcRepositoryException(String message, Throwable cause) {
        super(message, cause);
        this.sqlState = null;
        this.vendorCode = 0;
    }

    public String sqlState() {
        return sqlState;
    }

    public int vendorCode() {
        return vendorCode;
    }
}
