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

/**
 * 点赞/点踩反馈。
 * <p>
 * 早期版本只存 trace_id + helpful，前端还只写 localStorage，等于没有数据。
 * 现在前端点了就落库：带上会话、问题、答案摘要和用户，运营侧才有"哪类问题被踩"的原料。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("\"chatService_feedback\"")
public class ChatFeedback {

    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("trace_id")
    private String traceId;

    @TableField("helpful")
    private Boolean helpful;

    @TableField("created_at")
    private Instant createdAt;

    @TableField("conversation_id")
    private String conversationId;

    @TableField("question")
    private String question;

    @TableField("answer_digest")
    private String answerDigest;

    @TableField("user_id")
    private Long userId;

    /** UP / DOWN */
    @TableField("vote")
    private String vote;

    @TableField("comment")
    private String comment;
}