package com.example.airag.authService.controller;

import com.example.airag.authService.dto.AuthDtos;
import com.example.airag.authService.entity.SysUser;
import com.example.airag.authService.mapper.SysUserMapper;
import com.example.airag.authService.service.AuthService;
import com.example.airag.authService.web.CookieUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

/** 认证入口：登录 / 刷新 / 登出 / 我是谁 / 改密 / 首次建管理员。 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final AuthService authService;
    private final CookieUtil cookies;
    private final SysUserMapper userMapper;

    public AuthController(AuthService authService, CookieUtil cookies, SysUserMapper userMapper) {
        this.authService = authService;
        this.cookies = cookies;
        this.userMapper = userMapper;
    }

    @PostMapping("/login")
    public AuthDtos.LoginResponse login(@RequestBody AuthDtos.LoginRequest req,
                                        HttpServletRequest request, HttpServletResponse response) {
        AuthService.Tokens t = authService.login(req.username(), req.password(),
                clientIp(request), request.getHeader("User-Agent"));
        HttpHeaders h = new HttpHeaders();
        cookies.writeAccess(h, t.accessToken());
        cookies.writeRefresh(h, t.refreshToken());
        cookies.writeCsrf(h, newCsrf());
        copyCookies(h, response);
        return t.profile();
    }

    @PostMapping("/refresh")
    public AuthDtos.LoginResponse refresh(HttpServletRequest request, HttpServletResponse response) {
        String raw = readCookie(request, cookies.refreshName());
        AuthService.Tokens t = authService.refresh(raw, clientIp(request));
        HttpHeaders h = new HttpHeaders();
        cookies.writeAccess(h, t.accessToken());
        cookies.writeRefresh(h, t.refreshToken());
        cookies.writeCsrf(h, newCsrf());
        copyCookies(h, response);
        return t.profile();
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest request, HttpServletResponse response) {
        authService.logout(readCookie(request, cookies.refreshName()));
        HttpHeaders h = new HttpHeaders();
        cookies.clearAll(h);
        copyCookies(h, response);
        return Map.of("ok", true);
    }

    /** 前端每次进页面都调它：没有 401 就说明已登录，顺便拿到权限点渲染菜单 */
    @GetMapping("/me")
    public AuthDtos.MeView me(@RequestHeader("X-User-Id") long userId) {
        return authService.me(userId);
    }

    @PostMapping("/password")
    public Map<String, Object> changePassword(@RequestHeader("X-User-Id") long userId,
                                              @RequestBody AuthDtos.PasswordRequest req,
                                              HttpServletResponse response) {
        authService.changePassword(userId, req.oldPassword(), req.newPassword());
        HttpHeaders h = new HttpHeaders();
        cookies.clearAll(h);
        copyCookies(h, response);
        return Map.of("ok", true, "message", "密码已修改，请重新登录");
    }

    /**
     * 首个管理员。只在用户表为空时可用，且必须带上 AUTH_BOOTSTRAP_TOKEN，
     * 避免"部署完忘了建账号"变成"任何人都能建一个管理员"。
     */
    @PostMapping("/bootstrap")
    public Map<String, Object> bootstrap(@RequestBody AuthDtos.LoginRequest req,
                                         @RequestHeader(value = "X-Bootstrap-Token", required = false) String token,
                                         org.springframework.core.env.Environment env) {
        String expected = env.getProperty("app.auth.bootstrap-token", "");
        if (expected == null || expected.isBlank() || !expected.equals(token)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "bootstrap 未开启");
        }
        if (userMapper.selectCount(null) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已存在账号，bootstrap 关闭");
        }
        authService.validatePassword(req.password());
        SysUser u = new SysUser();
        u.setUsername(req.username());
        u.setPasswordHash(new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(10)
                .encode(req.password()));
        u.setDisplayName(req.username());
        u.setStatus(1);
        u.setTokenVersion(0);
        u.setFailedCount(0);
        u.setTenantId(1L);
        userMapper.insert(u);
        return Map.of("ok", true, "userId", u.getId());
    }

    private static String newCsrf() {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static void copyCookies(HttpHeaders h, HttpServletResponse response) {
        for (String c : h.getOrEmpty(HttpHeaders.SET_COOKIE)) {
            response.addHeader(HttpHeaders.SET_COOKIE, c);
        }
    }

    static String readCookie(HttpServletRequest request, String name) {
        Cookie[] cs = request.getCookies();
        if (cs == null) return null;
        for (Cookie c : cs) {
            if (name.equals(c.getName())) return c.getValue();
        }
        return null;
    }

    static String clientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) return xff.split(",")[0].trim();
        return request.getRemoteAddr();
    }

    /** 供其他 controller 复用的用户名兜底（仅本地直连调试用，线上一定带 X-User-Name） */
    String fallbackName(long userId) {
        SysUser u = userMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getId, userId).last("limit 1"));
        return u == null ? "unknown" : u.getUsername();
    }
}