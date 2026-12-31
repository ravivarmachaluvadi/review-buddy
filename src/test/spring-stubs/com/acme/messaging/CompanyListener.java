package com.acme.messaging;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import org.springframework.core.annotation.AliasFor;
import org.springframework.kafka.annotation.KafkaListener;

/** A company's own annotation, in a library. */
@Retention(RetentionPolicy.RUNTIME)
@KafkaListener
public @interface CompanyListener {
    @AliasFor(annotation = KafkaListener.class, attribute = "topics") String[] value();
}
