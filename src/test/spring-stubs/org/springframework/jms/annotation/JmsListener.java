package org.springframework.jms.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
@org.springframework.messaging.handler.annotation.MessageMapping
public @interface JmsListener {
    String destination(); String containerFactory() default "";
}
