package com.example.airag.authService.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.example.airag.authService.dto.AuthDtos;
import com.example.airag.authService.entity.SysRole;
import com.example.airag.authService.entity.SysUser;
import com.example.airag.authService.mapper.AuthRelationMapper;
import com.example.airag.authService.mapper.SysRoleMapper;
import com.example.airag.authService.mapper.SysUserMapper;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 用户管理：增删改查、分配角色、启停、重置密码。 */
@Service
public class UserAdminService {

    private final SysUserMapper userMapper;
    private final SysRoleMapper roleMapper;
    private final AuthRelationMapper relationMapper;
    private final AuthService authService;
    private final AuditService audit;
    private final PasswordEncoder encoder;

    public UserAdminService(SysUserMapper userMapper, SysRoleMapper roleMapper,
                            AuthRelationMapper relationMapper, AuthService authService,
                            AuditService audit, PasswordEncoder encoder) {
        this.userMapper = userMapper;
        this.roleMapper = roleMapper;
        this.relationMapper = relationMapper;
        this.authService = authService;
        this.audit = audit;
        this.encoder = encoder;
    }

    public AuthDtos.PageResult<AuthDtos.UserView> list(String keyword, int page, int size) {
        int p = Math.max(1, page);
        int s = Math.min(100, Math.max(1, size));
        LambdaQueryWrapper<SysUser> base = new LambdaQueryWrapper<>();
        if (keyword != null && !keyword.isBlank()) {
            String k = keyword.trim();
            base.and(w -> w.like(SysUser::getUsername, k).or().like(SysUser::getDisplayName, k));
        }
        // 手写分页：MyBatis-Plus 3.5.9 之后分页插件拆到了 mybatis-plus-jsqlparser，
        // 为了一个列表页多引一个依赖不值得，这里 count + limit 两句话就够了
        long total = userMapper.selectCount(base);
        List<SysUser> records = userMapper.selectList(base.clone()
                .orderByDesc(SysUser::getId)
                .last("limit " + ((p - 1) * s) + "," + s));
        List<AuthDtos.UserView> items = new ArrayList<>();
        for (SysUser u : records) {
            List<String> roles = relationMapper.rolesOfUser(u.getId()).stream().map(SysRole::getCode).toList();
            items.add(new AuthDtos.UserView(u.getId(), u.getUsername(), u.getDisplayName(),
                    u.getEmail(), u.getPhone(), u.getStatus() == null ? 0 : u.getStatus(),
                    roles, u.getLastLoginAt(), u.getLockedUntil(), u.getRemark(), u.getCreatedAt()));
        }
        return new AuthDtos.PageResult<>(items, total);
    }

    @Transactional
    public long create(AuthDtos.UserSaveRequest req, long operatorId, String operatorName, String ip) {
        if (req.username() == null || req.username().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "用户名不能为空");
        }
        authService.validatePassword(req.password());
        String name = req.username().trim();
        if (userMapper.selectCount(new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, name)) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "用户名已存在");
        }
        SysUser u = new SysUser();
        u.setUsername(name);
        u.setPasswordHash(encoder.encode(req.password()));
        u.setDisplayName(req.displayName() == null || req.displayName().isBlank() ? name : req.displayName().trim());
        u.setEmail(req.email());
        u.setPhone(req.phone());
        u.setStatus(req.status() == null ? 1 : req.status());
        u.setTokenVersion(0);
        u.setFailedCount(0);
        u.setTenantId(1L);
        u.setRemark(req.remark());
        userMapper.insert(u);
        bindRoles(u.getId(), req.roleIds(), operatorId, operatorName, ip, "auth.user.roles");
        audit.record(operatorId, operatorName, "auth.user.create", "USER", String.valueOf(u.getId()),
                Map.of("username", name, "roles", String.valueOf(req.roleIds())), ip);
        return u.getId();
    }

    @Transactional
    public void update(long id, AuthDtos.UserSaveRequest req, long operatorId, String operatorName, String ip) {
        SysUser u = userMapper.selectById(id);
        if (u == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "用户不存在");

        LambdaUpdateWrapper<SysUser> up = new LambdaUpdateWrapper<SysUser>().eq(SysUser::getId, id);
        boolean anyField = false;
        if (req.displayName() != null) { up.set(SysUser::getDisplayName, req.displayName().trim()); anyField = true; }
        if (req.email() != null) { up.set(SysUser::getEmail, req.email()); anyField = true; }
        if (req.phone() != null) { up.set(SysUser::getPhone, req.phone()); anyField = true; }
        if (req.remark() != null) { up.set(SysUser::getRemark, req.remark()); anyField = true; }
        if (req.status() != null) { up.set(SysUser::getStatus, req.status()); anyField = true; }
        // 只改角色时不带任何用户字段，MyBatis-Plus 会拼出 "UPDATE sys_user SET WHERE id=?" 直接语法错
        if (anyField) userMapper.update(null, up);

        if (req.status() != null && req.status() != 1) {
            // 停用立即生效：版本号 +1，在线会话下一秒就掉
            authService.bumpVersion(id);
        }
        if (req.roleIds() != null) {
            bindRoles(id, req.roleIds(), operatorId, operatorName, ip, "auth.user.roles");
            authService.bumpVersion(id);
        }
        audit.record(operatorId, operatorName, "auth.user.update", "USER", String.valueOf(id),
                Map.of("username", u.getUsername()), ip);
    }

    private void bindRoles(long userId, List<Long> roleIds, long operatorId, String operatorName,
                           String ip, String action) {
        relationMapper.clearUserRoles(userId);
        if (roleIds == null) return;
        for (Long rid : roleIds) {
            if (rid == null) continue;
            if (roleMapper.selectById(rid) == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "角色不存在: " + rid);
            }
            relationMapper.addUserRole(userId, rid);
        }
        audit.record(operatorId, operatorName, action, "USER", String.valueOf(userId),
                Map.of("roleIds", String.valueOf(roleIds)), ip);
    }

    @Transactional
    public void delete(long id, long operatorId, String operatorName, String ip) {
        if (id == operatorId) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不能删除自己");
        }
        SysUser u = userMapper.selectById(id);
        if (u == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "用户不存在");
        if ("admin".equals(u.getUsername()) && userMapper.selectCount(null) <= 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "至少保留一个管理员");
        }
        userMapper.deleteById(id);
        audit.record(operatorId, operatorName, "auth.user.delete", "USER", String.valueOf(id),
                Map.of("username", u.getUsername()), ip);
    }

    @Transactional
    public void resetPassword(long id, String newPassword, long operatorId, String operatorName, String ip) {
        authService.resetPassword(id, newPassword);
        audit.record(operatorId, operatorName, "auth.user.resetpwd", "USER", String.valueOf(id),
                Map.of(), ip);
    }

    public void unlock(long id, long operatorId, String operatorName, String ip) {
        userMapper.update(null, new LambdaUpdateWrapper<SysUser>()
                .eq(SysUser::getId, id)
                .set(SysUser::getFailedCount, 0)
                .set(SysUser::getLockedUntil, null));
        audit.record(operatorId, operatorName, "auth.user.unlock", "USER", String.valueOf(id),
                Map.of(), ip);
    }
}