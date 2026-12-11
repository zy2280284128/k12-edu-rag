package com.example.airag.authService.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("sys_login_log")
public class SysLoginLog {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String username;
    private Long userId;
    private String ip;
    private String userAgent;
    private Integer success;
    private String reason;
    private Integer costMs;
    private LocalDateTime createdAt;
}