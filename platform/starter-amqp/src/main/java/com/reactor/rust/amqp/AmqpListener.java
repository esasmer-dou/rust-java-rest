package com.reactor.rust.amqp;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Declarative AMQP 0-9-1 listener metadata backed by `librust_amqp`. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface AmqpListener {
    String queue();

    String exchange() default "";

    String routingKey() default "";

    int prefetchCount() default 128;

    String deadLetterExchange() default "";
}
