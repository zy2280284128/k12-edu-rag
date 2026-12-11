package com.example.airag.chatService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.airag.chatService.entity.ChatTrace;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ChatTraceMapper extends BaseMapper<ChatTrace> {

    @Select("SELECT id, conversation_id, question, steps::text AS steps, total_ms, created_at " +
            "FROM \"chatService_traces\" ORDER BY created_at DESC LIMIT #{limit}")
    List<ChatTrace> selectRecent(int limit);
}
