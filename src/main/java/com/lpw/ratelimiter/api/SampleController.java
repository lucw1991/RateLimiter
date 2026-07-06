package com.lpw.ratelimiter.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
    * Minimal integration. Absent: no rate-limiting code,
    * no filter references, no limit checks. The middleware protects these
    * routes without their knowledge.
*/
@RestController
@RequestMapping("/api/widgets")
public class SampleController {

    @GetMapping
    public Map<String, Object> listWidgets() {
        return Map.of("widgets", List.of("widget-a", "widget-b", "widget-c"));
    }

    @PostMapping
    public Map<String, Object> createWidget() {
        return Map.of("created", "widget-new", "status", "ok");
    }
}

