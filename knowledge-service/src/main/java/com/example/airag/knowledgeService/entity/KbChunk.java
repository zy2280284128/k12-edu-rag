package com.example.airag.knowledgeService.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 切片正文：事实来源，向量库只是索引 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("\"knowledgeService_chunks\"")
public class KbChunk {

    @TableId
    private String id;

    private String source;

    private Integer seq;

    @TableField("text")
    private String text;
}
