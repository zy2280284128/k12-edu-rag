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
 * 答案缓存（客服固定问题用）。
 * <p>
 * 为什么缓存答案是值得的：这台推理机一题要 20~80s，而客服首屏那 8 条快捷问题的答案
 * 在语料不变的前提下完全稳定。缓存命中后是毫秒级，用户不再感知模型速度。
 * <p>
 * 为什么不放 Redis：只有一个 chat 实例、一张表几百行，引一个中间件的运维成本
 * 远大于它带来的收益；而且放 PG 里重启不丢，第一问也能秒回。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("\"chatService_answer_cache\"")
public class AnswerCache {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 问题指纹：sha256(scope + 归一化问题)，定长 32 位十六进制 */
    @TableField("cache_key")
    private String cacheKey;

    /** 范围指纹：命中的文档集合（分类解析后的结果），同一问题换范围不能复用 */
    @TableField("scope_key")
    private String scopeKey;

    private String question;

    private String answer;

    /** 引用片段，JSON 数组：[{source,chunkId,text,similarity}] */
    private String citations;

    /** 生成时的索引版本；与当前版本不一致即失效，避免"文档更新了答案还是旧" */
    @TableField("kb_version")
    private String kbVersion;

    @TableField("hit_count")
    private Integer hitCount;

    @TableField("created_at")
    private Instant createdAt;
}