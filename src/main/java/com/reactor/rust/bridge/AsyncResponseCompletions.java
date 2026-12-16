package com.reactor.rust.bridge;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/** Forwards every completion, including late owned frames, to the native request owner. */
final class AsyncResponseCompletions<T> {
    private static final Object INCOMPLETE = new Object();
    private final Completion<T> completion;

    AsyncResponseCompletions(Completion<T> completion) {
        this.completion = Objects.requireNonNull(completion, "completion");
    }

    @SuppressWarnings("unchecked")
    void observe(long requestId, CompletableFuture<T> source) {
        Objects.requireNonNull(source, "source");
        if (source.getClass() == CompletableFuture.class && !source.isCompletedExceptionally()) {
            Object frame;
            try {
                frame = ((CompletableFuture<Object>) source).getNow(INCOMPLETE);
            } catch (CompletionException | CancellationException failure) {
                observePending(requestId, source);
                return;
            }
            if (frame != INCOMPLETE) {
                @SuppressWarnings("unchecked") T ready = (T) frame;
                complete(requestId, ready);
                return;
            }
        }
        observePending(requestId, source);
    }

    void complete(long requestId, T frame) {
        try {
            completion.accept(requestId, frame, null);
        } catch (Throwable sinkFailure) {
            // Match the discarded whenComplete stage; ownership must never be retried.
        }
    }

    private void observePending(long requestId, CompletableFuture<T> source) {
        // Rust owns the deadline and bounded request registry. A second Java
        // timeout must not consume a late frame before native cleanup sees it.
        if (source.getClass() == CompletableFuture.class && source.isCompletedExceptionally()) {
            // Discard the observer result, not another copy of the source outcome.
            // A sink failure must not be suppressed onto the business exception.
            source.handle((frame, error) -> {
                completion.accept(requestId, frame, error);
                return null;
            });
        } else if (source.getClass() == CompletableFuture.class) {
            source.whenComplete((frame, error) -> completeObserved(requestId, frame, error));
        } else {
            source.whenComplete((frame, error) -> completion.accept(requestId, frame, error));
        }
    }

