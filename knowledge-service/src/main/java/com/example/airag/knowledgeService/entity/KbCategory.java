package com.example.airag.knowledgeService.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 知识库分类（标签，不是目录树） */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("\"knowledgeService_categories\"")
public class KbCategory {

    @TableId
    private String id;

    private String name;

    @com.baomidou.mybatisplus.annotation.TableField("created_at")
    private Long createdAt;
}
