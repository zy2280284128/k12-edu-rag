package com.example.airag.chatService.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/** 会话消息（落库版，替代内存 ConversationStore） */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("\"chatService_messages\"")
public class ChatMessage {

    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("conversation_id")
    private String conversationId;

    private String role;

    private String content;

    @TableField("created_at")
    private Instant createdAt;
}
