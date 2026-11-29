package com.reactor.rust.annotations;

import java.lang.annotation.*;

/**
 * Annotation to bind a method parameter to the body of the web request.
 *
 * DTO bodies are deserialized using DSL-JSON. A byte[] body is Java-owned.
 * Synchronous native dispatch lends a read-only ByteBuffer body whose storage
 * is valid only until dispatch returns, including synchronous response writing.
 * It must not escape into a callback, stored field, or deferred producer unless
 * {@link #maxRetainedBytes()} is explicitly enabled. duplicate()/slice() do not
 * extend native memory lifetime.
 *
 * CompletionStage routes receive a Java-owned JNI byte[] by default (wrapped
 * for ByteBuffer parameters). Keeping that body in
 * a callback is safe, including cancellation and late completion. The default
 * Java-owned heap view remains writable; copy-on-retain views are read-only. Output
 * buffers remain synchronous-only and must never be retained.
 * Direct binding to a CompletionStage route rejects non-empty ByteBuffer input
 * unless maxRetainedBytes explicitly requests a bounded Java-owned copy. It does
 * not establish an asynchronous native lease.
 * {@link #scopedNativeDecode()} instead allows initial DTO decoding within a
 * synchronous native borrow; only the decoded heap DTO reaches the handler.
 *
 * Example:
 * <pre>
 * {@code
 * @PostMapping("/orders")
 * public ResponseEntity<Order> createOrder(@RequestBody @Valid OrderRequest request) { ... }
 * }
 * </pre>
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface RequestBody {
    /**
     * Whether the body is required.
     * If true and body is empty, throws BadRequestException.
     */
    boolean required() default true;

    /**
     * Opt-in copy-on-retain for ByteBuffer parameters only. A positive value
     * bounds the accepted body bytes and copies synchronous native input into
     * Java-owned storage before invocation. Already Java-owned async input is
     * reused without another payload copy. Zero keeps the borrowed sync path;
     * negative values and non-ByteBuffer use fail at build/startup. Exceeding
     * this binding limit is a BadRequestException; transport limits still apply.
     */
    int maxRetainedBytes() default 0;

    /**
     * Opt-in synchronous native-input decoding for a concrete DTO on a CompletionStage
     * route. Only the heap-owned decoded DTO reaches the handler. Raw arrays, buffers,
     * streams and synchronous routes are unsupported. Body guards keep the heap path.
     * The independent native capability is selected at startup; older libraries keep
     * the heap path. ABI 29 stays unchanged. This is not a retained native body lease.
     */
    boolean scopedNativeDecode() default false;
}
