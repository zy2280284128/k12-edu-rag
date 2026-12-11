package com.example.airag.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.reactive.error.ErrorWebExceptionHandler;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/**
 * 网关统一错误出口。
 * <p>
 * 为什么需要：Spring Cloud Gateway 默认在"上游连不上"时直接抛 500，
 * 响应体是框架默认的 error JSON，日志里则是一整段 Netty 堆栈。
 * 对使用者来说，"知识服务没启动"和"网关自己写了个空指针"长得一模一样，
 * 排查只能靠翻日志——这是微服务入口最不该有的体验。
 * <p>
 * 这里把三类情况分开：
 * <ul>
 *   <li>连不上 / 解析不到主机 → {@code 503 UPSTREAM_UNAVAILABLE}</li>
 *   <li>上游超时 → {@code 504 UPSTREAM_TIMEOUT}</li>
 *   <li>框架自己的 4xx（含 404 无路由）→ 保留原状态码</li>
 * </ul>
 * 响应结构与各服务的 ApiError 对齐，前端只写一套错误处理。
 */
@Component
@Order(-2)
public class GatewayErrorHandler implements ErrorWebExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GatewayErrorHandler.class);

    private final ObjectMapper om;

    public GatewayErrorHandler(ObjectMapper om) {
        this.om = om;
    }

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        ServerHttpResponse response = exchange.getResponse();
        if (response.isCommitted()) {
            // 已经往外写了一半，改不了状态码，交回给框架
            return Mono.error(ex);
        }

        String path = exchange.getRequest().getPath().value();
        Throwable cause = rootCause(ex);

        HttpStatusCode status = HttpStatus.INTERNAL_SERVER_ERROR;
        String code = "INTERNAL_ERROR";
        String message = "网关处理请求失败，请稍后重试";

        if (cause instanceof ConnectException || cause instanceof UnknownHostException) {
            status = HttpStatus.SERVICE_UNAVAILABLE;
            code = "UPSTREAM_UNAVAILABLE";
            message = "后端服务暂不可用（网关连接不到上游），请确认对应服务已启动";
            log.warn("upstream unreachable: {} {} -> {}", exchange.getRequest().getMethod(), path,
                    cause.getMessage());
        } else if (cause instanceof TimeoutException) {
            status = HttpStatus.GATEWAY_TIMEOUT;
            code = "UPSTREAM_TIMEOUT";
            message = "后端服务响应超时，请稍后重试";
            log.warn("upstream timeout: {} {}", exchange.getRequest().getMethod(), path);
        } else if (ex instanceof ResponseStatusException rse) {
            status = rse.getStatusCode();
            code = "HTTP_" + status.value();
            message = switch (status.value()) {
                case 404 -> "接口或资源不存在";
                case 405 -> "请求方法不被支持";
                default -> rse.getReason() == null ? "请求未被受理" : rse.getReason();
            };
        } else {
            log.error("gateway error on {} {}", exchange.getRequest().getMethod(), path, ex);
        }

        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", status.value());
        body.put("code", code);
        body.put("message", message);
        body.put("path", path);

        byte[] bytes;
        try {
            bytes = om.writeValueAsBytes(body);
        } catch (Exception e) {
            bytes = "{\"status\":500,\"code\":\"INTERNAL_ERROR\"}".getBytes();
        }
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
    }

    /** 剥到最内层原因：网关会把 ConnectException 包两三层 */
    private static Throwable rootCause(Throwable ex) {
        Throwable cur = ex;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur;
    }
}