package com.reactor.rust.http.client;

import com.reactor.rust.app.ApplicationBootstrapFeature;
import com.reactor.rust.app.ApplicationBootstrapFeatureContext;

/** Installs one bounded HTTP runtime before generated client beans are constructed. */
public final class HttpClientBootstrapFeature implements ApplicationBootstrapFeature {
    @Override
    public void configure(ApplicationBootstrapFeatureContext context) {
        if (context.beans().hasBean(ReactorHttpClientRuntime.class)) return;
        context.beans().registerGeneratedOnDemandFactory(
                ReactorHttpClientRuntime.class,
                new RuntimeFactory(context),
                "reactorHttpClientRuntime",
                true);
    }

    private static final class RuntimeFactory implements java.util.function.Supplier<ReactorHttpClientRuntime> {
        private final ApplicationBootstrapFeatureContext context;

        RuntimeFactory(ApplicationBootstrapFeatureContext context) {
            this.context = context;
        }

        @Override
        public ReactorHttpClientRuntime get() {
            ReactorHttpClientRuntime runtime = ReactorHttpClientRuntime.fromProperties();
            context.manage(runtime);
            return runtime;
        }
    }
}
