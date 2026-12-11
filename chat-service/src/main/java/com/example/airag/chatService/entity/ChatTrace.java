package com.example.airag.chatService.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.example.airag.chatService.trace.JsonbStringTypeHandler;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/** 问答流水线 trace（落库版，替代 JSONL 文件） */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName(value = "\"chatService_traces\"", autoResultMap = true)
public class ChatTrace {

    @TableId
    private String id;

    @TableField("conversation_id")
    private String conversationId;

    private String question;

    /** JSONB：步骤数组 */
    @TableField(value = "steps", typeHandler = JsonbStringTypeHandler.class)
    private String steps;

    @TableField("total_ms")
    private Long totalMs;

    @TableField("created_at")
    private Instant createdAt;
}
