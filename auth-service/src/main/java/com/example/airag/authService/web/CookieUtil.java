package com.example.airag.authService.web;

import com.example.airag.authService.config.AuthProperties;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Cookie 读写。
 * <p>
 * 为什么用 Cookie 而不是 Authorization 头：{@code POST /api/chat/stream} 是 SSE，
 * 前端只能用 EventSource，而 EventSource 不能带自定义头。token 放 header 的方案
 * 在这个项目上从第一天就跑不通，不如一开始就按 Cookie 设计，再补 CSRF。
 */
@Component
public class CookieUtil {

    private final AuthProperties props;

    public CookieUtil(AuthProperties props) {
        this.props = props;
    }

    public void writeAccess(HttpHeaders h, String token) {
        h.add(HttpHeaders.SET_COOKIE, build(props.getCookieAccess(), token,
                Duration.ofMinutes(props.getAccessTtlMinutes()), "/", true));
    }

    public void writeRefresh(HttpHeaders h, String token) {
        h.add(HttpHeaders.SET_COOKIE, build(props.getCookieRefresh(), token,
                Duration.ofDays(props.getRefreshTtlDays()), "/api/auth", true));
    }

    /** CSRF 令牌必须能被 JS 读到（双提交），所以 HttpOnly = false */
    public void writeCsrf(HttpHeaders h, String token) {
        h.add(HttpHeaders.SET_COOKIE, build(props.getCookieCsrf(), token,
                Duration.ofDays(props.getRefreshTtlDays()), "/", false));
    }

    public void clearAll(HttpHeaders h) {
        h.add(HttpHeaders.SET_COOKIE, build(props.getCookieAccess(), "", Duration.ZERO, "/", true));
        h.add(HttpHeaders.SET_COOKIE, build(props.getCookieRefresh(), "", Duration.ZERO, "/api/auth", true));
        h.add(HttpHeaders.SET_COOKIE, build(props.getCookieCsrf(), "", Duration.ZERO, "/", false));
    }

    public String accessName() {
        return props.getCookieAccess();
    }

    public String refreshName() {
        return props.getCookieRefresh();
    }

    public String csrfName() {
        return props.getCookieCsrf();
    }

    private String build(String name, String value, Duration maxAge, String path, boolean httpOnly) {
        return ResponseCookie.from(name, value)
                .httpOnly(httpOnly)
                .secure(props.isCookieSecure())
                .sameSite("Lax")
                .path(path)
                .maxAge(maxAge)
                .build()
                .toString();
    }
}