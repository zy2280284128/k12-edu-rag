package com.example.airag.knowledgeService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.airag.knowledgeService.entity.KbSource;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface KbSourceMapper extends BaseMapper<KbSource> {

    @Select("SELECT source, hash, chunks, ids, updated_at FROM \"knowledgeService_sources\" WHERE source = #{source}")
    KbSource selectBySource(String source);

    @Delete("DELETE FROM \"knowledgeService_sources\" WHERE source = #{source}")
    int deleteBySource(String source);
}
