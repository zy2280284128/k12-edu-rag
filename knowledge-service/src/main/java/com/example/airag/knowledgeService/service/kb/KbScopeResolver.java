package com.example.airag.knowledgeService.service.kb;

import com.example.airag.knowledgeService.store.IndexStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 把前端传来的"知识库范围"翻译成一组文档名（检索的硬过滤条件）。
 * <p>
 * 为什么放在服务端而不是前端展开分类：
 * 1. 前端要额外拿一次分类接口再拼文档名，两处逻辑容易跑偏；
 * 2. 更要紧的是"空范围"的语义。前端把空数组当"全部"传给后端，一旦某分类刚被清空，
 *    用户以为只查这一类，实际却在全库检索——这类静默放大必须由服务端拦住并报错；
 * 3. 以后做权限分离时，范围应该是"服务端裁定的可见集"，客户端只能申请、不能决定。
 * <p>
 * 三种入参：
 * - 都不传：全库（docs = null）；
 * - 传 categoryId：该分类下已入库的文档；
 * - 传 sources（文档名数组）：这些文档。
 * 两个都传时取交集（前端正常只会传一个，这里做防御）。
 */
@Component
public class KbScopeResolver {

    private static final Logger log = LoggerFactory.getLogger(KbScopeResolver.class);

    private final KbCategoryStore categories;
    private final IndexStore indexStore;

    public KbScopeResolver(KbCategoryStore categories, IndexStore indexStore) {
        this.categories = categories;
        this.indexStore = indexStore;
    }

    /**
     * @param docs  null 表示不限（全库）；非 null 时是"只在这些文档里检索"，且保证非空
     * @param label 给日志/前端提示用的可读名字，例如"规章制度"或"2 个文档"
     */
    public record Scope(Set<String> docs, String label) {
        public boolean isAll() {
            return docs == null;
        }
    }

    public static final Scope ALL = new Scope(null, "全部知识库");

    /**
     * 解析范围（无权限约束，内部任务用：评测、预热、脚本）。参数不合法时抛 IllegalArgumentException，
     * 由 controller 转成前端的 error 事件——宁可让用户看到"这个分类还没有文档"，也不要退化成全库检索。
     */
    public Scope resolve(List<String> sources, String categoryId) {
        return resolve(sources, categoryId, null);
    }

    /**
     * 解析范围 + 权限裁剪。
     * <p>
     * allowedCategories 来自网关注入的 {@code X-User-Scopes}（角色配置的数据范围）：
     * 为 null/空/含 ALL 时不裁剪；否则把"用户请求的范围"与"角色可见分类下的文档"取交集。
     * 交集为空直接报错，绝不退回全库——权限上的静默放大比报错危险得多。
     */
    public Scope resolve(List<String> sources, String categoryId, List<String> allowedCategories) {
        Scope base = resolveBase(sources, categoryId);
        if (unrestricted(allowedCategories)) {
            return base;
        }

        Set<String> allowed = docsOfCategories(allowedCategories);
        if (allowed.isEmpty()) {
            throw new IllegalArgumentException("当前角色的数据范围里没有任何可检索文档，请联系管理员调整角色范围");
        }
        if (base.isAll()) {
            log.debug("scope limited by role: {} docs", allowed.size());
            return new Scope(Set.copyOf(allowed), "权限范围 · " + allowed.size() + " 篇");
        }
        Set<String> keep = new LinkedHashSet<>(base.docs());
        keep.retainAll(allowed);
        if (keep.isEmpty()) {
            throw new IllegalArgumentException("所选范围不在当前角色的数据范围内，请改选有权限的分类");
        }
        return new Scope(Set.copyOf(keep), base.label());
    }

    /** 角色可见分类 → 文档集合。分类已被删除时忽略该条，不让权限配置阻塞检索 */
    public Set<String> docsOfCategories(List<String> allowedCategories) {
        Set<String> out = new LinkedHashSet<>();
        for (String c : allowedCategories) {
            if (c == null || c.isBlank()) continue;
            try {
                out.addAll(docsOfCategory(c.trim()));
            } catch (IllegalArgumentException e) {
                log.warn("角色数据范围里的分类 {} 已失效，已忽略", c);
            }
        }
        return out;
    }

    private static boolean unrestricted(List<String> allowedCategories) {
        if (allowedCategories == null || allowedCategories.isEmpty()) return true;
        for (String c : allowedCategories) {
            if (c != null && "ALL".equalsIgnoreCase(c.trim())) return true;
        }
        return false;
    }

    private Scope resolveBase(List<String> sources, String categoryId) {
        Set<String> indexed = new TreeSet<>(indexStore.documents().keySet());

        boolean hasCat = categoryId != null && !categoryId.isBlank();
        boolean hasDocs = sources != null && !sources.isEmpty();

        if (!hasCat && !hasDocs) {
            return ALL;
        }

        Set<String> picked = null;
        String label = "";

        if (hasCat) {
            picked = docsOfCategory(categoryId);
            String name = KbCategoryStore.UNCATEGORIZED.equals(categoryId)
                    ? "未分类" : categories.nameOf(categoryId);
            label = name == null ? "分类" : name;
            if (picked.isEmpty()) {
                throw new IllegalArgumentException("分类「" + label + "」下还没有已入库文档，请先在知识管理里归入或上传");
            }
        }

        if (hasDocs) {
            Set<String> want = new LinkedHashSet<>();
            for (String s : sources) {
                if (s != null && !s.isBlank()) want.add(s.trim());
            }
            // 只保留还在索引里的文档：文档被删后前端可能还留着旧名字
            want.retainAll(indexed);
            if (want.isEmpty()) {
                throw new IllegalArgumentException("所选文档已不在知识库中，请刷新后重选");
            }
            if (picked == null) {
                picked = want;
                label = want.size() == 1 ? want.iterator().next() : want.size() + " 个文档";
            } else {
                picked.retainAll(want);
                if (picked.isEmpty()) {
                    throw new IllegalArgumentException("所选分类与所选文档没有交集");
                }
                label = label + " · " + picked.size() + " 篇";
            }
        }

        Set<String> frozen = Set.copyOf(picked);
        log.debug("scope resolved: {} -> {}", label, frozen);
        return new Scope(frozen, label);
    }

    /** 某分类下"已入库"的文档。未分类 = 索引里有、但没被任何现存分类认领的文档 */
    private Set<String> docsOfCategory(String categoryId) {
        Map<String, Integer> docs = indexStore.documents();
        Map<String, String> assign = categories.assignments();

        if (KbCategoryStore.UNCATEGORIZED.equals(categoryId)) {
            List<String> rest = new ArrayList<>();
            for (String doc : docs.keySet()) {
                String catId = assign.get(doc);
                if (catId == null || !categories.exists(catId)) rest.add(doc);
            }
            return new LinkedHashSet<>(rest);
        }

        if (!categories.exists(categoryId)) {
            throw new IllegalArgumentException("分类不存在，可能已被删除");
        }
        Set<String> hit = new LinkedHashSet<>();
        for (String doc : docs.keySet()) {
            if (categoryId.equals(assign.get(doc))) hit.add(doc);
        }
        return hit;
    }
}