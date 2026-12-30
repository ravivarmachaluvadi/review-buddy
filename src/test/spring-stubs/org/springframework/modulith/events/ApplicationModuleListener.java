package org.springframework.modulith.events;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.AliasFor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;

@Retention(RetentionPolicy.RUNTIME)
@Async
@Transactional
@TransactionalEventListener
public @interface ApplicationModuleListener {
    @AliasFor(annotation = EventListener.class, attribute = "condition") String condition() default "";
}
