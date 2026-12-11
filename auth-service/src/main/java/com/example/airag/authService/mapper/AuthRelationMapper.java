package com.example.airag.authService.mapper;

import com.example.airag.authService.entity.SysRole;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 关联表读写。这几张表没有独立业务字段，用语句直写比建实体更省事，
 * 也避免"实体有了但没人用"的假抽象。
 */
@Mapper
public interface AuthRelationMapper {

    @Select("SELECT r.id, r.code, r.name, r.description, r.is_builtin, r.created_at "
            + "FROM sys_user_role ur JOIN sys_role r ON r.id = ur.role_id "
            + "WHERE ur.user_id = #{userId} ORDER BY r.id")
    List<SysRole> rolesOfUser(@Param("userId") Long userId);

    @Select("<script>SELECT DISTINCT p.code FROM sys_role_permission rp "
            + "JOIN sys_permission p ON p.id = rp.permission_id "
            + "JOIN sys_role r ON r.id = rp.role_id WHERE r.code IN "
            + "<foreach collection='codes' item='c' open='(' separator=',' close=')'>#{c}</foreach> "
            + "ORDER BY p.code</script>")
    List<String> permCodesOfRoles(@Param("codes") List<String> codes);

    @Select("<script>SELECT DISTINCT s.scope_id FROM sys_role_scope s "
            + "JOIN sys_role r ON r.id = s.role_id "
            + "WHERE s.scope_type = 'CATEGORY' AND r.code IN "
            + "<foreach collection='codes' item='c' open='(' separator=',' close=')'>#{c}</foreach></script>")
    List<String> scopesOfRoles(@Param("codes") List<String> codes);

    @Delete("DELETE FROM sys_user_role WHERE user_id = #{userId}")
    int clearUserRoles(@Param("userId") Long userId);

    @Insert("INSERT IGNORE INTO sys_user_role(user_id, role_id) VALUES(#{userId}, #{roleId})")
    int addUserRole(@Param("userId") Long userId, @Param("roleId") Long roleId);

    @Select("SELECT permission_id FROM sys_role_permission WHERE role_id = #{roleId}")
    List<Long> permIdsOfRole(@Param("roleId") Long roleId);

    @Delete("DELETE FROM sys_role_permission WHERE role_id = #{roleId}")
    int clearRolePerms(@Param("roleId") Long roleId);

    @Insert("INSERT IGNORE INTO sys_role_permission(role_id, permission_id) VALUES(#{roleId}, #{permId})")
    int addRolePerm(@Param("roleId") Long roleId, @Param("permId") Long permId);

    @Select("SELECT scope_id FROM sys_role_scope WHERE role_id = #{roleId} AND scope_type = 'CATEGORY'")
    List<String> scopesOfRole(@Param("roleId") Long roleId);

    @Delete("DELETE FROM sys_role_scope WHERE role_id = #{roleId}")
    int clearRoleScopes(@Param("roleId") Long roleId);

    @Insert("INSERT IGNORE INTO sys_role_scope(role_id, scope_type, scope_id) "
            + "VALUES(#{roleId}, 'CATEGORY', #{scopeId})")
    int addRoleScope(@Param("roleId") Long roleId, @Param("scopeId") String scopeId);

    @Select("SELECT COUNT(*) FROM sys_user_role WHERE role_id = #{roleId}")
    int countUsersOfRole(@Param("roleId") Long roleId);
}