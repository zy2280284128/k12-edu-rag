-- 客服服务的库表（database: customerService）
-- 独立于 chatService：工单与满意度是"服务数据"，会话与 trace 是"问答数据"，
-- 两者生命周期不同（会话可清、工单要留档），混在一个库里迟早要拆。

-- 转人工工单
CREATE TABLE IF NOT EXISTS "customerService_tickets" (
    id              BIGSERIAL PRIMARY KEY,
    ticket_no       TEXT NOT NULL UNIQUE,
    conversation_id TEXT,
    topic           TEXT,
    phone           TEXT,
    detail          TEXT,
    queue_no        INTEGER NOT NULL DEFAULT 0,
    status          TEXT NOT NULL DEFAULT 'WAITING',   -- WAITING / OFFLINE
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_cs_tickets_cid ON "customerService_tickets"(conversation_id);
CREATE INDEX IF NOT EXISTS idx_cs_tickets_created ON "customerService_tickets"(created_at DESC);

-- 会话满意度（1—5 星）
CREATE TABLE IF NOT EXISTS "customerService_feedback" (
    id              BIGSERIAL PRIMARY KEY,
    conversation_id TEXT,
    score           INTEGER NOT NULL CHECK (score BETWEEN 1 AND 5),
    tags            TEXT,
    comment         TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_cs_feedback_created ON "customerService_feedback"(created_at DESC);