package com.example.airag.chatService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.airag.chatService.entity.ChatMessage;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ChatMessageMapper extends BaseMapper<ChatMessage> {

    /**
     * 取某会话最近 limit 条，按 id 正序（时间正序）。
     * 内层倒序取 N 条，外层再正序，保证给改写器的历史是时间顺序。
     */
    @Select("SELECT * FROM (" +
            "  SELECT id, conversation_id, role, content, created_at FROM \"chatService_messages\" " +
            "  WHERE conversation_id = #{cid} ORDER BY id DESC LIMIT #{limit}" +
            ") t ORDER BY id ASC")
    List<ChatMessage> selectRecent(String cid, int limit);

    @Delete("DELETE FROM \"chatService_messages\" WHERE conversation_id = #{cid}")
    int deleteByConversation(String cid);

    @Select("SELECT COUNT(DISTINCT conversation_id) FROM \"chatService_messages\"")
    int countConversations();

    /** 淘汰超出窗口的旧消息：保留每个会话最近 keep 条 */
    @Delete("DELETE FROM \"chatService_messages\" WHERE conversation_id = #{cid} AND id NOT IN (" +
            "  SELECT id FROM \"chatService_messages\" WHERE conversation_id = #{cid} ORDER BY id DESC LIMIT #{keep}" +
            ")")
    int trimToKeep(String cid, int keep);
}
