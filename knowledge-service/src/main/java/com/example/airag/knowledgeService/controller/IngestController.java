package com.example.airag.knowledgeService.controller;

import com.example.airag.knowledgeService.config.AppProperties;
import com.example.airag.knowledgeService.service.IngestService;
import com.example.airag.knowledgeService.service.IngestTaskService;
import com.example.airag.knowledgeService.service.kb.KbCategoryStore;
import com.example.airag.knowledgeService.service.kb.KbScopeResolver;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/kb")
public class IngestController {

    private final IngestService ingestService;
    private final IngestTaskService taskService;
    private final KbCategoryStore categoryStore;
    private final AppProperties props;
    private final KbScopeResolver scopeResolver;
    private final com.example.airag.knowledgeService.store.IndexStore indexStore;

    public IngestController(IngestService ingestService, IngestTaskService taskService,
                            KbCategoryStore categoryStore, AppProperties props,
                            KbScopeResolver scopeResolver,
                            com.example.airag.knowledgeService.store.IndexStore indexStore) {
        this.ingestService = ingestService;
        this.taskService = taskService;
        this.categoryStore = categoryStore;
        this.props = props;
        this.scopeResolver = scopeResolver;
        this.indexStore = indexStore;
    }

    /**
     * 数据范围过滤：角色配了"只看某几个分类"时，文档清单也只给他看这些分类下的文档。
     * 只在清单上过滤是不够的（检索另有一道），但清单不过滤，等于把别人的文档名直接摆出来。
     */
    private Map<String, Integer> visibleDocs(Map<String, Integer> all, String scopesHeader) {
        if (scopesHeader == null || scopesHeader.isBlank()) return all;
        List<String> allowed = Arrays.stream(scopesHeader.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (allowed.isEmpty() || allowed.stream().anyMatch("ALL"::equalsIgnoreCase)) return all;
        Set<String> docs = scopeResolver.docsOfCategories(allowed);
        Map<String, Integer> out = new LinkedHashMap<>();
        all.forEach((k, v) -> {
            if (docs.contains(k)) out.put(k, v);
        });
        return out;
    }

    @PostMapping("/upload")
    public Map<String, Object> upload(@RequestParam("file") MultipartFile file,
                                      @RequestParam(required = false) String categoryId) throws IOException {
        if (categoryId != null && !categoryId.isBlank()
                && !KbCategoryStore.UNCATEGORIZED.equals(categoryId)
                && !categoryStore.exists(categoryId)) {
            throw new IllegalArgumentException("分类不存在，请刷新页面后重选");
        }
        String safeName = ingestService.saveUpload(file);
        if (categoryId != null && !categoryId.isBlank()) {
            categoryStore.assign(safeName, categoryId);
        }
        Path saved = Path.of(props.rag().docsDir()).resolve(safeName);
        String taskId = taskService.submit(saved);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("taskId", taskId);
        body.put("fileName", safeName);
        body.put("categoryId", categoryId);
        body.put("categoryName", categoryId == null ? null : categoryStore.nameOf(categoryId));
        body.put("message", "已提交，正在解析");
        return body;
    }

    @PostMapping("/upload-sync")
    public Map<String, Object> uploadSync(@RequestParam("file") MultipartFile file,
                                          @RequestParam(defaultValue = "false") boolean force) throws IOException {
        String safeName = ingestService.saveUpload(file);
        IngestService.IngestResult r = ingestService.ingestFile(
                Path.of(props.rag().docsDir()).resolve(safeName), force);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fileName", r.fileName());
        body.put("chunks", r.chunks());
        body.put("totalInStore", r.totalInStore());
        body.put("changed", r.changed());
        body.put("message", r.message());
        return body;
    }

    @GetMapping("/tasks/{id}")
    public Map<String, Object> task(@PathVariable String id) {
        IngestTaskService.Task t = taskService.get(id);
        if (t == null) {
            return Map.of("id", id, "status", "NOT_FOUND", "message", "任务不存在或已被清理");
        }
        long elapsed = (t.finishedAt() == 0 ? System.currentTimeMillis() : t.finishedAt()) - t.startedAt();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", t.id());
        body.put("fileName", t.fileName());
        body.put("status", t.status());
        body.put("chunks", t.chunks());
        body.put("message", t.message());
        body.put("elapsedMs", elapsed);
        body.put("totalChunks", ingestService.totalChunks());
        return body;
    }

    @GetMapping("/stats")
    public Map<String, Object> stats(@RequestHeader(value = "X-User-Scopes", required = false) String scopes) {
        Map<String, Integer> docs = visibleDocs(ingestService.documents(), scopes);
        Map<String, Object> body = new LinkedHashMap<>();
        // 总片数保留全库口径：它是"库里有多少"，与"你能看到多少"是两件事
        body.put("totalChunks", ingestService.totalChunks());
        body.put("documents", docs);
        body.put("visibleDocuments", docs.size());
        return body;
    }

    @GetMapping("/documents")
    public Map<String, Integer> documents(@RequestHeader(value = "X-User-Scopes", required = false) String scopes) {
        return visibleDocs(ingestService.documents(), scopes);
    }

    @DeleteMapping("/documents/{name}")
    public Map<String, Object> delete(@PathVariable String name,
                                      @RequestParam(defaultValue = "false") boolean deleteFile) {
        Map<String, Object> body = ingestService.removeDocument(name, deleteFile);
        categoryStore.removeDoc(name);
        return body;
    }

    /**
     * 单篇文档详情：分片清单 + 所属分类 + 原始文件是否还在。
     * <p>
     * 知识库页面以前只能看到"文档名 + 片数"，点不进去，切成什么样全靠脑补；
     * 这个接口把索引里真实的片子和序号返回，用来核对切分质量、定位脏数据。
     */
    @GetMapping("/documents/{name}")
    public Map<String, Object> document(@PathVariable String name,
                                       @RequestHeader(value = "X-User-Scopes", required = false) String scopes) {
        Map<String, Integer> docs = visibleDocs(ingestService.documents(), scopes);
        if (!docs.containsKey(name)) {
            throw new IllegalArgumentException("文档不在当前角色的数据范围内：" + name);
        }
        List<com.example.airag.knowledgeService.store.Chunk> chunks = indexStore.all().stream()
                .filter(c -> name.equals(c.source()))
                .toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("chunks", chunks.size());
        body.put("categoryId", categoryStore.assignments()
                .getOrDefault(name, KbCategoryStore.UNCATEGORIZED));
        body.put("fileExists", java.nio.file.Files.exists(
                java.nio.file.Path.of(props.rag().docsDir()).resolve(name)));
        body.put("items", chunks.stream()
                .sorted(java.util.Comparator.comparingInt(com.example.airag.knowledgeService.store.Chunk::seq))
                .map(c -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", c.id());
                    m.put("seq", c.seq());
                    m.put("chars", c.text() == null ? 0 : c.text().length());
                    m.put("text", c.text());
                    return m;
                }).toList());
        return body;
    }

    @PostMapping("/clear")
    public Map<String, Object> clear() {
        int removed = ingestService.clear();
        return Map.of("removed", removed, "totalChunks", 0);
    }
}
