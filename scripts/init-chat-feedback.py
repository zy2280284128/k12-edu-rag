# -*- coding: utf-8 -*-
"""给 chatService_feedback 补上"谁对哪条答案投了什么票"的字段（幂等）"""
import psycopg2

conn = psycopg2.connect(host="localhost", port=5432, user="postgres", password="changeme",
                        dbname="chatService", client_encoding="UTF8")
conn.autocommit = True
cur = conn.cursor()
stmts = [
    'ALTER TABLE "chatService_feedback" ADD COLUMN IF NOT EXISTS conversation_id text',
    'ALTER TABLE "chatService_feedback" ADD COLUMN IF NOT EXISTS question text',
    'ALTER TABLE "chatService_feedback" ADD COLUMN IF NOT EXISTS answer_digest text',
    'ALTER TABLE "chatService_feedback" ADD COLUMN IF NOT EXISTS user_id bigint',
    'ALTER TABLE "chatService_feedback" ADD COLUMN IF NOT EXISTS vote text',
    'ALTER TABLE "chatService_feedback" ADD COLUMN IF NOT EXISTS comment text',
    'CREATE INDEX IF NOT EXISTS idx_feedback_conv ON "chatService_feedback"(conversation_id)',
    'CREATE INDEX IF NOT EXISTS idx_feedback_created ON "chatService_feedback"(created_at DESC)',
]
for s in stmts:
    cur.execute(s)
cur.execute("""select column_name from information_schema.columns
               where table_name='chatService_feedback' order by ordinal_position""")
print("cols:", [r[0] for r in cur.fetchall()])
conn.close()