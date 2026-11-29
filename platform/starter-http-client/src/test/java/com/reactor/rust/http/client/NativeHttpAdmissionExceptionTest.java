package com.reactor.rust.http.client;

import com.reactor.rust.exception.HttpErrorMapper;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class NativeHttpAdmissionExceptionTest {
    @Test
    void nativeBudgetRejectionMapsTo503WithoutWrappingOrLeakingDetails() {
        var failure = new NativeHttpAdmissionException("Native outbound byte budget is full");
        var mapped = HttpErrorMapper.map(new CompletionException(failure));
        assertEquals(503, failure.status());
        assertEquals(503, mapped.status());
        assertEquals("dependency_unavailable", mapped.code());
        assertEquals("Dependency is temporarily unavailable", mapped.message());
        assertSame(failure, HttpErrorMapper.unwrap(new CompletionException(failure)));
    }
}
