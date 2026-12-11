package com.example.airag.chatService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.airag.chatService.entity.ChatFeedback;
import org.apache.ibatis.annotations.Mapper;

/** 反馈 Mapper（备用） */
@Mapper
public interface ChatFeedbackMapper extends BaseMapper<ChatFeedback> {
}
