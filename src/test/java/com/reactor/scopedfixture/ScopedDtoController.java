package com.reactor.scopedfixture;

import com.reactor.rust.annotations.MaxRequestBodySize;
import com.reactor.rust.annotations.PostMapping;
import com.reactor.rust.annotations.RequestBody;
import com.reactor.rust.annotations.RestController;
import com.reactor.rust.annotations.Valid;
import com.reactor.rust.bridge.ScopedDtoRequest;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;

/** Isolated generated-startup fixture, not an application sample or default route. */
@RestController("/scoped-fixture")
public final class ScopedDtoController {
    public record Pending(ScopedDtoRequest dto, CompletableFuture<String> result) {}

    public final ArrayBlockingQueue<Pending> pending = new ArrayBlockingQueue<>(4);
    public final AtomicInteger scopedCalls = new AtomicInteger();
    public final AtomicInteger guardedCalls = new AtomicInteger();
    public final AtomicInteger failCalls = new AtomicInteger();

    @PostMapping("/scoped")
    @MaxRequestBodySize(65536)
    public CompletionStage<String> scoped(@RequestBody(scopedNativeDecode = true) @Valid ScopedDtoRequest dto) {
        scopedCalls.incrementAndGet();
        return defer(dto);
    }

    @PostMapping("/guarded/{store}")
    @MaxRequestBodySize(65536)
    public CompletionStage<String> guarded(@RequestBody(scopedNativeDecode = true) ScopedDtoRequest dto) {
        guardedCalls.incrementAndGet();
        return defer(dto);
    }

    @PostMapping("/legacy")
    public CompletionStage<String> legacy(@RequestBody ScopedDtoRequest dto) {
        return CompletableFuture.completedFuture(dto.name());
    }

    @PostMapping("/optional")
    public CompletionStage<String> optional(
            @RequestBody(scopedNativeDecode = true, required = false) ScopedDtoRequest dto) {
        return CompletableFuture.completedFuture(dto == null ? "empty" : dto.name());
    }

    @PostMapping("/fail")
    public CompletionStage<String> fail(@RequestBody(scopedNativeDecode = true) ScopedDtoRequest dto) {
        failCalls.incrementAndGet();
        throw new IllegalStateException("injected scoped business failure");
    }

    @PostMapping("/cancelled")
    public CompletionStage<String> cancelled(@RequestBody(scopedNativeDecode = true) ScopedDtoRequest dto) {
        var future = new CompletableFuture<String>();
        future.cancel(false);
        return future;
    }

    @PostMapping("/timeout")
    public CompletionStage<String> timeout(@RequestBody(scopedNativeDecode = true) ScopedDtoRequest dto) {
        return defer(dto);
    }

    private CompletionStage<String> defer(ScopedDtoRequest dto) {
        var future = new CompletableFuture<String>();
        if (!pending.offer(new Pending(dto, future))) throw new IllegalStateException("fixture pending limit");
        return future;
    }
}
