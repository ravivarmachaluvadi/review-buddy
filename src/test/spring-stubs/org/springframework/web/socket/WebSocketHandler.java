package org.springframework.web.socket;

public interface WebSocketHandler {
    void handleMessage(WebSocketSession session, Object message) throws Exception;
}
