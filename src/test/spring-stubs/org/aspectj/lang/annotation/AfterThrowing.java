package org.aspectj.lang.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface AfterThrowing {
    String value() default ""; String pointcut() default ""; String throwing() default "";
}
