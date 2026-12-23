package org.springframework.transaction.event;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface TransactionalEventListener {
    Class<?>[] value() default {}; Class<?>[] classes() default {};
}
