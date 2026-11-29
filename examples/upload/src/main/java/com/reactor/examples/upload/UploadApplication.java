package com.reactor.examples.upload;

import com.reactor.rust.annotations.ReactorApplication;
import com.reactor.rust.app.RestApplication;

@ReactorApplication
public final class UploadApplication {

    private UploadApplication() {}

    public static void main(String[] args) {
        RestApplication.run(UploadApplication.class, args);
    }
}
