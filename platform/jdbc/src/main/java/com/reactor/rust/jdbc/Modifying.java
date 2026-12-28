package com.reactor.rust.jdbc;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Marks a {@link Query} method as an INSERT, UPDATE, or DELETE statement. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.CLASS)
public @interface Modifying {}
