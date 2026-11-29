package com.reactor.rust.annotations;

import java.lang.annotation.*;

/**
 * Annotation to bind a method parameter to an HTTP cookie.
 *
 * Example:
 * <pre>
 * {@code
 * @GetMapping("/profile")
 * public ResponseEntity<User> getProfile(@CookieValue("session") String sessionId) { ... }
 * }
 * </pre>
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface CookieValue {
    /**
     * Name of the cookie to bind to.
     */
    String value();

    /**
     * Whether the cookie is required.
     * Optional primitive parameters need a non-empty defaultValue. Use a boxed
     * type such as Integer to receive null when no cookie is supplied.
     */
    boolean required() default false;

    /**
     * Default value if cookie is not provided. A non-empty default satisfies
     * the required check; an explicitly empty cookie is not replaced.
     */
    String defaultValue() default "";
}
