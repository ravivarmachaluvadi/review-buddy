package org.springframework.web.servlet;

/** A library's interface: Spring runs its methods around each request (the servlet types left out). */
public interface HandlerInterceptor {
    default boolean preHandle(Object request, Object response, Object handler) throws Exception { return true; }
}
