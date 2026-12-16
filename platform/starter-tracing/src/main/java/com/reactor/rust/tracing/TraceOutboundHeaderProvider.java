package com.reactor.rust.tracing;

import com.reactor.rust.http.client.OutboundHeaderProvider;

import java.util.function.BiConsumer;

/** Propagates the active W3C trace context to generated outbound HTTP clients. */
public final class TraceOutboundHeaderProvider implements OutboundHeaderProvider {
    @Override
    public boolean isActive() {
        return TraceContext.isActive();
    }

    @Override
    public void contribute(BiConsumer<String, String> headers) {
        String traceparent = TraceContext.currentTraceparentOrNull();
        if (traceparent != null) headers.accept("traceparent", traceparent);
    }
}
