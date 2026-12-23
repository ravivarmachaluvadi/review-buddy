package org.springframework.web.filter;

/** A library's parent class, not an interface: Spring runs doFilterInternal for each request (the servlet types left out). */
public abstract class OncePerRequestFilter {
    protected abstract void doFilterInternal(Object request, Object response);
}
