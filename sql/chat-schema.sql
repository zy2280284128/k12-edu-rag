-- ============================================================
-- chatService 库建表脚本（归属：chat-service）
-- 执行：psql -U postgres -d chatService -f sql/chat-schema.sql
--
-- 本库不需要 pgvector。
-- 全部语句幂等，可重复执行（升级时直接再跑一遍）。
-- ============================================================

-- 会话记忆：替代原内存 ConversationStore，重启不丢
CREATE TABLE IF NOT EXISTS "chatService_messages" (
    id              BIGSERIAL PRIMARY KEY,
    conversation_id TEXT NOT NULL,
    role            TEXT NOT NULL,
    content         TEXT NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_chatService_messages_cid ON "chatService_messages"(conversation_id, id);

-- 问答 trace：逐步耗时
CREATE TABLE IF NOT EXISTS "chatService_traces" (
    id              TEXT PRIMARY KEY,
    conversation_id TEXT,
    question        TEXT NOT NULL,
    steps           JSONB NOT NULL,
    total_ms        BIGINT NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- 兼容早期已建库：幂等补列
ALTER TABLE "chatService_traces" ADD COLUMN IF NOT EXISTS total_ms BIGINT NOT NULL DEFAULT 0;
CREATE INDEX IF NOT EXISTS idx_chatService_traces_created ON "chatService_traces"(created_at DESC);

-- 点赞/点踩反馈（当前前端仍用 localStorage，接口预留）
CREATE TABLE IF NOT EXISTS "chatService_feedback" (
    id         BIGSERIAL PRIMARY KEY,
    trace_id   TEXT,
    helpful    BOOLEAN NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- ============================================================
-- 答案缓存（客服固定问题）。key = sha256(范围 + 归一化问题)；
-- kb_version 与当前索引版本不一致即视为失效，避免"文档改了答案还是旧的"。
-- ============================================================
CREATE TABLE IF NOT EXISTS "chatService_answer_cache" (
    id          BIGSERIAL PRIMARY KEY,
    cache_key   VARCHAR(64)  NOT NULL,
    scope_key   TEXT         NOT NULL,
    question    TEXT         NOT NULL,
    answer      TEXT         NOT NULL,
    citations   TEXT,
    kb_version  VARCHAR(64)  NOT NULL,
    hit_count   INT          NOT NULL DEFAULT 0,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_chatService_answer_cache_key ON "chatService_answer_cache"(cache_key, kb_version);
