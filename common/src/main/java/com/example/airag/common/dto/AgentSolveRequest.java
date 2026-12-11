package com.example.airag.common.dto;

/** Agent 求解请求：eval 服务批量对照实验用。 */
public record AgentSolveRequest(String question, String mode) {
    // mode: "react" | "fc"
}
