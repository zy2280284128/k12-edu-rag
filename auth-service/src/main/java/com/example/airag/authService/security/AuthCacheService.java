package com.example.airag.authService.security;

import com.example.airag.authService.config.AuthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * 跨进程共享的状态，只放两类东西：
 * <ul>
 *   <li>{@code auth:uv:{uid}} = token_version。网关每个请求读一次（~1ms），
 *       比让它回查 MySQL 便宜三个数量级；改密/改角色时写新版本号，旧 token 立刻失效。</li>
 *   <li>{@code auth:rp:{role}} = 该角色的权限点；{@code auth:sc:{role}} = 数据范围。
 *       网关按角色取并集，避免每请求调一次 auth-service。</li>
 * </ul>
 * 两类键都可有可无：Redis 挂了只是退化成"等到 access token 自然过期"，
 * 不影响登录和权限判定本身（权限点原始数据在 MySQL）。
 */
@Component
public class AuthCacheService {

    private static final Logger log = LoggerFactory.getLogger(AuthCacheService.class);
    private static final Duration ROLE_TTL = Duration.ofSeconds(300);

    private final StringRedisTemplate redis;
    private final AuthProperties props;

    public AuthCacheService(StringRedisTemplate redis, AuthProperties props) {
        this.redis = redis;
        this.props = props;
    }

    public String uvKey(long userId) {
        return "auth:uv:" + userId;
    }

    public String rolePermKey(String roleCode) {
        return "auth:rp:" + roleCode;
    }

    public String roleScopeKey(String roleCode) {
        return "auth:sc:" + roleCode;
    }

    /** 登录/刷新后写一次；TTL 比 access 略长，保证 token 有效期内键不会先过期 */
    public void putUserVersion(long userId, int version) {
        try {
            redis.opsForValue().set(uvKey(userId), String.valueOf(version),
                    Duration.ofSeconds(props.getAccessTtlMinutes() * 60L + 600));
        } catch (Exception e) {
            log.warn("写 Redis token_version 失败（不影响登录）: {}", e.getMessage());
        }
    }

    public void putRolePerms(String roleCode, List<String> perms) {
        try {
            redis.opsForValue().set(rolePermKey(roleCode), String.join(",", perms), ROLE_TTL);
        } catch (Exception e) {
            log.warn("写 Redis 角色权限失败: {}", e.getMessage());
        }
    }

    public void putRoleScopes(String roleCode, List<String> scopes) {
        try {
            redis.opsForValue().set(roleScopeKey(roleCode), String.join(",", scopes), ROLE_TTL);
        } catch (Exception e) {
            log.warn("写 Redis 角色范围失败: {}", e.getMessage());
        }
    }

    /** 改权限/改角色后清掉该角色缓存，网关下次回源 */
    public void evictRole(String roleCode) {
        try {
            redis.delete(List.of(rolePermKey(roleCode), roleScopeKey(roleCode)));
        } catch (Exception e) {
            log.warn("清 Redis 角色缓存失败: {}", e.getMessage());
        }
    }
}