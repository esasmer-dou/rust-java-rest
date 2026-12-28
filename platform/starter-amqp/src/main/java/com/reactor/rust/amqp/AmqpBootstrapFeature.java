package com.reactor.rust.amqp;

import com.reactor.rust.app.ApplicationBootstrapFeature;
import com.reactor.rust.app.ApplicationBootstrapFeatureContext;

/**
 * Registers a lazy on-demand RustAmqpClient factory.
 * Zero native libraries or sockets are initialized unless an application injects RustAmqpClient.
 */
public final class AmqpBootstrapFeature implements ApplicationBootstrapFeature {
    @Override
    public void configure(ApplicationBootstrapFeatureContext context) {
        if (!context.beans().hasBean(RustAmqpClient.class)) {
            context.beans().registerGeneratedOnDemandFactory(
                    RustAmqpClient.class,
                    () -> {
                        RustAmqpClient client = RustAmqpClient.fromProperties();
                        context.manage(client);
                        return client;
                    },
                    "reactorRustAmqpClient",
                    true);
        }
    }
}
