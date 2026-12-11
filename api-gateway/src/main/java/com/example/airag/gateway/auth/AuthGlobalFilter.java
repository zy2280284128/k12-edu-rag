package com.example.airag.gateway.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网关鉴权过滤器。一个请求要过四道：
 * <ol>
 *   <li><b>验签</b>：Cookie 里的 JWT 本地验签，失败 401；</li>
 *   <li><b>版本</b>：比对 Redis 里的 token_version，改密/撤权后旧 token 立刻 401；</li>
 *   <li><b>CSRF</b>：写操作要求 header 与 cookie 双提交一致；</li>
 *   <li><b>权限点</b>：按路径查表，角色 admin 直接放行。</li>
 * </ol>
 * 通过后把身份写成 X-User-* 头给下游。注意先删客户端自带的同名头——
 * 否则任何人都能自己伪造一个 X-User-Id 冒充管理员。
 */
@Component
public class AuthGlobalFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(AuthGlobalFilter.class);
    private static final List<String> IDENTITY_HEADERS = List.of(
            "X-User-Id", "X-User-Name", "X-User-Display", "X-User-Roles", "X-User-Scopes");

    private final TokenVerifier verifier;
    private final PermCache perms;
    private final ReactiveStringRedisTemplate redis;
    private final ObjectMapper om;
    private final Environment env;
    private final String cookieAccess;
    private final String cookieCsrf;
    private final boolean enabled;

    public AuthGlobalFilter(TokenVerifier verifier, PermCache perms,
                            ReactiveStringRedisTemplate redis, ObjectMapper om, Environment env) {
        this.verifier = verifier;
        this.perms = perms;
        this.redis = redis;
        this.om = om;
        this.env = env;
        this.cookieAccess = env.getProperty("app.auth.cookie-access", "airag_at");
        this.cookieCsrf = env.getProperty("app.auth.cookie-csrf", "airag_csrf");
        this.enabled = env.getProperty("app.auth.enabled", Boolean.class, true);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getPath().value();
        HttpMethod method = request.getMethod();

        if (!enabled) {
            // 回滚开关：不打鉴权，注入一个固定的"系统用户"，下游代码不用改
            return chain.filter(exchange.mutate().request(withIdentity(request, 1L, "system", "系统", "admin", "ALL")).build());
        }
        if (PermRules.isPublic(path)) {
            return chain.filter(exchange);
        }

        String token = cookie(request, cookieAccess);
        TokenVerifier.Actor actor = verifier.verify(token);
        if (actor == null) {
            return fail(exchange, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "登录已过期，请重新登录");
        }

        return versionOk(actor)
                .flatMap(ok -> {
                    if (!ok) {
                        return fail(exchange, HttpStatus.UNAUTHORIZED, "TOKEN_REVOKED",
                                "登录状态已失效（密码或权限发生变更），请重新登录");
                    }
                    if (isUnsafe(method) && !csrfOk(request)) {
                        return fail(exchange, HttpStatus.FORBIDDEN, "CSRF_FAILED",
                                "请求校验失败，请刷新页面后重试");
                    }
                    String need = PermRules.required(method, path);
                    if (need == null || actor.roles().contains("admin")) {
                        return chain.filter(exchange.mutate().request(withIdentity(request,
                                actor.userId(), actor.username(), actor.displayName(),
                                String.join(",", actor.roles()), String.join(",", actor.scopes()))).build());
                    }
                    return perms.permsOf(actor.roles()).flatMap(set -> {
                        if (set.contains(need)) {
                            return chain.filter(exchange.mutate().request(withIdentity(request,
                                    actor.userId(), actor.username(), actor.displayName(),
                                    String.join(",", actor.roles()), String.join(",", actor.scopes()))).build());
                        }
                        log.info("403 {} {} need={} roles={}", method, path, need, actor.roles());
                        return fail(exchange, HttpStatus.FORBIDDEN, "FORBIDDEN",
                                "当前账号没有该操作权限（" + need + "）");
                    });
                });
    }

    /** Redis 里没有版本号（键过期/Redis 挂了）时放行：签名仍然有效，暴露窗口由 30 分钟 access 上限兜住 */
    private Mono<Boolean> versionOk(TokenVerifier.Actor actor) {
        return redis.opsForValue().get("auth:uv:" + actor.userId())
                .timeout(Duration.ofMillis(300))
                .map(v -> {
                    try {
                        return Integer.parseInt(v) == actor.version();
                    } catch (NumberFormatException e) {
                        return true;
                    }
                })
                .onErrorResume(e -> Mono.just(true));
    }

    private boolean isUnsafe(HttpMethod m) {
        return m == HttpMethod.POST || m == HttpMethod.PUT
                || m == HttpMethod.PATCH || m == HttpMethod.DELETE;
    }

    /**
     * 双提交校验：CSRF token 存在 cookie 里（JS 可读），前端把它回填到 X-CSRF-Token 头。
     * 跨站攻击者能自动带上 cookie，但读不到 cookie 的值，也就拼不出这个头。
     */
    private boolean csrfOk(ServerHttpRequest request) {
        String path = request.getPath().value();
        if (path.startsWith("/api/auth/login") || path.startsWith("/api/auth/refresh")) return true;
        String cookie = cookie(request, cookieCsrf);
        String header = request.getHeaders().getFirst("X-CSRF-Token");
        return cookie != null && !cookie.isBlank() && cookie.equals(header);
    }

    private ServerHttpRequest withIdentity(ServerHttpRequest request, long uid, String username,
                                          String displayName, String roles, String scopes) {
        return request.mutate().headers(h -> {
            IDENTITY_HEADERS.forEach(h::remove);
            h.set("X-User-Id", String.valueOf(uid));
            h.set("X-User-Name", nullSafe(username));
            h.set("X-User-Display", nullSafe(displayName));
            h.set("X-User-Roles", nullSafe(roles));
            h.set("X-User-Scopes", nullSafe(scopes));
        }).build();
    }

    private Mono<Void> fail(ServerWebExchange exchange, HttpStatus status, String code, String message) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", status.value());
        body.put("code", code);
        body.put("message", message);
        body.put("path", exchange.getRequest().getPath().value());
        byte[] bytes;
        try {
            bytes = om.writeValueAsBytes(body);
        } catch (Exception e) {
            bytes = ("{\"status\":" + status.value() + ",\"code\":\"" + code + "\"}").getBytes(StandardCharsets.UTF_8);
        }
        DataBuffer buf = response.bufferFactory().wrap(bytes);
        return response.writeWith(Mono.just(buf));
    }

    private static String cookie(ServerHttpRequest request, String name) {
        HttpCookie c = request.getCookies().getFirst(name);
        return c == null ? null : c.getValue();
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }

    @Override
    public int getOrder() {
        return -100;
    }
}