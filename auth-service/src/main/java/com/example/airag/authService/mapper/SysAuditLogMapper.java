package com.example.airag.authService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.airag.authService.entity.SysAuditLog;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface SysAuditLogMapper extends BaseMapper<SysAuditLog> {
}