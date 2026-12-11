package com.example.airag.knowledgeService.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 文档 → 分类归属 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("\"knowledgeService_doc_categories\"")
public class KbDocCategory {

    @TableId("doc_name")
    private String docName;

    @com.baomidou.mybatisplus.annotation.TableField("category_id")
    private String categoryId;
}
