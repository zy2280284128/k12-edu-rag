package com.example.airag.knowledgeService.service.kb;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.airag.knowledgeService.entity.KbCategory;
import com.example.airag.knowledgeService.entity.KbDocCategory;
import com.example.airag.knowledgeService.mapper.KbCategoryMapper;
import com.example.airag.knowledgeService.mapper.KbDocCategoryMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 分类仓库实现：基于 MyBatis-Plus Mapper，替代原 JdbcTemplate 版。
 */
@Repository
public class KbCategoryStoreImpl implements KbCategoryStore {

    private static final Logger log = LoggerFactory.getLogger(KbCategoryStoreImpl.class);
    private static final int MAX_NAME = 20;

    private final KbCategoryMapper categoryMapper;
    private final KbDocCategoryMapper docMapper;

    public KbCategoryStoreImpl(KbCategoryMapper categoryMapper, KbDocCategoryMapper docMapper) {
        this.categoryMapper = categoryMapper;
        this.docMapper = docMapper;
    }

    @Override
    public List<Category> list() {
        return categoryMapper.selectList(Wrappers.<KbCategory>lambdaQuery().orderByAsc(KbCategory::getCreatedAt))
                .stream().map(KbCategoryStoreImpl::toCategory).toList();
    }

    @Override
    public Category get(String id) {
        if (id == null) return null;
        KbCategory e = categoryMapper.selectById(id);
        return e == null ? null : toCategory(e);
    }

    @Override
    public String nameOf(String id) {
        Category c = get(id);
        return c == null ? null : c.name();
    }

    @Override
    public boolean exists(String id) {
        return id != null && categoryMapper.selectById(id) != null;
    }

    @Override
    @Transactional
    public synchronized Category create(String rawName) {
        String name = normalize(rawName);
        if (categoryMapper.countByName(name) > 0) {
            throw new IllegalArgumentException("分类「" + name + "」已存在");
        }
        Category c = new Category("c" + UUID.randomUUID().toString().substring(0, 8),
                name, System.currentTimeMillis());
        categoryMapper.insert(KbCategory.builder()
                .id(c.id()).name(c.name()).createdAt(c.createdAt()).build());
        log.info("category created: {} ({})", name, c.id());
        return c;
    }

    @Override
    @Transactional
    public synchronized Category rename(String id, String rawName) {
        Category old = get(id);
        if (old == null) throw new IllegalArgumentException("分类不存在，可能已被删除");
        String name = normalize(rawName);
        if (categoryMapper.countByNameExclude(name, id) > 0) {
            throw new IllegalArgumentException("分类「" + name + "」已存在");
        }
        categoryMapper.rename(id, name);
        log.info("category renamed: {} -> {}", old.name(), name);
        return new Category(old.id(), name, old.createdAt());
    }

    @Override
    @Transactional
    public synchronized void delete(String id, boolean moveDocs) {
        Category c = get(id);
        if (c == null) throw new IllegalArgumentException("分类不存在，可能已被删除");
        int n = categoryMapper.countDocs(id);
        if (n > 0 && !moveDocs) {
            throw new IllegalArgumentException("分类「" + c.name() + "」下还有 " + n
                    + " 篇文档，先移出或勾选一并转为未分类");
        }
        categoryMapper.deleteDocs(id);
        categoryMapper.deleteById(id);
        log.info("category deleted: {} (docs moved: {})", c.name(), n);
    }

    @Override
    @Transactional
    public synchronized String assign(String docName, String categoryId) {
        String doc = cleanDocName(docName);
        docMapper.deleteByDoc(doc);
        if (categoryId == null || categoryId.isBlank() || UNCATEGORIZED.equals(categoryId)) {
            return null;
        }
        if (!exists(categoryId)) throw new IllegalArgumentException("分类不存在，可能已被删除");
        docMapper.insert(KbDocCategory.builder().docName(doc).categoryId(categoryId).build());
        return categoryId;
    }

    @Override
    @Transactional
    public synchronized void removeDoc(String docName) {
        docMapper.deleteByDoc(cleanDocName(docName));
    }

    @Override
    public Map<String, String> assignments() {
        Map<String, String> m = new LinkedHashMap<>();
        for (KbDocCategory e : docMapper.selectAllAssignments()) {
            m.put(e.getDocName(), e.getCategoryId());
        }
        return m;
    }

    @Override
    public synchronized List<Map<String, Object>> overview(Map<String, Integer> documents) {
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, String> assign = assignments();
        for (Category c : list()) {
            List<String> docs = new ArrayList<>();
            assign.forEach((doc, cat) -> {
                if (c.id().equals(cat)) docs.add(doc);
            });
            int chunks = docs.stream().mapToInt(d -> documents.getOrDefault(d, 0)).sum();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.id());
            m.put("name", c.name());
            m.put("docs", docs);
            m.put("docCount", docs.size());
            m.put("chunkCount", chunks);
            out.add(m);
        }
        return out;
    }

    private static Category toCategory(KbCategory e) {
        return new Category(e.getId(), e.getName(), e.getCreatedAt());
    }

    private static String cleanDocName(String docName) {
        if (docName == null || docName.isBlank()) throw new IllegalArgumentException("文档名不能为空");
        return docName.trim();
    }

    private static String normalize(String raw) {
        String name = raw == null ? "" : raw.trim().replaceAll("\\s+", " ");
        if (name.isEmpty()) throw new IllegalArgumentException("分类名称不能为空");
        if (name.length() > MAX_NAME) throw new IllegalArgumentException("分类名称最多 " + MAX_NAME + " 个字");
        if (name.matches(".*[\\\\/:*?\"<>|].*")) {
            throw new IllegalArgumentException("分类名称不能包含 \\ / : * ? \" < > |");
        }
        return name;
    }
}
