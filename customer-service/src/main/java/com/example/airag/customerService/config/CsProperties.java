package com.example.airag.customerService.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 客服服务的可配置项：品牌话术、语料分类、人工服务时段、工单号规则。品牌换成学务场景后这里只改默认值，yml 可覆盖。 */
@Data
@ConfigurationProperties(prefix = "app.cs")
public class CsProperties {

    /** 客服只在知识库的哪一类里回答；按名字解析分类 id，避免写死 id */
    private String categoryName = "客服语料";

    private String brand = "青禾教育";

    private String agentName = "学务顾问 小禾";

    /** 人工服务时段（含起止，格式 HH:mm） */
    private String serviceStart = "09:00";
    private String serviceEnd = "21:00";

    private String ticketPrefix = "QH";
}