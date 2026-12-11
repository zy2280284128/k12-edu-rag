package com.example.airag.chatService.chat;

import com.example.airag.chatService.entity.ChatMessage;
import com.example.airag.chatService.mapper.ChatMessageMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * 会话记忆实现：MyBatis-Plus 落库版，替代原内存 ConcurrentHashMap。
 * 行为与内存版一致——只在完整一轮后写入，按"轮"淘汰旧消息。
 */
@Repository
public class ConversationStoreImpl implements ConversationStore {

    private static final Logger log = LoggerFactory.getLogger(ConversationStoreImpl.class);

    private final ChatMessageMapper mapper;

    public ConversationStoreImpl(ChatMessageMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public List<Msg> history(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) return List.of();
        return mapper.selectRecent(conversationId, MAX_TURNS * 2).stream()
                .map(e -> new Msg(e.getRole(), e.getContent(),
                        e.getCreatedAt() == null ? 0L : e.getCreatedAt().toEpochMilli()))
                .toList();
    }

    @Override
    @Transactional
    public void appendTurn(String conversationId, String question, String answer) {
        if (conversationId == null || conversationId.isBlank()) return;
        if (question == null || answer == null || answer.isBlank()) return;
        Instant now = Instant.now();
        mapper.insert(ChatMessage.builder()
                .conversationId(conversationId).role("user").content(question).createdAt(now).build());
        mapper.insert(ChatMessage.builder()
                .conversationId(conversationId).role("assistant").content(answer).createdAt(now).build());
        // 按"轮"淘汰：保留最近 12 条，避免留下孤立 assistant 误导模型
        mapper.trimToKeep(conversationId, MAX_TURNS * 2);
        log.debug("conversation {} turn appended", conversationId);
    }

    @Override
    public void clear(String conversationId) {
        if (conversationId != null) mapper.deleteByConversation(conversationId);
    }

    @Override
    public int size() {
        return mapper.countConversations();
    }
}
