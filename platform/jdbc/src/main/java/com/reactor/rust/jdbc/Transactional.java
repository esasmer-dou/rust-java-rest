package com.reactor.rust.jdbc;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Compile-time transaction boundary without dynamic proxies, ByteBuddy, or reflection.
 * Processed at build time by {@code JdbcRepositoryProcessor} into a direct wrapper class.
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.CLASS)
public @interface Transactional {
    boolean readOnly() default false;

    int timeoutSeconds() default 15;

    /** JDBC Connection isolation level (0 = pool/database default). */
    int isolation() default 0;
}
