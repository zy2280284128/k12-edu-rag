package com.example.airag.authService.config;

import com.example.airag.common.error.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

/**
 * 统一错误出口，形状与其它服务一致（ApiError）。
 * 细节只写日志，不写响应体——登录失败不告诉对方是"没这个账号"还是"密码错"。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> onStatus(ResponseStatusException e, HttpServletRequest req) {
        HttpStatus st = HttpStatus.resolve(e.getStatusCode().value());
        if (st == null) st = HttpStatus.INTERNAL_SERVER_ERROR;
        String msg = e.getReason() == null ? st.getReasonPhrase() : e.getReason();
        return ResponseEntity.status(st).body(ApiError.of(st.value(), codeOf(st), msg,
                req.getRequestURI(), UUID.randomUUID().toString()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> onInvalid(MethodArgumentNotValidException e, HttpServletRequest req) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .findFirst().map(f -> f.getField() + " " + f.getDefaultMessage()).orElse("参数不合法");
        return ResponseEntity.badRequest().body(ApiError.of(400, "BAD_REQUEST", msg,
                req.getRequestURI(), UUID.randomUUID().toString()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> onIllegal(IllegalArgumentException e, HttpServletRequest req) {
        return ResponseEntity.badRequest().body(ApiError.of(400, "BAD_REQUEST", e.getMessage(),
                req.getRequestURI(), UUID.randomUUID().toString()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> onOther(Exception e, HttpServletRequest req) {
        log.error("auth-service error on {}", req.getRequestURI(), e);
        return ResponseEntity.internalServerError().body(ApiError.of(500, "INTERNAL_ERROR",
                "服务内部错误，请稍后重试", req.getRequestURI(), UUID.randomUUID().toString()));
    }

    private static String codeOf(HttpStatus st) {
        return switch (st.value()) {
            case 401 -> "UNAUTHORIZED";
            case 403 -> "FORBIDDEN";
            case 404 -> "NOT_FOUND";
            case 409 -> "CONFLICT";
            case 423 -> "ACCOUNT_LOCKED";
            default -> "BAD_REQUEST";
        };
    }
}