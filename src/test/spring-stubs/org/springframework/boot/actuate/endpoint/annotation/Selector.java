package org.springframework.boot.actuate.endpoint.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface Selector {
    Match match() default Match.SINGLE;

    enum Match { SINGLE, ALL_REMAINING }
}
