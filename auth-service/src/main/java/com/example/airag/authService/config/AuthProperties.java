package com.example.airag.authService.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 鉴权配置。全部走环境变量（config/secrets.env），不写死在 yml 里。
 */
@Component
@ConfigurationProperties(prefix = "app.auth")
public class AuthProperties {

    private String jwtSecret;
    private String jwtIssuer = "airag";
    private int accessTtlMinutes = 30;
    private int refreshTtlDays = 7;
    private String cookieAccess = "airag_at";
    private String cookieRefresh = "airag_rt";
    private String cookieCsrf = "airag_csrf";
    private boolean cookieSecure = false;
    private int maxFailCount = 5;
    private int lockMinutes = 10;
    private String bootstrapToken;
    private boolean enabled = true;

    public String getJwtSecret() { return jwtSecret; }
    public void setJwtSecret(String jwtSecret) { this.jwtSecret = jwtSecret; }
    public String getJwtIssuer() { return jwtIssuer; }
    public void setJwtIssuer(String jwtIssuer) { this.jwtIssuer = jwtIssuer; }
    public int getAccessTtlMinutes() { return accessTtlMinutes; }
    public void setAccessTtlMinutes(int v) { this.accessTtlMinutes = v; }
    public int getRefreshTtlDays() { return refreshTtlDays; }
    public void setRefreshTtlDays(int v) { this.refreshTtlDays = v; }
    public String getCookieAccess() { return cookieAccess; }
    public void setCookieAccess(String v) { this.cookieAccess = v; }
    public String getCookieRefresh() { return cookieRefresh; }
    public void setCookieRefresh(String v) { this.cookieRefresh = v; }
    public String getCookieCsrf() { return cookieCsrf; }
    public void setCookieCsrf(String v) { this.cookieCsrf = v; }
    public boolean isCookieSecure() { return cookieSecure; }
    public void setCookieSecure(boolean v) { this.cookieSecure = v; }
    public int getMaxFailCount() { return maxFailCount; }
    public void setMaxFailCount(int v) { this.maxFailCount = v; }
    public int getLockMinutes() { return lockMinutes; }
    public void setLockMinutes(int v) { this.lockMinutes = v; }
    public String getBootstrapToken() { return bootstrapToken; }
    public void setBootstrapToken(String v) { this.bootstrapToken = v; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean v) { this.enabled = v; }

    /** 密钥太短直接拒绝启动：HS256 需要 ≥256 bit，否则会在运行期才抛 */
    public byte[] secretBytes() {
        if (jwtSecret == null
                || jwtSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("AUTH_JWT_SECRET 未配置或长度不足 32 字节，auth-service 拒绝启动");
        }
        return jwtSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}