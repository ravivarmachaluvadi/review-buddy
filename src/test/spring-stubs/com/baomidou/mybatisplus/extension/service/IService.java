package com.baomidou.mybatisplus.extension.service;

import java.io.Serializable;

public interface IService<T> {
    boolean save(T entity);

    T getById(Serializable id);

    Class<T> getEntityClass();
}
