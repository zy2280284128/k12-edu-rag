package com.example.airag.authService.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.example.airag.authService.config.AuthProperties;
import com.example.airag.authService.dto.AuthDtos;
import com.example.airag.authService.entity.SysLoginLog;
import com.example.airag.authService.entity.SysRefreshToken;
import com.example.airag.authService.entity.SysRole;
import com.example.airag.authService.entity.SysUser;
import com.example.airag.authService.mapper.AuthRelationMapper;
import com.example.airag.authService.mapper.SysLoginLogMapper;
import com.example.airag.authService.mapper.SysRefreshTokenMapper;
import com.example.airag.authService.mapper.SysUserMapper;
import com.example.airag.authService.security.AuthCacheService;
import com.example.airag.authService.security.JwtService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 登录 / 刷新 / 登出 / 改密。
 * <p>
 * 两个刻意的设计：
 * 1. 登录失败一律返回"用户名或密码错误"，不区分账号不存在——避免被当成账号枚举接口；
 * 2. refresh 一次性使用，用过的再拿来换 → 判定为泄露重放，直接把这个用户所有会话全部踢掉。
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SysUserMapper userMapper;
    private final SysRefreshTokenMapper tokenMapper;
    private final SysLoginLogMapper loginLogMapper;
    private final AuthRelationMapper relationMapper;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final AuthCacheService cache;
    private final AuthProperties props;

    public AuthService(SysUserMapper userMapper, SysRefreshTokenMapper tokenMapper,
                       SysLoginLogMapper loginLogMapper, AuthRelationMapper relationMapper,
                       PasswordEncoder encoder, JwtService jwt,
                       AuthCacheService cache, AuthProperties props) {
        this.userMapper = userMapper;
        this.tokenMapper = tokenMapper;
        this.loginLogMapper = loginLogMapper;
        this.relationMapper = relationMapper;
        this.encoder = encoder;
        this.jwt = jwt;
        this.cache = cache;
        this.props = props;
    }

    /** 一次登录成功的产物：两个原始 token 交给 controller 写 Cookie */
    public record Tokens(String accessToken, String refreshToken, AuthDtos.LoginResponse profile) {
    }

    @Transactional
    public Tokens login(String username, String rawPassword, String ip, String ua) {
        long t0 = System.currentTimeMillis();
        String name = username == null ? "" : username.trim();
        if (name.isEmpty() || rawPassword == null || rawPassword.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "用户名和密码不能为空");
        }

        SysUser user = userMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, name).last("limit 1"));

        if (user == null) {
            writeLoginLog(name, null, ip, ua, false, "用户不存在", t0);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }
        if (user.getStatus() == null || user.getStatus() != 1) {
            writeLoginLog(name, user.getId(), ip, ua, false, "账号已停用", t0);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "账号已停用，请联系管理员");
        }
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(LocalDateTime.now())) {
            writeLoginLog(name, user.getId(), ip, ua, false, "账号锁定中", t0);
            throw new ResponseStatusException(HttpStatus.LOCKED,
                    "连续登录失败，账号已锁定至 " + user.getLockedUntil().withNano(0));
        }
        if (!encoder.matches(rawPassword, user.getPasswordHash())) {
            onLoginFail(user, ip, ua, t0);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }

        // 成功：清计数、记时间
        userMapper.update(null, new LambdaUpdateWrapper<SysUser>()
                .eq(SysUser::getId, user.getId())
                .set(SysUser::getFailedCount, 0)
                .set(SysUser::getLockedUntil, null)
                .set(SysUser::getLastLoginAt, LocalDateTime.now()));
        writeLoginLog(name, user.getId(), ip, ua, true, null, t0);

        return issueTokens(user, ip);
    }

    private void onLoginFail(SysUser user, String ip, String ua, long t0) {
        int fails = (user.getFailedCount() == null ? 0 : user.getFailedCount()) + 1;
        LambdaUpdateWrapper<SysUser> u = new LambdaUpdateWrapper<SysUser>()
                .eq(SysUser::getId, user.getId())
                .set(SysUser::getFailedCount, fails);
        if (fails >= props.getMaxFailCount()) {
            u.set(SysUser::getLockedUntil, LocalDateTime.now().plusMinutes(props.getLockMinutes()));
            u.set(SysUser::getFailedCount, 0);
        }
        userMapper.update(null, u);
        writeLoginLog(user.getUsername(), user.getId(), ip, ua, false,
                "密码错误（第 " + fails + " 次）", t0);
    }

    /** 签发一对新 token，并把角色权限刷进 Redis（网关读） */
    private Tokens issueTokens(SysUser user, String ip) {
        List<SysRole> roles = relationMapper.rolesOfUser(user.getId());
        List<String> roleCodes = roles.stream().map(SysRole::getCode).toList();
        List<String> perms = roleCodes.isEmpty() ? List.of() : relationMapper.permCodesOfRoles(roleCodes);
        List<String> scopes = roleCodes.isEmpty() ? List.of() : relationMapper.scopesOfRoles(roleCodes);

        JwtService.Actor actor = new JwtService.Actor(user.getId(), user.getUsername(),
                user.getDisplayName(), user.getTokenVersion() == null ? 0 : user.getTokenVersion(),
                roleCodes, scopes);
        String access = jwt.issue(actor, java.time.Instant.now());
        String refresh = newRefreshToken(user.getId(), ip);

        cache.putUserVersion(user.getId(), actor.version());
        for (String code : roleCodes) {
            cache.putRolePerms(code, relationMapper.permCodesOfRoles(List.of(code)));
            cache.putRoleScopes(code, relationMapper.scopesOfRoles(List.of(code)));
        }
        return new Tokens(access, refresh,
                new AuthDtos.LoginResponse(user.getId(), user.getUsername(), user.getDisplayName(),
                        roleCodes, perms, scopes));
    }

    private String newRefreshToken(long userId, String ip) {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        SysRefreshToken row = new SysRefreshToken();
        row.setUserId(userId);
        row.setTokenHash(sha256(token));
        row.setExpiresAt(LocalDateTime.now().plusDays(props.getRefreshTtlDays()));
        row.setRevoked(0);
        row.setClientIp(ip);
        tokenMapper.insert(row);
        return token;
    }

    /**
     * 刷新（轮换式）。拿到一个已经 revoked 的 refresh → 说明这个 cookie 被人复制走了：
     * 正常客户端不会拿着旧 token 再来一次。此时把该用户所有 refresh 全撤、token_version+1，
     * 双方都得重新登录——安全优先于可用性。
     */
    @Transactional
    public Tokens refresh(String rawRefresh, String ip) {
        if (rawRefresh == null || rawRefresh.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "登录已过期，请重新登录");
        }
        String hash = sha256(rawRefresh);
        SysRefreshToken row = tokenMapper.selectOne(new LambdaQueryWrapper<SysRefreshToken>()
                .eq(SysRefreshToken::getTokenHash, hash).last("limit 1"));
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "登录已过期，请重新登录");
        }
        if (row.getRevoked() != null && row.getRevoked() == 1) {
            log.warn("refresh token 重放: userId={} tokenId={}", row.getUserId(), row.getId());
            revokeAll(row.getUserId());
            bumpVersion(row.getUserId());
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "会话已失效，请重新登录");
        }
        if (row.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "登录已过期，请重新登录");
        }
        SysUser user = userMapper.selectById(row.getUserId());
        if (user == null || user.getStatus() == null || user.getStatus() != 1) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "账号不可用");
        }

        Tokens fresh = issueTokens(user, ip);
        // 旧 token 置撤销并指向新 token（轮换链，便于将来排查是谁续的）
        SysRefreshToken next = tokenMapper.selectOne(new LambdaQueryWrapper<SysRefreshToken>()
                .eq(SysRefreshToken::getTokenHash, sha256(fresh.refreshToken())).last("limit 1"));
        tokenMapper.update(null, new LambdaUpdateWrapper<SysRefreshToken>()
                .eq(SysRefreshToken::getId, row.getId())
                .set(SysRefreshToken::getRevoked, 1)
                .set(SysRefreshToken::getReplacedBy, next == null ? null : next.getId()));
        return fresh;
    }

    public void logout(String rawRefresh) {
        if (rawRefresh == null || rawRefresh.isBlank()) return;
        tokenMapper.update(null, new LambdaUpdateWrapper<SysRefreshToken>()
                .eq(SysRefreshToken::getTokenHash, sha256(rawRefresh))
                .set(SysRefreshToken::getRevoked, 1));
    }

    /** 改密：校验旧密码 → 换 hash → 版本号 +1（在途 access 立即作废）→ 撤掉所有 refresh */
    @Transactional
    public void changePassword(long userId, String oldPassword, String newPassword) {
        SysUser user = userMapper.selectById(userId);
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户不存在");
        if (!encoder.matches(oldPassword == null ? "" : oldPassword, user.getPasswordHash())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "原密码不正确");
        }
        validatePassword(newPassword);
        userMapper.update(null, new LambdaUpdateWrapper<SysUser>()
                .eq(SysUser::getId, userId)
                .set(SysUser::getPasswordHash, encoder.encode(newPassword)));
        revokeAll(userId);
        bumpVersion(userId);
    }

    /** 管理员重置他人密码：不校验旧密码，同样强制全端下线 */
    @Transactional
    public void resetPassword(long userId, String newPassword) {
        validatePassword(newPassword);
        SysUser user = userMapper.selectById(userId);
        if (user == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "用户不存在");
        userMapper.update(null, new LambdaUpdateWrapper<SysUser>()
                .eq(SysUser::getId, userId)
                .set(SysUser::getPasswordHash, encoder.encode(newPassword)));
        revokeAll(userId);
        bumpVersion(userId);
    }

    public void validatePassword(String pwd) {
        if (pwd == null || pwd.length() < 8) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "密码至少 8 位");
        }
        boolean hasLetter = pwd.chars().anyMatch(Character::isLetter);
        boolean hasDigit = pwd.chars().anyMatch(Character::isDigit);
        if (!hasLetter || !hasDigit) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "密码需同时包含字母和数字");
        }
    }

    /** token_version + 1：所有已签发 access 在网关上失效（网关比对 Redis 里的版本号） */
    @Transactional
    public void bumpVersion(long userId) {
        SysUser user = userMapper.selectById(userId);
        if (user == null) return;
        int next = (user.getTokenVersion() == null ? 0 : user.getTokenVersion()) + 1;
        userMapper.update(null, new LambdaUpdateWrapper<SysUser>()
                .eq(SysUser::getId, userId).set(SysUser::getTokenVersion, next));
        cache.putUserVersion(userId, next);
    }

    private void revokeAll(long userId) {
        tokenMapper.update(null, new LambdaUpdateWrapper<SysRefreshToken>()
                .eq(SysRefreshToken::getUserId, userId)
                .eq(SysRefreshToken::getRevoked, 0)
                .set(SysRefreshToken::getRevoked, 1));
    }

    public AuthDtos.MeView me(long userId) {
        SysUser user = userMapper.selectById(userId);
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户不存在");
        List<String> roles = relationMapper.rolesOfUser(userId).stream().map(SysRole::getCode).toList();
        List<String> perms = roles.isEmpty() ? List.of() : relationMapper.permCodesOfRoles(roles);
        List<String> scopes = roles.isEmpty() ? List.of() : relationMapper.scopesOfRoles(roles);
        return new AuthDtos.MeView(user.getId(), user.getUsername(), user.getDisplayName(),
                roles, perms, scopes);
    }

    private void writeLoginLog(String username, Long userId, String ip, String ua,
                               boolean success, String reason, long t0) {
        try {
            SysLoginLog l = new SysLoginLog();
            l.setUsername(username);
            l.setUserId(userId);
            l.setIp(ip);
            l.setUserAgent(ua == null ? null : ua.substring(0, Math.min(ua.length(), 300)));
            l.setSuccess(success ? 1 : 0);
            l.setReason(reason);
            l.setCostMs((int) (System.currentTimeMillis() - t0));
            loginLogMapper.insert(l);
        } catch (Exception e) {
            log.warn("写登录日志失败: {}", e.getMessage());
        }
    }

    static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 用户列表要展示角色名，这里统一按 uid 批量取，避免 N+1 */
    public java.util.Map<Long, List<String>> rolesOfUsers(List<Long> userIds) {
        return userIds.stream().collect(Collectors.toMap(id -> id,
                id -> relationMapper.rolesOfUser(id).stream().map(SysRole::getCode).toList()));
    }
}