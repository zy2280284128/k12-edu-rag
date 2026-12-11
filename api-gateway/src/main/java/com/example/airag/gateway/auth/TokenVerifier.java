package com.example.airag.gateway.auth;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 网关侧 JWT 验签。
 * <p>
 * 只做本地验签，不回查 auth-service：签名和过期时间都在 token 里，
 * 每请求回查一次数据库等于把网关变成新的单点。撤权走 token_version（见 AuthGlobalFilter）。
 */
@Component
public class TokenVerifier {

    private static final Logger log = LoggerFactory.getLogger(TokenVerifier.class);

    private final SecretKey key;

    public TokenVerifier(Environment env) {
        String secret = env.getProperty("app.auth.jwt-secret", "");
        if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            log.warn("AUTH_JWT_SECRET 缺失或过短（<32 字节），网关将拒绝一切未签名请求");
            this.key = null;
        } else {
            this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        }
    }

    public record Actor(long userId, String username, String displayName,
                        int version, List<String> roles, List<String> scopes) {
    }

    public Actor verify(String token) {
        if (key == null || token == null || token.isBlank()) return null;
        try {
            Claims c = Jwts.parser().verifyWith(key).build()
                    .parseSignedClaims(token).getPayload();
            return new Actor(
                    Long.parseLong(c.getSubject()),
                    c.get("uname", String.class),
                    c.get("dname", String.class),
                    c.get("ver", Integer.class) == null ? 0 : c.get("ver", Integer.class),
                    list(c.get("roles")),
                    list(c.get("scopes")));
        } catch (Exception e) {
            return null;
        }
    }

    private static List<String> list(Object v) {
        if (v instanceof List<?> l) return l.stream().map(String::valueOf).toList();
        return List.of();
    }
}