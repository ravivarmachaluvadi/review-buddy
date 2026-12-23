package org.springframework.web.bind.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/** As in Spring: carries @RequestMapping, so a custom annotation can carry this one. */
@Retention(RetentionPolicy.RUNTIME)
@RequestMapping(method = RequestMethod.POST)
public @interface PostMapping {
    String[] value() default {}; String[] path() default {};
}
