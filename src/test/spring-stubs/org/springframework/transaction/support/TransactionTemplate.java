package org.springframework.transaction.support;

public class TransactionTemplate implements TransactionOperations {
    @Override
    public <T> T execute(TransactionCallback<T> action) { return action.doInTransaction(null); }
}
