package org.springframework.http;

import java.util.Optional;

public class ResponseEntity<T> {
    private final T body;

    private ResponseEntity(T body) {
        this.body = body;
    }

    public static <T> ResponseEntity<T> of(Optional<T> body) {
        return new ResponseEntity<>(body.orElse(null));
    }

    public T getBody() {
        return body;
    }
}
