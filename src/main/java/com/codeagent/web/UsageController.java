package com.codeagent.web;

import com.codeagent.usage.UsageService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 跨会话用量面板数据；口径见 {@link UsageService}，不新增埋点。 */
@RestController
@RequestMapping("/api")
public class UsageController {

    private final UsageService usage;

    public UsageController(UsageService usage) {
        this.usage = usage;
    }

    @GetMapping("/usage")
    public Map<String, Object> usage(@RequestParam(name = "days", defaultValue = "30") int days) {
        return usage.summary(days);
    }
}