    <R> void observeMapped(long requestId, CompletionStage<R> source,
            BiFunction<? super R, Throwable, ? extends T> encoder) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(encoder, "encoder");
        if (observeReadyMapped(requestId, source, encoder)) return;
        if (source.getClass() == CompletableFuture.class
                && ((CompletableFuture<?>) source).isCompletedExceptionally()) {
            source.handle((result, error) -> {
                completeMapped(requestId, result, error, encoder);
                return null;
            });
        } else if (source.getClass() == CompletableFuture.class) {
            source.whenComplete((result, error) -> {
                try {
                    completeMapped(requestId, result, error, encoder);
                } catch (Throwable sinkFailure) {
                    // A discarded observer must not mutate the business failure.
                }
            });
        } else {
            source.whenComplete((result, error) -> completeMapped(requestId, result, error, encoder));
        }
    }

    private void completeObserved(long requestId, T frame, Throwable error) {
        try {
            completion.accept(requestId, frame, error);
        } catch (Throwable sinkFailure) {
            // Ownership may already have moved; never retry or suppress onto error.
        }
    }

    @SuppressWarnings("unchecked")
    private <R> boolean observeReadyMapped(long requestId, CompletionStage<R> source,
            BiFunction<? super R, Throwable, ? extends T> encoder) {
        // Custom stages retain their whenComplete semantics. getNow is one
        // non-blocking read; a racing completion falls back to normal registration.
        if (source.getClass() != CompletableFuture.class) return false;
        if (((CompletableFuture<?>) source).isCompletedExceptionally()) return false;
        Object result;
        try {
            result = ((CompletableFuture<Object>) source).getNow(INCOMPLETE);
        } catch (CompletionException | CancellationException failure) {
            return false;
        }
        if (result == INCOMPLETE) return false;
        try {
            completeMapped(requestId, (R) result, null, encoder);
        } catch (Throwable sinkFailure) {
            // whenComplete previously stored sink failure in its discarded stage.
            // Never re-enter dispatch's error handler after ownership was transferred.
        }
        return true;
    }

    private <R> void completeMapped(long requestId, R result, Throwable error,
            BiFunction<? super R, Throwable, ? extends T> encoder) {
        T frame;
        try {
            frame = encoder.apply(result, error);
        } catch (Throwable failure) {
            completion.accept(requestId, null, failure);
            return;
        }
        // Do not retry a failed sink: it may already have transferred ownership.
        completion.accept(requestId, frame, null);
    }

    <C, R> void observeMapped(long requestId, CompletionStage<R> source, C context,
            ContextEncoder<C, ? super R, T> encoder) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(encoder, "encoder");
        if (observeReadyMappedContext(requestId, source, context, encoder)) return;
        if (source.getClass() == CompletableFuture.class
                && ((CompletableFuture<?>) source).isCompletedExceptionally()) {
            source.handle((result, error) -> {
                completeMappedContext(requestId, result, error, context, encoder);
                return null;
            });
        } else if (source.getClass() == CompletableFuture.class) {
            source.whenComplete(new ContextObserver<>(this, requestId, context, encoder, true));
        } else {
            source.whenComplete(new ContextObserver<>(this, requestId, context, encoder, false));
        }
    }

    @SuppressWarnings("unchecked")
    private <C, R> boolean observeReadyMappedContext(long requestId, CompletionStage<R> source, C context,
            ContextEncoder<C, ? super R, T> encoder) {
        if (source.getClass() != CompletableFuture.class) return false;
        if (((CompletableFuture<?>) source).isCompletedExceptionally()) return false;
        Object result;
        try {
            result = ((CompletableFuture<Object>) source).getNow(INCOMPLETE);
        } catch (CompletionException | CancellationException failure) {
            return false;
        }
        if (result == INCOMPLETE) return false;
        try {
            completeMappedContext(requestId, (R) result, null, context, encoder);
        } catch (Throwable sinkFailure) {
            // Never re-enter dispatch's error handler after ownership was transferred.
        }
        return true;
    }

    private <C, R> void completeMappedContext(long requestId, R result, Throwable error, C context,
            ContextEncoder<C, ? super R, T> encoder) {
        T frame;
        try {
            frame = encoder.apply(context, result, error);
        } catch (Throwable failure) {
            completion.accept(requestId, null, failure);
            return;
        }
        completion.accept(requestId, frame, null);
    }

    private static final class ContextObserver<C, R, T> implements BiConsumer<R, Throwable> {
        private final AsyncResponseCompletions<T> owner;
        private final long requestId;
        private final C context;
        private final ContextEncoder<C, ? super R, T> encoder;
        private final boolean swallowSinkFailure;

        private ContextObserver(AsyncResponseCompletions<T> owner, long requestId, C context,
                ContextEncoder<C, ? super R, T> encoder, boolean swallowSinkFailure) {
            this.owner = owner;
            this.requestId = requestId;
            this.context = context;
            this.encoder = encoder;
            this.swallowSinkFailure = swallowSinkFailure;
        }

        @Override
        public void accept(R result, Throwable error) {
            if (swallowSinkFailure) {
                try {
                    owner.completeMappedContext(requestId, result, error, context, encoder);
                } catch (Throwable sinkFailure) {
                    // A discarded observer must not mutate the business failure.
                }
            } else {
                owner.completeMappedContext(requestId, result, error, context, encoder);
            }
        }
    }

    @FunctionalInterface
    interface ContextEncoder<C, R, T> {
        T apply(C context, R result, Throwable error);
    }

    @FunctionalInterface
    interface Completion<T> {
        void accept(long requestId, T frame, Throwable error);
    }

}
