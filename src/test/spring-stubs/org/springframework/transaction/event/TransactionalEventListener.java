package org.springframework.transaction.event;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.AliasFor;

@Retention(RetentionPolicy.RUNTIME)
@EventListener
public @interface TransactionalEventListener {
    TransactionPhase phase() default TransactionPhase.AFTER_COMMIT;

    boolean fallbackExecution() default false;

    @AliasFor(annotation = EventListener.class, attribute = "classes") Class<?>[] value() default {};

    @AliasFor(annotation = EventListener.class, attribute = "classes") Class<?>[] classes() default {};

    @AliasFor(annotation = EventListener.class, attribute = "condition") String condition() default "";
}
