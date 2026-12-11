package com.example.airag.knowledgeService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.airag.knowledgeService.entity.KbChunk;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

@Mapper
public interface KbChunkMapper extends BaseMapper<KbChunk> {

    @Delete("DELETE FROM \"knowledgeService_chunks\" WHERE source = #{source}")
    int deleteBySource(String source);

    @Select("SELECT id FROM \"knowledgeService_chunks\"")
    List<String> selectAllIds();

    @Select("SELECT source, COUNT(*) AS chunks FROM \"knowledgeService_chunks\" GROUP BY source ORDER BY source")
    List<Map<String, Object>> selectSourceCounts();

    @Select("SELECT COUNT(*) FROM \"knowledgeService_chunks\"")
    int countChunks();
}
