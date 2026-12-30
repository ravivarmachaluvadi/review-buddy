package org.springframework.transaction.support;

import java.util.function.Consumer;

public interface TransactionOperations {
    <T> T execute(TransactionCallback<T> action);
    default void executeWithoutResult(Consumer<Object> action) { }
}
