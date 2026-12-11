-- ============================================================
-- knowledgeService 库建表脚本（唯一写入方：knowledge-service）
-- 执行：psql -U postgres -d knowledgeService -f sql/knowledge-schema.sql
--
-- 注意：本库必须先 CREATE EXTENSION vector;（pgvector）
--       向量表 knowledgeService_vector_store 由 Spring AI 的 initialize-schema 自动建，
--       这里不手工建，避免字段/索引与框架版本不一致。
-- ============================================================

CREATE EXTENSION IF NOT EXISTS vector;

-- 切片正文：事实来源（向量库不可枚举，删文档/统计/BM25 都靠它）
CREATE TABLE IF NOT EXISTS "knowledgeService_chunks" (
    id        TEXT PRIMARY KEY,
    source    TEXT NOT NULL,
    seq       INTEGER NOT NULL,
    text      TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_knowledgeService_chunks_source ON "knowledgeService_chunks"(source);

-- 每篇源文件的增量依据：hash / 片数 / chunk id 列表
CREATE TABLE IF NOT EXISTS "knowledgeService_sources" (
    source     TEXT PRIMARY KEY,
    hash       TEXT NOT NULL,
    chunks     INTEGER NOT NULL,
    ids        TEXT NOT NULL,   -- JSON 数组字符串
    updated_at TEXT NOT NULL
);

-- 知识库分类（标签，不是目录树）
CREATE TABLE IF NOT EXISTS "knowledgeService_categories" (
    id         TEXT PRIMARY KEY,
    name       TEXT NOT NULL UNIQUE,
    created_at BIGINT NOT NULL
);

-- 文档 -> 分类归属
CREATE TABLE IF NOT EXISTS "knowledgeService_doc_categories" (
    doc_name    TEXT PRIMARY KEY,
    category_id TEXT NOT NULL REFERENCES "knowledgeService_categories"(id) ON DELETE CASCADE
);