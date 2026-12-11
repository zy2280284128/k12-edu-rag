package com.example.airag.customerService.entity;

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
 * 会话级满意度评价（1—5 星）。
 * <p>
 * 与 chat-service 的回答级赞踩不是一回事：那个评"这条回答准不准"，
 * 这个评"这通服务有没有解决问题"。混表会让"五星但仍转人工"这类真实情况算不清，
 * 而转人工率恰好是客服最该看的指标。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("\"customerService_feedback\"")
public class CsFeedback {

    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("conversation_id")
    private String conversationId;

    /** 1—5，5 最好 */
    private Integer score;

    /** 逗号分隔，如"解决快,态度好" */
    private String tags;

    private String comment;

    @TableField("created_at")
    private Instant createdAt;
}