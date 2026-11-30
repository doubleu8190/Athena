package com.athena.web;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 进程存活检查端点（不代表外部依赖已就绪）。
 */
@RestController
public class HealthController {

    @GetMapping("/health")
    public Map<String, String> checkHealth() {
        return Map.of("status", "ok");
    }
}
