package com.reactor.rust.kafka;

import com.reactor.rust.app.ApplicationBootstrapFeature;
import com.reactor.rust.app.ApplicationBootstrapFeatureContext;

/**
 * Registers lazy on-demand RustKafkaProducer and RustKafkaConsumer factories.
 * Zero native libraries or threads are created unless an application injects Kafka beans.
 */
public final class KafkaBootstrapFeature implements ApplicationBootstrapFeature {
    @Override
    public void configure(ApplicationBootstrapFeatureContext context) {
        if (!context.beans().hasBean(RustKafkaProducer.class)) {
            context.beans().registerGeneratedOnDemandFactory(
                    RustKafkaProducer.class,
                    () -> {
                        RustKafkaProducer producer = RustKafkaProducer.fromProperties();
                        context.manage(producer);
                        return producer;
                    },
                    "reactorRustKafkaProducer",
                    true);
        }
        if (!context.beans().hasBean(RustKafkaConsumer.class)) {
            context.beans().registerGeneratedOnDemandFactory(
                    RustKafkaConsumer.class,
                    () -> {
                        RustKafkaConsumer consumer = RustKafkaConsumer.fromProperties();
                        context.manage(consumer);
                        return consumer;
                    },
                    "reactorRustKafkaConsumer",
                    true);
        }
    }
}
