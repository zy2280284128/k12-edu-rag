package com.example.airag.chatService.chat;

import java.util.List;

/**
 * 会话记忆接口：按 conversationId 保存最近若干轮对话。
 * <p>
 * 为什么不用 Spring AI 的 ChatMemory Advisor：它会把手动拼的 system 消息也当历史塞回去，
 * 规则随轮次膨胀；这里历史只做指代消解，窗口策略可控。
 * <p>
 * 实现由 ConversationStoreImpl 提供（MyBatis-Plus 落库，重启不丢）。
 */
public interface ConversationStore {

    /** 保留 6 轮 = 12 条消息 */
    int MAX_TURNS = 6;

    record Msg(String role, String content, long ts) {
    }

    /** 取最近的历史（时间正序），给改写器 / 前端回显用 */
    List<Msg> history(String conversationId);

    /** 成对写入用户问题和助手回答（一轮完成后调用） */
    void appendTurn(String conversationId, String question, String answer);

    void clear(String conversationId);

    int size();
}
