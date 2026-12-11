package com.example.airag.knowledgeService.config;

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
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.server.ResponseStatusException;

/**
 * 统一错误结构：客户端只看到规范化 JSON，绝不返回堆栈。
 * <p>
 * 历史实现只有 IllegalArgumentException + Exception 两个 handler，
 * 结果 {@code ResponseStatusException(400)}（RpcController 的 scope 解析就是抛它）
 * 和其他框架 4xx 全被兜成 500，前端拿到"服务内部错误"，真正原因（分类下没文档）反而被埋了。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> badRequest(IllegalArgumentException e, HttpServletRequest req) {
        return build(HttpStatus.BAD_REQUEST, "BAD_REQUEST", e.getMessage(), req);
    }

    /** 上传超限：给明确的 413，而不是让用户看到"服务内部错误" */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiError> tooLarge(MaxUploadSizeExceededException e, HttpServletRequest req) {
        return build(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                "文件超过 50MB 上限，请拆分后再上传", req);
    }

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
        // 框架自带的 4xx（405 方法不支持、415 媒体类型、404 等）大多**不**继承 ErrorResponseException，
        // 但都实现了 ErrorResponse 接口。只按 ErrorResponseException 匹配会漏掉它们，
        // 结果"你用 GET 调了 POST 接口"被报成"服务内部错误"——这次就是被冒烟用例抓出来的。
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
        Object rid = req.getAttribute("requestId");
        String requestId = rid == null ? "-" : String.valueOf(rid);
        return ResponseEntity.status(status)
                .body(ApiError.of(status.value(), code, message, req.getRequestURI(), requestId));
    }
}