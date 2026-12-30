package org.springframework.context;

public class PayloadApplicationEvent<T> extends ApplicationEvent {
    public T getPayload() {
        return null;
    }
}
