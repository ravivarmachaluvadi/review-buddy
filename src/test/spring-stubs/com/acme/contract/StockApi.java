package com.acme.contract;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;

/** An API another team publishes as a jar; a service implements it in its controller. */
@RequestMapping("/stock")
public interface StockApi {
    @GetMapping("/{id}")
    String stock(String id);
}
