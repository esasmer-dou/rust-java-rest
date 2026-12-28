package com.reactor.rust.jdbc;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Marks an interface for compile-time zero-reflection JDBC implementation generation. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.CLASS)
public @interface JdbcRepository {
    String name() default "";
}
