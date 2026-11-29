package com.reactor.rust.http.client;

import com.reactor.rust.exception.DependencyFailure;

/** JNI can construct this String-only exception without executing completion/business code. */
public final class NativeHttpAdmissionException extends HttpClientException implements DependencyFailure {
    public NativeHttpAdmissionException(String message) { super(message, 503); }
}
