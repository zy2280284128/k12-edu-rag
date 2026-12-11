package com.example.airag.chatService.agent;

import java.util.Map;

/**
 * Agent 可调用的工具。
 * <p>
 * 设计取舍：入参用 Map 而不是强类型 DTO。
 * 因为入参是模型生成的 JSON，字段可能缺、可能多、可能是数字也可能是字符串；
 * 用 Map + 手动校验，比让反序列化抛异常更好控制——模型给错参数是常态，不是异常事件。
 * <p>
 * 返回值就是"给模型看的观察文本"，工具不抛业务异常：查不到就返回一句话说明，
 * 由模型自己决定换关键词还是收口。异常只留给真正的程序错误。
 */
public interface AgentTool {

    /** 工具名，必须和 prompt 里列的一致，且只能由代码注册（防止模型编造工具名） */
    String name();

    /** 给模型看的一句话说明。这条 description 本身就是 prompt，写得好不好直接决定调用准不准 */
    String description();

    /** 入参示例，拼进 prompt 帮模型记住字段名 */
    String inputExample();

    /** 执行并返回观察文本。ctx 用来拿全局引用编号，不关心引用就直接忽略 */
    String execute(Map<String, Object> input, ToolContext ctx) throws Exception;
}