package com.baomidou.mybatisplus.extension.toolkit;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;

public class SimpleQuery {
    public static <E, A> java.util.List<A> list(LambdaQueryWrapper<E> wrapper, SFunction<E, A> field) {
        return null;
    }
}
