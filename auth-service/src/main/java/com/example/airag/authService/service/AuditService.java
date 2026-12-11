package com.example.airag.authService.service;

import com.example.airag.authService.entity.SysAuditLog;
import com.example.airag.authService.mapper.SysAuditLogMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;

/** 操作审计。写失败不能影响主流程，所以全部 try-catch 吞掉并打日志。 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    private final SysAuditLogMapper mapper;
    private final ObjectMapper om;

    public AuditService(SysAuditLogMapper mapper, ObjectMapper om) {
        this.mapper = mapper;
        this.om = om;
    }

    public void record(Long userId, String username, String action,
                       String targetType, String targetId, Map<String, Object> detail, String ip) {
        try {
            SysAuditLog row = new SysAuditLog();
            row.setUserId(userId);
            row.setUsername(username);
            row.setAction(action);
            row.setTargetType(targetType);
            row.setTargetId(targetId);
            row.setDetail(detail == null ? null : om.writeValueAsString(detail));
            row.setIp(ip);
            row.setResult("OK");
            mapper.insert(row);
        } catch (Exception e) {
            log.warn("写审计日志失败 action={} err={}", action, e.getMessage());
        }
    }
}