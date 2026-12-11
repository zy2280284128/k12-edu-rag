package com.example.airag.common.error;

import java.time.Instant;

/**
 * 统一错误结构。所有服务返回同一形状，网关无需解析各服务的私有错误体。
 * 注意：message 是面向用户的可读文案，绝不包含堆栈或内部细节。
 */
public record ApiError(
        Instant timestamp,
        int status,
        String code,
        String message,
        String path,
        String requestId
) {
    public static ApiError of(int status, String code, String message, String path, String requestId) {
        return new ApiError(Instant.now(), status, code, message, path, requestId);
    }
}
