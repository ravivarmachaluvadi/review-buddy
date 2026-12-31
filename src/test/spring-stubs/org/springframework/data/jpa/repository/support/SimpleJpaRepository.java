package org.springframework.data.jpa.repository.support;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public class SimpleJpaRepository<T, ID> implements JpaRepository<T, ID> {
    public <S extends T> S save(S entity) { return entity; }
    public Optional<T> findById(ID id) { return Optional.empty(); }
    public void flush() { }

    @Override
    public Iterable<T> findAll() {
        return null;
    }

    @Override
    public long count() {
        return 0;
    }

    @Override
    public void deleteById(ID id) {
    }
}
