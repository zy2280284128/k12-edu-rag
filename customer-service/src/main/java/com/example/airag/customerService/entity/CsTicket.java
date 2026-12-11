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
 * 转人工工单。
 * <p>
 * 这一版没有坐席工作台，所以只存"用户侧看得见"的字段：工单号、排队号、主题、
 * 联系方式、原始描述、状态。坐席接起后才需要的字段（坐席 id、首响时间、解决时间）
 * 现在加上去只会是永远为空的列，等真做工作台时再随迁移一起补。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("\"customerService_tickets\"")
public class CsTicket {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** GD + yyyyMMdd + 6 位流水 */
    @TableField("ticket_no")
    private String ticketNo;

    @TableField("conversation_id")
    private String conversationId;

    /** 套餐资费 / 流量上网 / 宽带报障 / 账单缴费 / 销户投诉 / 其他 */
    private String topic;

    private String phone;

    private String detail;

    @TableField("queue_no")
    private Integer queueNo;

    /** WAITING 排队中；OFFLINE 非服务时间已登记 */
    private String status;

    @TableField("created_at")
    private Instant createdAt;
}