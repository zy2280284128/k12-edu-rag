package com.example.airag.common.dto;

import java.util.List;

/**
 * 范围解析结果。
 *
 * @param docs  null = 全库；非 null = 只在这些文档里检索（保证非空）
 * @param label 可读标签
 */
public record ScopeResponse(List<String> docs, String label) {
    public static final ScopeResponse ALL = new ScopeResponse(null, "全部知识库");
}
