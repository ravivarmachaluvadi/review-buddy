package org.springframework.pulsar.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface PulsarListener {
    String[] topics() default {}; String topicPattern() default "";
}
