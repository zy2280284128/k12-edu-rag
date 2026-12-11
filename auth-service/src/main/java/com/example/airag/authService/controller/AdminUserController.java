package com.example.airag.authService.controller;

import com.example.airag.authService.dto.AuthDtos;
import com.example.airag.authService.service.UserAdminService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 用户管理。身份来自网关注入的 X-User-*，本服务不再解 token——
 * 这样"谁在操作"只有一个来源，不会出现网关和业务服务判断不一致。
 */
@RestController
@RequestMapping("/api/auth/admin/users")
public class AdminUserController {

    private final UserAdminService service;

    public AdminUserController(UserAdminService service) {
        this.service = service;
    }

    @GetMapping
    public AuthDtos.PageResult<AuthDtos.UserView> list(@RequestParam(defaultValue = "") String keyword,
                                                       @RequestParam(defaultValue = "1") int page,
                                                       @RequestParam(defaultValue = "20") int size) {
        return service.list(keyword, page, size);
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody AuthDtos.UserSaveRequest req,
                                      @RequestHeader("X-User-Id") long uid,
                                      @RequestHeader(value = "X-User-Name", defaultValue = "system") String uname,
                                      HttpServletRequest request) {
        long id = service.create(req, uid, uname, AuthController.clientIp(request));
        return Map.of("ok", true, "id", id);
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable long id,
                                      @RequestBody AuthDtos.UserSaveRequest req,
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

    @PostMapping("/{id}/reset-password")
    public Map<String, Object> resetPassword(@PathVariable long id,
                                             @RequestBody AuthDtos.ResetPasswordRequest req,
                                             @RequestHeader("X-User-Id") long uid,
                                             @RequestHeader(value = "X-User-Name", defaultValue = "system") String uname,
                                             HttpServletRequest request) {
        service.resetPassword(id, req.newPassword(), uid, uname, AuthController.clientIp(request));
        return Map.of("ok", true, "message", "密码已重置，该用户需重新登录");
    }

    @PostMapping("/{id}/unlock")
    public Map<String, Object> unlock(@PathVariable long id,
                                      @RequestHeader("X-User-Id") long uid,
                                      @RequestHeader(value = "X-User-Name", defaultValue = "system") String uname,
                                      HttpServletRequest request) {
        service.unlock(id, uid, uname, AuthController.clientIp(request));
        return Map.of("ok", true);
    }
}