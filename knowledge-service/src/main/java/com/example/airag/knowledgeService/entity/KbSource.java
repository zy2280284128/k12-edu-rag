package com.example.airag.knowledgeService.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 每个源文件的增量依据：hash / 片数 / chunk id 列表（JSON） */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("\"knowledgeService_sources\"")
public class KbSource {

    @TableId
    private String source;

    private String hash;

    private Integer chunks;

    /** JSON 数组字符串 */
    private String ids;

    @com.baomidou.mybatisplus.annotation.TableField("updated_at")
    private String updatedAt;
}
