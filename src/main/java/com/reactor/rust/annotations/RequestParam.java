package com.reactor.rust.annotations;

import java.lang.annotation.*;

/**
 * Annotation to bind a method parameter to a web request parameter.
 *
 * Example:
 * <pre>
 * {@code
 * @GetMapping("/orders")
 * public ResponseEntity<List<Order>> searchOrders(
 *     @RequestParam(value = "status", required = false) String status,
 *     @RequestParam(value = "page", defaultValue = "1") int page
 * ) { ... }
 * }
 * </pre>
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface RequestParam {
    /**
     * Name of the request parameter to bind to.
     */
    String value();

    /**
     * Whether the parameter is required.
     * If true and the parameter is missing without a non-empty default,
     * throws BadRequestException.
     * Optional primitive parameters need a non-empty defaultValue. Use a boxed
     * type such as Integer to receive null when no value is supplied.
     */
    boolean required() default true;

    /**
     * Default value if parameter is not provided.
     * A non-empty default satisfies the required check. An explicitly empty
     * request value is not replaced by the default.
     */
    String defaultValue() default "";
}
