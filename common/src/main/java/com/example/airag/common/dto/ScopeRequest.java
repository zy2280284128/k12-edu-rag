package com.example.airag.common.dto;

import java.util.List;

/**
 * 知识库范围解析请求：把 sources/categoryId 翻译成一组文档名。
 * <p>
 * allowedCategories 是网关从 JWT 解出来、以 {@code X-User-Scopes} 头传下来的"角色可见分类"：
 * null / 空 / 含 "ALL" 表示不限（管理员，或角色本身没配数据范围）；否则是分类 id 列表。
 * 它和前端传的 sources/categoryId 是两回事——前者是权限、后者是用户选择，
 * 服务端取交集，用户选得再宽也出不了自己的权限范围。
 */
public record ScopeRequest(List<String> sources, String categoryId, List<String> allowedCategories) {

    /** 兼容没有用户上下文的内部调用（评测服务、预热脚本） */
    public ScopeRequest(List<String> sources, String categoryId) {
        this(sources, categoryId, null);
    }
}