package com.example.airag.knowledgeService.controller;

import com.example.airag.knowledgeService.service.IngestService;
import com.example.airag.knowledgeService.service.kb.KbCategoryStore;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库分类接口。
 * <p>
 * 分类只影响"管理视图怎么分组"和"上传时归到哪"，不参与向量化——
 * 所以这里的接口全部是轻量的元数据操作，没有一个会触发 embedding。
 */
@RestController
@RequestMapping("/api/kb/categories")
public class KbCategoryController {

    private final KbCategoryStore store;
    private final IngestService ingestService;

    public KbCategoryController(KbCategoryStore store, IngestService ingestService) {
        this.store = store;
        this.ingestService = ingestService;
    }

    /**
     * 一次返回"分类树 + 每类几篇几片 + 每类包含哪些文档"。
     * 前端拿这一份就能画分类卡、过滤表格、拼下拉，不用再为每类发一次请求。
     */
    @GetMapping
    public Map<String, Object> list(@RequestHeader(value = "X-User-Scopes", required = false) String scopes) {
        Map<String, Integer> docChunks = ingestService.documents();
        Map<String, String> assign = store.assignments();

        // 先按分类归堆：文件名 → 片数 只有一份真相，分类只是标签
        Map<String, List<String>> docsByCat = new LinkedHashMap<>();
        List<String> uncategorized = new ArrayList<>();
        for (Map.Entry<String, Integer> e : docChunks.entrySet()) {
            String doc = e.getKey();
            String catId = assign.get(doc);
            if (catId == null || store.get(catId) == null) {
                uncategorized.add(doc);
            } else {
                docsByCat.computeIfAbsent(catId, k -> new ArrayList<>()).add(doc);
            }
        }

        List<String> allowed = allowedCategories(scopes);

        List<Map<String, Object>> cats = new ArrayList<>();
        for (KbCategoryStore.Category c : store.list()) {
            // 数据范围外的分类连名字都不该出现——否则等于把别人的文档清单摆出来
            if (allowed != null && !allowed.contains(c.id())) continue;
            List<String> docs = docsByCat.getOrDefault(c.id(), List.of());
            cats.add(bucket(c.id(), c.name(), c.createdAt(), docs, docChunks));
        }

        boolean showUncategorized = allowed == null || allowed.contains(KbCategoryStore.UNCATEGORIZED);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("categories", cats);
        body.put("uncategorized", showUncategorized
                ? bucket(KbCategoryStore.UNCATEGORIZED, "未分类", 0, uncategorized, docChunks)
                : bucket(KbCategoryStore.UNCATEGORIZED, "未分类", 0, List.of(), docChunks));
        body.put("totalDocs", cats.stream().mapToInt(c -> (int) c.get("docCount")).sum()
                + (showUncategorized ? uncategorized.size() : 0));
        body.put("totalChunks", cats.stream().mapToInt(c -> (int) c.get("chunkCount")).sum()
                + (showUncategorized ? uncategorized.stream().mapToInt(d -> docChunks.getOrDefault(d, 0)).sum() : 0));
        body.put("restricted", allowed != null);
        return body;
    }

    /** null = 不限；否则是允许的分类 id 列表 */
    private static List<String> allowedCategories(String scopes) {
        if (scopes == null || scopes.isBlank()) return null;
        List<String> allowed = Arrays.stream(scopes.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (allowed.isEmpty() || allowed.stream().anyMatch("ALL"::equalsIgnoreCase)) return null;
        return allowed;
    }

    private static Map<String, Object> bucket(String id, String name, long createdAt,
                                              List<String> docs, Map<String, Integer> docChunks) {
        int chunks = docs.stream().mapToInt(d -> docChunks.getOrDefault(d, 0)).sum();
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", id);
        b.put("name", name);
        b.put("createdAt", createdAt);
        b.put("docs", docs);
        b.put("docCount", docs.size());
        b.put("chunkCount", chunks);
        return b;
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, String> body) {
        KbCategoryStore.Category c = store.create(body == null ? null : body.get("name"));
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("id", c.id());
        res.put("name", c.name());
        res.put("message", "已创建分类「" + c.name() + "」");
        return res;
    }

    @PatchMapping("/{id}")
    public Map<String, Object> rename(@PathVariable String id, @RequestBody Map<String, String> body) {
        KbCategoryStore.Category c = store.rename(id, body == null ? null : body.get("name"));
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("id", c.id());
        res.put("name", c.name());
        res.put("message", "已重命名为「" + c.name() + "」");
        return res;
    }

    /**
     * moveDocs=true：把该分类下的文档一起转成未分类（文档与索引都不动）。
     * 默认 false：非空分类直接拒删，避免"文档看起来消失了"的误会。
     */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id,
                                      @RequestParam(defaultValue = "false") boolean moveDocs) {
        store.delete(id, moveDocs);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("id", id);
        res.put("message", moveDocs ? "分类已删除，文档转为未分类" : "分类已删除");
        return res;
    }

    /** 把某篇文档挪到另一个分类（传 uncategorized 或空串表示移出分类） */
    @PostMapping("/assign")
    public Map<String, Object> assign(@RequestBody Map<String, String> body) {
        String doc = body == null ? null : body.get("name");
        String catId = body == null ? null : body.get("categoryId");
        String applied = store.assign(doc, catId);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("name", doc);
        res.put("categoryId", applied);
        res.put("categoryName", applied == null ? "未分类" : store.nameOf(applied));
        res.put("message", "已归入「" + res.get("categoryName") + "」");
        return res;
    }
}