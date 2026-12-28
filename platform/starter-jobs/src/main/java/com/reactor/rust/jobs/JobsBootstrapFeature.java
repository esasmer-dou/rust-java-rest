package com.reactor.rust.jobs;

import com.reactor.rust.app.ApplicationBootstrapFeature;
import com.reactor.rust.app.ApplicationBootstrapFeatureContext;

/** Lazy on-demand registration of RustJobEngine; zero native overhead unless injected. */
public final class JobsBootstrapFeature implements ApplicationBootstrapFeature {
    @Override
    public void configure(ApplicationBootstrapFeatureContext context) {
        if (!context.beans().hasBean(RustJobEngine.class)) {
            context.beans().registerGeneratedOnDemandFactory(
                    RustJobEngine.class,
                    () -> {
                        RustJobEngine engine = RustJobEngine.fromProperties();
                        context.manage(engine);
                        return engine;
                    },
                    "reactorRustJobEngine",
                    true);
        }
    }
}
