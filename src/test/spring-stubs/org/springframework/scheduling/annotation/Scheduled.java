package org.springframework.scheduling.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface Scheduled {
    String cron() default ""; long fixedRate() default -1; String fixedRateString() default ""; long fixedDelay() default -1; String fixedDelayString() default "";
    java.util.concurrent.TimeUnit timeUnit() default java.util.concurrent.TimeUnit.MILLISECONDS;
}
