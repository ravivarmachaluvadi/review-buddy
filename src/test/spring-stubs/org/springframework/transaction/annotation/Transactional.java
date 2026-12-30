package org.springframework.transaction.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface Transactional {
    String value() default ""; Propagation propagation() default Propagation.REQUIRED; Class<? extends Throwable>[] rollbackFor() default {};
    boolean readOnly() default false; int timeout() default -1;
}
