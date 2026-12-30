package org.springframework.web.socket.messaging;

import org.springframework.context.ApplicationEvent;
import org.springframework.context.event.SmartApplicationListener;

public class DefaultSimpUserRegistry implements SmartApplicationListener {
    @Override
    public boolean supportsEventType(Class<? extends ApplicationEvent> eventType) {
        return SessionConnectEvent.class.isAssignableFrom(eventType);
    }

    @Override
    public void onApplicationEvent(ApplicationEvent event) {
    }
}
