package com.example.airag.chatService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.airag.chatService.entity.AnswerCache;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AnswerCacheMapper extends BaseMapper<AnswerCache> {

    @Select("SELECT * FROM \"chatService_answer_cache\" WHERE cache_key = #{key} AND kb_version = #{version} LIMIT 1")
    AnswerCache findFresh(@Param("key") String key, @Param("version") String version);

    @Update("UPDATE \"chatService_answer_cache\" SET hit_count = hit_count + 1 WHERE id = #{id}")
    int touch(@Param("id") Long id);
}