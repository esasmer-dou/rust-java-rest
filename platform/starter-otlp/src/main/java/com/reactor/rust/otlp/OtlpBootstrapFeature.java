package com.reactor.rust.otlp;

import com.reactor.rust.app.ApplicationBootstrapFeature;
import com.reactor.rust.app.ApplicationBootstrapFeatureContext;
import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.tracing.TraceExporter;

/** Registers RustOtlpExporter lazily ONLY when reactor.otlp.enabled=true. */
public final class OtlpBootstrapFeature implements ApplicationBootstrapFeature {
    @Override
    public void configure(ApplicationBootstrapFeatureContext context) {
        if (!PropertiesLoader.getBoolean("reactor.otlp.enabled", false)) {
            return;
        }
        if (!context.beans().hasBean(TraceExporter.class)) {
            context.beans().registerGeneratedOnDemandFactory(
                    TraceExporter.class,
                    () -> {
                        RustOtlpExporter exporter = RustOtlpExporter.fromProperties();
                        context.manage(exporter);
                        return exporter;
                    },
                    "reactorRustOtlpExporter",
                    true);
        }
    }
}
