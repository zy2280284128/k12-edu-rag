package com.example.airag.gateway.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 角色 → 权限点集合。
 * <p>
 * 三级取数：进程内缓存（60s） → Redis（auth-service 写入，多实例共享）→ auth-service 回源。
 * 为什么不用"每请求问一次 auth-service"：问答接口是 SSE，一次请求能挂 60s，
 * 期间再插一次同步 RPC 完全没有意义；而权限集合本身变化极少，缓存 60 秒的代价可以接受。
 */
@Component
public class PermCache {

    private static final Logger log = LoggerFactory.getLogger(PermCache.class);
    private static final long TTL_MS = 60_000;

    private record Entry(Set<String> perms, long expireAt) {
    }

    private final Map<String, Entry> local = new ConcurrentHashMap<>();
    private final ReactiveStringRedisTemplate redis;
    private final WebClient client;
    private final boolean redisEnabled;

    public PermCache(ReactiveStringRedisTemplate redis, Environment env) {
        this.redis = redis;
        String authUrl = env.getProperty("AUTH_URL", "http://localhost:8085");
        this.client = WebClient.builder().baseUrl(authUrl).build();
        this.redisEnabled = env.getProperty("app.auth.redis-enabled", Boolean.class, true);
    }

    public Mono<Set<String>> permsOf(List<String> roles) {
        if (roles == null || roles.isEmpty()) return Mono.just(Set.of());
        String key = String.join(",", roles);
        Entry e = local.get(key);
        if (e != null && e.expireAt() > System.currentTimeMillis()) {
            return Mono.just(e.perms());
        }
        return load(key, roles);
    }

    private Mono<Set<String>> load(String key, List<String> roles) {
        List<String> redisKeys = roles.stream().map(r -> "auth:rp:" + r).toList();
        Mono<List<String>> fromRedis = redisEnabled
                ? redis.opsForValue().multiGet(redisKeys)
                        .timeout(Duration.ofMillis(300))
                        .onErrorResume(err -> Mono.just(new ArrayList<>()))
                : Mono.just(new ArrayList<>());

        return fromRedis.flatMap(values -> {
            Set<String> merged = new LinkedHashSet<>();
            boolean complete = values != null && !values.isEmpty();
            if (values != null) {
                for (String v : values) {
                    if (v == null) {
                        complete = false;
                        continue;
                    }
                    if (!v.isBlank()) merged.addAll(Arrays.asList(v.split(",")));
                }
            }
            if (complete && !merged.isEmpty()) {
                put(key, merged);
                return Mono.just(merged);
            }
            return fromAuthService(roles, key);
        });
    }

    @SuppressWarnings("unchecked")
    private Mono<Set<String>> fromAuthService(List<String> roles, String key) {
        String q = String.join(",", roles);
        return client.get()
                .uri(uri -> uri.path("/internal/perms").queryParam("roles", q).build())
                .retrieve()
                .bodyToMono(Map.class)
                .timeout(Duration.ofMillis(800))
                .map(m -> {
                    Object raw = m == null ? null : m.get("perms");
                    Set<String> set = new LinkedHashSet<>();
                    if (raw instanceof List<?> l) {
                        l.forEach(v -> set.add(String.valueOf(v)));
                    }
                    return set;
                })
                .doOnNext(set -> put(key, set))
                .onErrorResume(err -> {
                    // auth-service 也不可用：保守放行"登录即可"的接口，需要权限点的会 403。
                    // 这里不 fail-open 成"全部权限"——宁可少用，不可越权。
                    log.warn("取角色权限失败 roles={} err={}", roles, err.toString());
                    return Mono.just(Set.of());
                });
    }

    private void put(String key, Set<String> perms) {
        local.put(key, new Entry(Set.copyOf(perms), System.currentTimeMillis() + TTL_MS));
    }

    /** 权限变更后（auth-service 已清 Redis）让网关的进程内缓存也尽快过期 */
    public void invalidateAll() {
        local.clear();
    }
}