package org.springframework.context.event;

import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;

public interface SmartApplicationListener extends ApplicationListener<ApplicationEvent> {
    boolean supportsEventType(Class<? extends ApplicationEvent> eventType);
}
