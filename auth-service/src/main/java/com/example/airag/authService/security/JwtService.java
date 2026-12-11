package com.example.airag.authService.security;

import com.example.airag.authService.config.AuthProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/**
 * JWT 签发与解析（HS256）。
 * <p>
 * token 里只放"我是谁 + 角色 + 数据范围 + 版本号"，不放权限点：
 * 权限点是可变的，放进去就固化到过期为止；角色和数据范围变了要能立刻生效，
 * 靠的是 {@code ver}（token_version）——改一次版本号，旧 token 全废。
 */
@Component
public class JwtService {

    private final AuthProperties props;
    private final SecretKey key;

    public JwtService(AuthProperties props) {
        this.props = props;
        this.key = Keys.hmacShaKeyFor(props.secretBytes());
    }

    /** 解析出来的身份。roles/scopes 已在签发时快照，不再回查 DB */
    public record Actor(long userId, String username, String displayName, int version,
                        List<String> roles, List<String> scopes) {
    }

    public String issue(Actor actor, Instant now) {
        Instant exp = now.plusSeconds(props.getAccessTtlMinutes() * 60L);
        return Jwts.builder()
                .issuer(props.getJwtIssuer())
                .subject(String.valueOf(actor.userId()))
                .id(UUID.randomUUID().toString())
                .claim("uname", actor.username())
                .claim("dname", actor.displayName())
                .claim("ver", actor.version())
                .claim("roles", actor.roles())
                .claim("scopes", actor.scopes())
                .issuedAt(Date.from(now))
                .expiration(Date.from(exp))
                .signWith(key)
                .compact();
    }

    /**
     * 校验签名与过期。任何异常都返回 null——调用方只关心"有效/无效"，
     * 不关心是过期还是签名错（细节写日志，不回给前端）。
     */
    public Actor parse(String token) {
        if (token == null || token.isBlank()) return null;
        try {
            Claims c = Jwts.parser()
                    .verifyWith(key)
                    .requireIssuer(props.getJwtIssuer())
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            long uid = Long.parseLong(c.getSubject());
            Integer ver = c.get("ver", Integer.class);
            List<String> roles = stringList(c.get("roles"));
            List<String> scopes = stringList(c.get("scopes"));
            return new Actor(uid,
                    c.get("uname", String.class),
                    c.get("dname", String.class),
                    ver == null ? 0 : ver,
                    roles, scopes);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object v) {
        if (v instanceof List<?> l) {
            return l.stream().map(String::valueOf).toList();
        }
        return List.of();
    }

    public int accessTtlSeconds() {
        return props.getAccessTtlMinutes() * 60;
    }
}