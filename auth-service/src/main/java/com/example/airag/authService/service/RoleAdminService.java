package com.example.airag.authService.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.airag.authService.dto.AuthDtos;
import com.example.airag.authService.entity.SysPermission;
import com.example.airag.authService.entity.SysRole;
import com.example.airag.authService.mapper.AuthRelationMapper;
import com.example.airag.authService.mapper.SysPermissionMapper;
import com.example.airag.authService.mapper.SysRoleMapper;
import com.example.airag.authService.security.AuthCacheService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/** 角色与权限点：角色 CRUD、勾选权限、设置数据范围。内置角色不许删、code 不许改。 */
@Service
public class RoleAdminService {

    private final SysRoleMapper roleMapper;
    private final SysPermissionMapper permMapper;
    private final AuthRelationMapper relationMapper;
    private final AuthCacheService cache;
    private final AuditService audit;

    public RoleAdminService(SysRoleMapper roleMapper, SysPermissionMapper permMapper,
                            AuthRelationMapper relationMapper, AuthCacheService cache,
                            AuditService audit) {
        this.roleMapper = roleMapper;
        this.permMapper = permMapper;
        this.relationMapper = relationMapper;
        this.cache = cache;
        this.audit = audit;
    }

    public List<AuthDtos.RoleView> list() {
        return roleMapper.selectList(new LambdaQueryWrapper<SysRole>().orderByAsc(SysRole::getId))
                .stream().map(r -> new AuthDtos.RoleView(r.getId(), r.getCode(), r.getName(),
                        r.getDescription(), r.getIsBuiltin() != null && r.getIsBuiltin() == 1,
                        relationMapper.permIdsOfRole(r.getId()),
                        relationMapper.scopesOfRole(r.getId()),
                        relationMapper.countUsersOfRole(r.getId())))
                .toList();
    }

    public List<AuthDtos.PermView> permissions() {
        return permMapper.selectList(new LambdaQueryWrapper<SysPermission>()
                        .orderByAsc(SysPermission::getSort).orderByAsc(SysPermission::getId))
                .stream().map(p -> new AuthDtos.PermView(p.getId(), p.getCode(), p.getName(),
                        p.getType(), p.getParentId() == null ? 0 : p.getParentId(),
                        p.getSort() == null ? 0 : p.getSort()))
                .toList();
    }

    @Transactional
    public long create(AuthDtos.RoleSaveRequest req) {
        if (req.code() == null || req.code().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "角色编码不能为空");
        }
        String code = req.code().trim();
        if (roleMapper.selectCount(new LambdaQueryWrapper<SysRole>().eq(SysRole::getCode, code)) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "角色编码已存在");
        }
        SysRole r = new SysRole();
        r.setCode(code);
        r.setName(req.name() == null || req.name().isBlank() ? code : req.name().trim());
        r.setDescription(req.description());
        r.setIsBuiltin(0);
        roleMapper.insert(r);
        writePerms(r.getId(), req.permIds());
        writeScopes(r.getId(), req.scopes());
        cache.evictRole(code);
        return r.getId();
    }

    @Transactional
    public void update(long id, AuthDtos.RoleSaveRequest req, long operatorId, String operatorName, String ip) {
        SysRole r = roleMapper.selectById(id);
        if (r == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "角色不存在");
        boolean builtin = r.getIsBuiltin() != null && r.getIsBuiltin() == 1;

        if (req.name() != null && !req.name().isBlank()) {
            SysRole patch = new SysRole();
            patch.setId(id);
            patch.setName(req.name().trim());
            patch.setDescription(req.description());
            roleMapper.updateById(patch);
        }
        if (req.permIds() != null) {
            if (builtin && "admin".equals(r.getCode())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "管理员角色权限不允许裁剪");
            }
            writePerms(id, req.permIds());
        }
        if (req.scopes() != null) {
            writeScopes(id, req.scopes());
        }
        cache.evictRole(r.getCode());
        audit.record(operatorId, operatorName, "auth.role.update", "ROLE", String.valueOf(id),
                Map.of("code", r.getCode()), ip);
    }

    @Transactional
    public void delete(long id, long operatorId, String operatorName, String ip) {
        SysRole r = roleMapper.selectById(id);
        if (r == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "角色不存在");
        if (r.getIsBuiltin() != null && r.getIsBuiltin() == 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "内置角色不允许删除");
        }
        if (relationMapper.countUsersOfRole(id) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "还有用户属于该角色，请先解绑");
        }
        roleMapper.deleteById(id);
        cache.evictRole(r.getCode());
        audit.record(operatorId, operatorName, "auth.role.delete", "ROLE", String.valueOf(id),
                Map.of("code", r.getCode()), ip);
    }

    private void writePerms(long roleId, List<Long> permIds) {
        relationMapper.clearRolePerms(roleId);
        if (permIds == null) return;
        for (Long pid : permIds) {
            if (pid == null) continue;
            if (permMapper.selectById(pid) == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "权限点不存在: " + pid);
            }
            relationMapper.addRolePerm(roleId, pid);
        }
    }

    private void writeScopes(long roleId, List<String> scopes) {
        relationMapper.clearRoleScopes(roleId);
        if (scopes == null || scopes.isEmpty()) {
            relationMapper.addRoleScope(roleId, "ALL");
            return;
        }
        for (String s : scopes) {
            if (s == null || s.isBlank()) continue;
            relationMapper.addRoleScope(roleId, s.trim());
        }
    }
}