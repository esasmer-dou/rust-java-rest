package com.reactor.rust.bridge;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class AsyncResponseCompletionsTest {
    @Test void customFutureObservationNeverSwitchesToHandle() {
        for (boolean mapped : new boolean[]{false, true}) {
            for (boolean ready : new boolean[]{false, true}) {
                var registrations = new AtomicInteger();
                var deliveries = new AtomicInteger();
                var observed = new java.util.concurrent.atomic.AtomicReference<String>();
                var source = new CompletableFuture<String>() {
                    @Override public <U> CompletableFuture<U> handle(
                            java.util.function.BiFunction<? super String, Throwable, ? extends U> action) {
                        throw new AssertionError("Custom observation contract must stay on whenComplete");
                    }
                    @Override public CompletableFuture<String> whenComplete(
                            java.util.function.BiConsumer<? super String, ? super Throwable> action) {
                        registrations.incrementAndGet();
                        return super.whenComplete(action);
                    }
                };
                var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
                    observed.set(frame);
                    deliveries.incrementAndGet();
                });
                if (ready) source.complete("owned");
                if (mapped) bridge.observeMapped(1, source, (frame, error) -> frame);
                else bridge.observe(1, source);
                if (!ready) source.complete("owned");
                assertEquals(1, registrations.get());
                assertEquals(1, deliveries.get());
                assertEquals("owned", observed.get());
            }
        }
    }

    @Test void racingFailureAndCancellationNeverRetryOrMutateTheSource() throws Exception {
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            for (boolean mapped : new boolean[]{false, true}) {
                for (boolean cancelled : new boolean[]{false, true}) {
                    for (int i = 0; i < 256; i++) {
                        var source = new CompletableFuture<String>();
                        var failure = cancelled ? new CancellationException("cancelled")
                                : new IllegalArgumentException("business failure");
                        var sinkFailure = new IllegalStateException("ownership already transferred");
                        var deliveries = new AtomicInteger();
                        var observedError = new java.util.concurrent.atomic.AtomicReference<Throwable>();
                        var observedFrame = new java.util.concurrent.atomic.AtomicReference<String>();
                        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
                            observedFrame.set(frame);
                            if (!mapped) observedError.set(error);
                            deliveries.incrementAndGet();
                            throw sinkFailure;
                        });
                        var task = executor.submit(() -> source.completeExceptionally(failure));
                        if (mapped) bridge.observeMapped(1, source, (frame, error) -> {
                            observedError.set(error);
                            return "mapped failure";
                        });
                        else bridge.observe(1, source);
                        task.get();
                        assertEquals(1, deliveries.get());
                        assertSame(failure, observedError.get());
                        assertEquals(mapped ? "mapped failure" : null, observedFrame.get());
                        assertEquals(0, failure.getSuppressed().length);
                        assertEquals(cancelled, source.isCancelled());
                        if (cancelled) assertSame(failure, assertThrows(CancellationException.class, source::join));
                        else assertSame(failure, assertThrows(CompletionException.class, source::join).getCause());
                    }
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test void observerFailureDoesNotMutateTheBusinessFailure() {
        for (boolean ready : new boolean[]{false, true}) {
            var businessFailure = new IllegalArgumentException("business failure");
            var source = new CompletableFuture<String>();
            var calls = new AtomicInteger();
            var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
                assertSame(businessFailure, error);
                assertNull(frame);
                calls.incrementAndGet();
                throw new IllegalStateException("sink failed after taking ownership");
            });
            if (ready) source.completeExceptionally(businessFailure);
            assertDoesNotThrow(() -> bridge.observe(7, source));
            if (!ready) source.completeExceptionally(businessFailure);
            assertEquals(1, calls.get());
            assertEquals(0, businessFailure.getSuppressed().length);
            assertSame(businessFailure, assertThrows(CompletionException.class, source::join).getCause());
        }
    }

    @Test void mappedObserverFailureDoesNotMutateTheBusinessFailure() {
        for (boolean ready : new boolean[]{false, true}) {
            var businessFailure = new IllegalArgumentException("business failure");
            var source = new CompletableFuture<String>();
            var calls = new AtomicInteger();
            var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
                assertEquals("mapped failure", frame);
                assertNull(error);
                calls.incrementAndGet();
                throw new IllegalStateException("sink failed after taking ownership");
            });
            if (ready) source.completeExceptionally(businessFailure);
            assertDoesNotThrow(() -> bridge.observeMapped(7, source, (value, error) -> {
                assertSame(businessFailure, error);
                return "mapped failure";
            }));
            if (!ready) source.completeExceptionally(businessFailure);
            assertEquals(1, calls.get());
            assertEquals(0, businessFailure.getSuppressed().length);
        }
    }

    @Test void readyMappedCompletionPreservesNullAndRequestId() {
        var calls = new AtomicInteger();
        var observedId = new java.util.concurrent.atomic.AtomicLong();
        var observedFrame = new java.util.concurrent.atomic.AtomicReference<String>();
        var observedError = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
            observedId.set(id);
            observedFrame.set(frame);
            observedError.set(error);
            calls.incrementAndGet();
        });
        bridge.observeMapped(Long.MAX_VALUE, CompletableFuture.completedFuture(null), (value, error) -> {
            assertNull(value);
            assertNull(error);
            return "null-result";
        });
        assertEquals(1, calls.get());
        assertEquals(Long.MAX_VALUE, observedId.get());
        assertEquals("null-result", observedFrame.get());
        assertNull(observedError.get());
    }

    @Test void readyMappedEncoderAndSinkFailuresNeverRetryOwnership() {
        for (boolean failEncoder : new boolean[]{false, true}) {
            var calls = new AtomicInteger();
            var failure = new IllegalArgumentException("encoding failure");
            var observedFrame = new java.util.concurrent.atomic.AtomicReference<String>();
            var observedError = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
                calls.incrementAndGet();
                observedFrame.set(frame);
                observedError.set(error);
                throw new IllegalStateException("sink already took ownership");
            });
            assertDoesNotThrow(() -> bridge.observeMapped(7, CompletableFuture.completedFuture("owned"),
                    (value, error) -> { if (failEncoder) throw failure; return value; }));
            assertEquals(1, calls.get());
            assertEquals(failEncoder ? null : "owned", observedFrame.get());
            assertSame(failEncoder ? failure : null, observedError.get());
        }
    }

    @Test void readyCustomFutureKeepsItsObservationContract() {
        var observed = new AtomicInteger();
        var source = new CompletableFuture<String>() {
            @Override public CompletableFuture<String> whenComplete(
                    java.util.function.BiConsumer<? super String, ? super Throwable> action) {
                observed.incrementAndGet();
                return super.whenComplete(action);
            }
        };
        source.complete("ready");
        var calls = new AtomicInteger();
        var bridge = new AsyncResponseCompletions<String>((id, value, error) -> calls.incrementAndGet());
        bridge.observeMapped(1, source, (value, error) -> value);
        assertEquals(1, observed.get());
        assertEquals(1, calls.get());
    }

    @Test void alreadyFailedOrCancelledMappedSourcesKeepTheirOriginalFailure() {
        var failure = new IllegalArgumentException("business failure");
        var cancelled = new CompletableFuture<String>();
        cancelled.cancel(false);
        var failures = new ArrayList<Throwable>();
        var frames = new ArrayList<String>();
        var sinkErrors = new ArrayList<Throwable>();
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
            frames.add(frame);
            sinkErrors.add(error);
        });
        for (var source : java.util.List.of(CompletableFuture.<String>failedFuture(failure), cancelled)) {
            bridge.observeMapped(1, source, (value, error) -> {
                failures.add(error);
                return "mapped-error";
            });
        }
        assertSame(failure, failures.get(0));
        assertInstanceOf(CancellationException.class, failures.get(1));
        assertEquals(java.util.List.of("mapped-error", "mapped-error"), frames);
        assertTrue(sinkErrors.stream().allMatch(java.util.Objects::isNull));
    }

    @Test void racingMappedCompletionIsDeliveredExactlyOnce() throws Exception {
        var calls = new AtomicInteger();
        var invalid = new AtomicInteger();
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
            if (!"ready".equals(frame) || error != null) invalid.incrementAndGet();
            calls.incrementAndGet();
        });
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < 1000; i++) {
                var source = new CompletableFuture<String>();
                var task = executor.submit(() -> source.complete("ready"));
                bridge.observeMapped(i, source, (value, error) -> value);
                task.get();
            }
        } finally {
            executor.shutdownNow();
        }
        assertEquals(1000, calls.get());
        assertEquals(0, invalid.get());
    }

    @Test void mappedCompletionObservesStageWithoutCreatingATransferFuture() {
        var results = new ArrayList<String>();
        var source = new CompletableFuture<Integer>() {
            @Override public CompletableFuture<Integer> toCompletableFuture() {
                throw new AssertionError("No transfer future is needed for native dispatch");
            }
        };
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
            assertEquals(31, id);
            assertNull(error);
            results.add(frame);
        });
        bridge.observeMapped(31, source, (value, error) -> "value=" + value);
        assertTrue(results.isEmpty());
        assertTrue(source.complete(42));
        assertFalse(source.complete(43));
        assertEquals(java.util.List.of("value=42"), results);
    }

    @Test void mappedFailureAndCancellationPreserveTheSourceOutcome() {
        for (boolean cancel : new boolean[]{false, true}) {
            var source = new CompletableFuture<String>();
            var failure = new IllegalArgumentException("business failure");
            var errors = new ArrayList<Throwable>();
            var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
                assertNull(frame);
                errors.add(error);
            });
            bridge.observeMapped(1, source, (value, error) -> {
                throw (RuntimeException) error;
            });
            if (cancel) source.cancel(false); else source.completeExceptionally(failure);
            assertEquals(1, errors.size());
            if (cancel) assertInstanceOf(CancellationException.class, errors.getFirst());
            else assertSame(failure, errors.getFirst());
        }
    }

    @Test void failedSinkIsNeverCalledTwiceAfterTakingOwnership() {
        var calls = new AtomicInteger();
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
            calls.incrementAndGet();
            throw new IllegalStateException("sink already took ownership");
        });
        var source = new CompletableFuture<String>();
        bridge.observeMapped(1, source, (value, error) -> value);
        assertTrue(source.complete("owned"));
        assertEquals(1, calls.get());
        assertEquals("owned", source.join());
    }

    @Test void mappedLateFrameStillReachesExpiredOwnerExactlyOnce() {
        var owner = new AtomicBoolean(true);
        var released = new AtomicInteger();
        var source = new CompletableFuture<String>();
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
            assertFalse(owner.get());
            assertEquals("late", frame);
            released.incrementAndGet();
        });
        bridge.observeMapped(Long.MAX_VALUE, source.minimalCompletionStage(), (value, error) -> value);
        owner.set(false);
        assertFalse(source.isDone());
        source.complete("late");
        assertFalse(source.complete("duplicate"));
        assertEquals(1, released.get());
    }

    @Test void immediateCompletionPreservesResultAndFailure() {
        var results = new ArrayList<Object>();
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> results.add(error == null ? frame : error));
        bridge.observe(1, CompletableFuture.completedFuture("ok"));
        var failure = new IllegalArgumentException("invalid");
        bridge.observe(2, CompletableFuture.failedFuture(failure));
        assertEquals(java.util.List.of("ok", failure), results);
    }

    @Test void readyFrameCompletionPreservesNullAndNeverRetriesTheSink() {
        var calls = new AtomicInteger();
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
            assertEquals(Long.MAX_VALUE, id);
            assertNull(frame);
            assertNull(error);
            calls.incrementAndGet();
            throw new IllegalStateException("Ownership may already be transferred");
        });
        assertDoesNotThrow(() -> bridge.observe(Long.MAX_VALUE, CompletableFuture.completedFuture(null)));
        assertEquals(1, calls.get());
        assertDoesNotThrow(() -> bridge.complete(Long.MAX_VALUE, null));
        assertEquals(2, calls.get());
    }

    @Test void readyCustomFrameFutureRetainsItsObservationContract() {
        var registrations = new AtomicInteger();
        var deliveries = new AtomicInteger();
        var source = new CompletableFuture<String>() {
            @Override public CompletableFuture<String> whenComplete(
                    java.util.function.BiConsumer<? super String, ? super Throwable> action) {
                registrations.incrementAndGet();
                return super.whenComplete(action);
            }
        };
        source.complete("ready");
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
            assertEquals("ready", frame);
            deliveries.incrementAndGet();
        });
        bridge.observe(11, source);
        assertEquals(1, registrations.get());
        assertEquals(1, deliveries.get());
    }

    @Test void failedAndCancelledFrameSourcesPreserveTheOriginalThrowable() {
        var failures = new ArrayList<Throwable>();
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> failures.add(error));
        var failure = new CompletionException(new IllegalStateException("original"));
        var cancellation = new CancellationException("cancelled");
        bridge.observe(1, CompletableFuture.failedFuture(failure));
        bridge.observe(2, CompletableFuture.failedFuture(cancellation));
        assertSame(failure, failures.get(0));
        assertSame(cancellation, failures.get(1));
    }

    @Test void expiredNativeOwnerStillReceivesLateFrameForCleanup() {
        var nativeOwner = new AtomicBoolean(true);
        var released = new ArrayList<String>();
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
            assertEquals(7, id);
            assertFalse(nativeOwner.get());
            released.add(frame);
        });
        var source = new CompletableFuture<String>();
        bridge.observe(7, source);
        nativeOwner.set(false);
        assertFalse(source.isDone(), "Only Rust expires the HTTP request, not the source frame future");
        source.complete("late-native-frame");
        assertEquals(java.util.List.of("late-native-frame"), released);
        assertFalse(source.complete("duplicate"));
    }

    @Test void cancellationAndLongRequestIdAreForwardedUnchanged() {
        var errors = new ArrayList<Throwable>();
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> {
            assertEquals(Long.MAX_VALUE, id);
            errors.add(error);
        });
        var source = new CompletableFuture<String>();
        bridge.observe(Long.MAX_VALUE, source);
        source.cancel(false);
        assertEquals(1, errors.size());
        assertInstanceOf(CancellationException.class, errors.getFirst());
    }

    @Test void pendingCallsNeedNoJavaRequestRegistryOrDeadlineOwner() {
        var results = new ArrayList<Long>();
        var bridge = new AsyncResponseCompletions<String>((id, frame, error) -> results.add(id));
        var calls = new ArrayList<CompletableFuture<String>>();
        for (int id = 1; id <= 128; id++) {
            var source = new CompletableFuture<String>();
            calls.add(source);
            bridge.observe(id, source);
        }
        assertTrue(results.isEmpty());
        for (var source : calls) source.complete("ok");
        assertEquals(128, results.size());
        assertEquals(1, java.util.Arrays.stream(AsyncResponseCompletions.class.getDeclaredFields())
                        .filter(field -> !java.lang.reflect.Modifier.isStatic(field.getModifiers())).count(),
                "The Java bridge only holds its completion sink, not another pending registry or timer");
    }
}
