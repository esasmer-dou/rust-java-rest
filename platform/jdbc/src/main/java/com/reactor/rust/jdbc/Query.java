package com.reactor.rust.jdbc;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Declares a compile-time validated SQL query with named {@code :param} placeholders. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.CLASS)
public @interface Query {
    String value();

    int maxRows() default 1_000;

    int timeoutSeconds() default 15;
}
