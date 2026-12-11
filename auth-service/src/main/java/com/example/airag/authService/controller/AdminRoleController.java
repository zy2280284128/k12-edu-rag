package com.example.airag.authService.controller;

import com.example.airag.authService.dto.AuthDtos;
import com.example.airag.authService.service.RoleAdminService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 角色与权限点管理。 */
@RestController
@RequestMapping("/api/auth/admin/roles")
public class AdminRoleController {

    private final RoleAdminService service;

    public AdminRoleController(RoleAdminService service) {
        this.service = service;
    }

    @GetMapping
    public List<AuthDtos.RoleView> list() {
        return service.list();
    }

    /** 权限点全量（给权限勾选框用）。权限点是代码里定义的，不提供增删接口。 */
    @GetMapping("/permissions")
    public List<AuthDtos.PermView> permissions() {
        return service.permissions();
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody AuthDtos.RoleSaveRequest req) {
        return Map.of("ok", true, "id", service.create(req));
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable long id,
                                      @RequestBody AuthDtos.RoleSaveRequest req,
                                      @RequestHeader("X-User-Id") long uid,
                                      @RequestHeader(value = "X-User-Name", defaultValue = "system") String uname,
                                      HttpServletRequest request) {
        service.update(id, req, uid, uname, AuthController.clientIp(request));
        return Map.of("ok", true);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable long id,
                                      @RequestHeader("X-User-Id") long uid,
                                      @RequestHeader(value = "X-User-Name", defaultValue = "system") String uname,
                                      HttpServletRequest request) {
        service.delete(id, uid, uname, AuthController.clientIp(request));
        return Map.of("ok", true);
    }
}