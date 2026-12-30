package org.springframework.graphql.data.method.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface SubscriptionMapping {
    String name() default ""; String value() default "";
}
