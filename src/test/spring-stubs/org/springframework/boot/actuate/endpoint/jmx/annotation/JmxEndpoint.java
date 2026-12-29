package org.springframework.boot.actuate.endpoint.jmx.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface JmxEndpoint {
    String id() default "";
}
