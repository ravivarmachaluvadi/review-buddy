package org.springframework.boot.actuate.endpoint.web.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface EndpointWebExtension {
    Class<?> endpoint();
}
