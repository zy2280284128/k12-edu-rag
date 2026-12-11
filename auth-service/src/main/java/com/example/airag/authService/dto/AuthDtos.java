package com.example.airag.authService.dto;

import java.time.LocalDateTime;
import java.util.List;

/** 账号域出入参。集中放一处，避免十几个 3 行 record 各占一个文件。 */
public final class AuthDtos {

    private AuthDtos() {
    }

    public record LoginRequest(String username, String password) {
    }

    public record LoginResponse(long userId, String username, String displayName,
                                List<String> roles, List<String> perms, List<String> scopes) {
    }

    /** 前端"我是谁"：菜单渲染和按钮显隐都靠它 */
    public record MeView(long userId, String username, String displayName,
                         List<String> roles, List<String> perms, List<String> scopes) {
    }

    public record UserView(long id, String username, String displayName, String email, String phone,
                           int status, List<String> roles, LocalDateTime lastLoginAt,
                           LocalDateTime lockedUntil, String remark, LocalDateTime createdAt) {
    }

    public record UserSaveRequest(String username, String password, String displayName,
                                  String email, String phone, Integer status,
                                  List<Long> roleIds, String remark) {
    }

    public record RoleView(long id, String code, String name, String description, boolean builtin,
                           List<Long> permIds, List<String> scopes, int userCount) {
    }

    public record RoleSaveRequest(String code, String name, String description,
                                  List<Long> permIds, List<String> scopes) {
    }

    public record PermView(long id, String code, String name, String type, long parentId, int sort) {
    }

    public record PasswordRequest(String oldPassword, String newPassword) {
    }

    public record ResetPasswordRequest(String newPassword) {
    }

    public record PageResult<T>(List<T> items, long total) {
    }
}