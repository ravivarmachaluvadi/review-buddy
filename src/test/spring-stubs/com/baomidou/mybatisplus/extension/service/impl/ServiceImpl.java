package com.baomidou.mybatisplus.extension.service.impl;

import com.baomidou.mybatisplus.extension.service.IService;
import java.io.Serializable;

public abstract class ServiceImpl<M, T> implements IService<T> {
    @Override
    public boolean save(T entity) {
        return true;
    }

    @Override
    public T getById(Serializable id) {
        return null;
    }

    @Override
    public Class<T> getEntityClass() {
        return null;
    }
}
