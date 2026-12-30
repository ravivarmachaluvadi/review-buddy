package org.springframework.web.socket.handler;

import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;

public abstract class AbstractWebSocketHandler implements WebSocketHandler {
    public void handleMessage(WebSocketSession session, Object message) throws Exception { }
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception { }
}
