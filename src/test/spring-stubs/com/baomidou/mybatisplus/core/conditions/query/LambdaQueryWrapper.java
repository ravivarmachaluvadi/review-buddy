package com.baomidou.mybatisplus.core.conditions.query;

import com.baomidou.mybatisplus.core.toolkit.support.SFunction;

public class LambdaQueryWrapper<T> {
    public LambdaQueryWrapper<T> eq(SFunction<T, ?> column, Object value) {
        return this;
    }
}
