-- =============================================================================
-- 客服服务 · PostgreSQL 部分（库：customerService @ 127.0.0.1:5432）
--
-- 为什么客服的"流程数据"放在 PostgreSQL：
--   工单和满意度是强一致的小事务，还要按时间做统计（今天多少单、平均几分）。
--   PG 的 timestamptz + 部分索引在这儿最省事，也不需要额外的分析链路。
--
-- 与 MySQL 的分工：
--   MySQL  放"客户业务档案"——客户、套餐、账单，这是运营商业务系统本来就有的数据；
--   PG     放"服务过程数据"——工单、评价、问答日志；
--   Redis  放"会话上下文"——会话列表、逐轮消息、在线状态，可丢可过期。
--   三者的生命周期完全不同，混在一个库里，清会话会连带工单，改套餐会碰日志。
--
-- 执行：psql -h 127.0.0.1 -U postgres -d customerService -f 01-pg-customer-service.sql
-- =============================================================================

-- 转人工工单
CREATE TABLE IF NOT EXISTS "customerService_tickets" (
    id              BIGSERIAL PRIMARY KEY,
    ticket_no       TEXT NOT NULL UNIQUE,
    conversation_id TEXT,
    topic           TEXT,
    phone           TEXT,
    detail          TEXT,
    queue_no        INTEGER NOT NULL DEFAULT 0,
    status          TEXT NOT NULL DEFAULT 'WAITING',   -- WAITING / OFFLINE / DONE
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

-- 问答日志：一行一轮问答。会话正文在 Redis（会过期），这里只留"可统计的骨头"
-- ——命中几条依据、是不是兜底、耗时多少。这三点决定了知识库要不要补语料。
CREATE TABLE IF NOT EXISTS cs_chat_log (
    id              BIGSERIAL PRIMARY KEY,
    conversation_id TEXT,
    question        TEXT NOT NULL,
    answer          TEXT,
    citations       INTEGER NOT NULL DEFAULT 0,
    fallback        BOOLEAN NOT NULL DEFAULT FALSE,
    latency_ms      INTEGER,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_cs_chat_log_created ON cs_chat_log(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_cs_chat_log_cid ON cs_chat_log(conversation_id);

-- 近 7 天兜底率：兜底率高说明语料没覆盖，是补知识库的直接依据
CREATE OR REPLACE VIEW cs_chat_quality AS
SELECT
    date_trunc('day', created_at)::date AS day,
    count(*)                                             AS turns,
    count(*) FILTER (WHERE fallback)                     AS fallbacks,
    round(100.0 * count(*) FILTER (WHERE fallback) / greatest(count(*), 1), 1) AS fallback_pct,
    round(avg(citations), 2)                             AS avg_citations,
    round(avg(latency_ms))                               AS avg_latency_ms
FROM cs_chat_log
GROUP BY 1
ORDER BY 1 DESC;