package com.example.airag.authService.controller;

import com.example.airag.authService.mapper.AuthRelationMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 服务间接口：只给网关用。
 * <p>
 * 网关拿不到 Redis 里的角色权限时回源这里，避免"Redis 一挂全站 403"。
 * 注意这个前缀在网关没有路由（外部打不进来），并且 auth-service 绑 127.0.0.1。
 */
@RestController
@RequestMapping("/internal")
public class InternalAuthController {

    private final AuthRelationMapper relationMapper;

    public InternalAuthController(AuthRelationMapper relationMapper) {
        this.relationMapper = relationMapper;
    }

    @GetMapping("/perms")
    public Map<String, Object> perms(@RequestParam List<String> roles) {
        if (roles == null || roles.isEmpty()) {
            return Map.of("perms", List.of(), "scopes", List.of());
        }
        return Map.of(
                "perms", relationMapper.permCodesOfRoles(roles),
                "scopes", relationMapper.scopesOfRoles(roles));
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "UP", "service", "auth-service");
    }
}