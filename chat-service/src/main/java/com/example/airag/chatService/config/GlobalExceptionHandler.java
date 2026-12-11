package com.example.airag.chatService.config;

import com.example.airag.common.error.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/**
 * 统一错误结构：客户端只看到规范化 JSON，绝不返回堆栈。
 * <p>
 * 与 knowledge-service 的同名类保持同一份契约（{@link ApiError}）。
 * 这两个类之所以各放一份、而不是塞进 common：common 是纯 DTO 模块，
 * 不想让它为了一段 advice 把整个 spring-web 拖成传递依赖。
 * <p>
 * 覆盖顺序说明：Spring 会选最具体的 handler。
 * - 业务参数错误（IllegalArgumentException）→ 400
 * - 依赖不可用（IllegalStateException，如 knowledge-service 挂了）→ 503
 * - 框架自带的 4xx/5xx（404 静态资源、405 方法不支持、ResponseStatusException）→ 保留原状态码
 * - 其余 → 500，日志留堆栈、响应留人话
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> badRequest(IllegalArgumentException e, HttpServletRequest req) {
        return build(HttpStatus.BAD_REQUEST, "BAD_REQUEST", e.getMessage(), req);
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiError> unavailable(IllegalStateException e, HttpServletRequest req) {
        log.warn("dependency error on {}: {}", req.getRequestURI(), e.getMessage());
        return build(HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE", e.getMessage(), req);
    }

    /** 框架抛出的 404/405 等：保留原状态码，否则会被下面的兜底吞成 500 */
    @ExceptionHandler(ErrorResponseException.class)
    public ResponseEntity<ApiError> springError(ErrorResponseException e, HttpServletRequest req) {
        HttpStatus status = HttpStatus.valueOf(e.getStatusCode().value());
        String detail = e.getBody() == null ? null : e.getBody().getDetail();
        return build(status, "HTTP_" + status.value(),
                detail == null || detail.isBlank() ? status.getReasonPhrase() : detail, req);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> responseStatus(ResponseStatusException e, HttpServletRequest req) {
        HttpStatus status = HttpStatus.valueOf(e.getStatusCode().value());
        String reason = e.getReason() == null ? status.getReasonPhrase() : e.getReason();
        return build(status, "HTTP_" + status.value(), reason, req);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> internal(Exception e, HttpServletRequest req) {
        // 同 knowledge-service：405/415 这类框架异常只实现 ErrorResponse 接口，
        // 不处理就会被报成 500，误导排查方向。
        if (e instanceof ErrorResponse er) {
            HttpStatus status = HttpStatus.valueOf(er.getStatusCode().value());
            String detail = er.getBody() == null ? null : er.getBody().getDetail();
            log.warn("framework error on {}: {} {}", req.getRequestURI(), status.value(), detail);
            return build(status, "HTTP_" + status.value(),
                    detail == null || detail.isBlank() ? status.getReasonPhrase() : detail, req);
        }
        log.error("unhandled error on {}", req.getRequestURI(), e);
        return build(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                "服务内部错误，请稍后重试", req);
    }

    private ResponseEntity<ApiError> build(HttpStatus status, String code, String message,
                                           HttpServletRequest req) {
        return ResponseEntity.status(status)
                .body(ApiError.of(status.value(), code, message, req.getRequestURI(), "-"));
    }
}