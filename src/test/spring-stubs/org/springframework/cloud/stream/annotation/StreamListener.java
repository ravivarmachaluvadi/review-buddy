package org.springframework.cloud.stream.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface StreamListener {
    String value() default ""; String target() default "";
}
