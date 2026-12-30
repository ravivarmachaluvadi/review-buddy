package org.springframework.modulith.events;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface Externalized {
    String value() default ""; String target() default "";
}
