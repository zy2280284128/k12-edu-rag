package com.example.airag.chatService.prompt;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Prompt 模板的运维接口。
 * <p>
 * 只做两件事：看清有哪些模板（含版本和首行，方便确认自己改对了文件）、改完文件后重新加载。
 */
@RestController
@RequestMapping("/api/prompt")
public class PromptController {

    private final PromptRegistry registry;

    public PromptController(PromptRegistry registry) {
        this.registry = registry;
    }

    @GetMapping("/list")
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String key : registry.keys()) {
            String body = registry.get(key);
            // 首行 + 字数，足够确认"我改的是这个文件"，又不用把整段 prompt 暴露到浏览器
            String firstLine = body.lines().findFirst().orElse("").trim();
            out.add(Map.of(
                    "key", key,
                    "version", PromptRegistry.versionOf(key),
                    "chars", body.length(),
                    "firstLine", firstLine.length() > 60 ? firstLine.substring(0, 60) + "…" : firstLine
            ));
        }
        return out;
    }

    /** 改完 ./prompts/*.md 后调一次，无需重启 */
    @PostMapping("/reload")
    public Map<String, Object> reload() {
        int n = registry.reload();
        return Map.of("ok", true, "count", n, "keys", registry.keys());
    }
}