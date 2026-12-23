package org.springframework.core.annotation;

import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface AliasFor {
    String value() default ""; String attribute() default ""; Class<? extends Annotation> annotation() default Annotation.class;
}
