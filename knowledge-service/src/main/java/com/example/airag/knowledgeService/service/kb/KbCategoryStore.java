package com.example.airag.knowledgeService.service.kb;

import java.util.List;
import java.util.Map;

/**
 * 知识库分类与"文档 → 分类"归属接口。
 * 分类是管理视图属性，不属于切片内容，改分类不触发重新向量化。
 */
public interface KbCategoryStore {

    String UNCATEGORIZED = "uncategorized";

    record Category(String id, String name, long createdAt) {
    }

    List<Category> list();

    Category get(String id);

    String nameOf(String id);

    boolean exists(String id);

    Category create(String rawName);

    Category rename(String id, String rawName);

    void delete(String id, boolean moveDocs);

    String assign(String docName, String categoryId);

    void removeDoc(String docName);

    Map<String, String> assignments();

    /** 分类详情：给前端分类卡展示文档数、片数 */
    List<Map<String, Object>> overview(Map<String, Integer> documents);
}
