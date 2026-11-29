package com.reactor.rust.bridge;

import com.reactor.rust.exception.ExceptionHandlerRegistry;
import com.reactor.rust.http.RawResponse;
import com.reactor.rust.http.ResponseEntity;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NativeOwnedStatusTest {
    public static class Handler {
        public RawResponse owned() { return RawResponse.ownedNativeResponse(91); }
        public RawResponse withHeader() { return owned().header("X-Test", "kept"); }
        public RawResponse permanent() { return RawResponse.nativeResponse(92); }
        public CompletableFuture<RawResponse> async() { return CompletableFuture.completedFuture(owned()); }
        public CompletableFuture<RawResponse> asyncWithHeader() { return CompletableFuture.completedFuture(withHeader()); }
        public ResponseEntity<RawResponse> explicit() { return ResponseEntity.created(owned()); }
    }

    @Test
    void synchronousOwnedBodiesPreserveNativeStatusWithoutChangingPermanentDefaults() throws Exception {
        var registry = HandlerRegistry.create(ExceptionHandlerRegistry.getInstance());
        var handler = new Handler();
        for (String method : new String[]{"owned", "withHeader", "permanent", "explicit"}) {
            int id = registry.registerHandler(handler, Handler.class.getMethod(method), Void.class,
                    method.equals("explicit") ? ResponseEntity.class : RawResponse.class);
            var out = ByteBuffer.allocateDirect(256);
            registry.invokeBuffered(id, out, 0, null, "", "", "");
            assertEquals(method.equals("explicit") ? 201 : method.equals("permanent") ? 200 : 0,
                    Short.toUnsignedInt(out.getShort(8)), method);
        }
    }

    @Test
    void asyncFastAndFallbackFramesPreserveTheSameNativeStatus() throws Exception {
        var registry = HandlerRegistry.create(ExceptionHandlerRegistry.getInstance());
        var handler = new Handler();
        for (String method : new String[]{"async", "asyncWithHeader"}) {
            int id = registry.registerHandler(handler, Handler.class.getMethod(method), Void.class, RawResponse.class);
            var frame = registry.invokeAsyncFrame(id, null, "", "", "").join();
            try {
                assertEquals(0, Short.toUnsignedInt(frame.buffer().getShort(8)), method);
                if (method.equals("async")) {
                    assertEquals(91, frame.nativeId());
                    assertEquals(0, frame.nativeStatus());
                }
            } finally {
                registry.releaseAsyncResponseFrame(frame);
            }
        }
    }
}
