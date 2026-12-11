# -*- coding: utf-8 -*-
import psycopg2

conn = psycopg2.connect(host="localhost", port=5432, user="postgres", password="changeme",
                        dbname="chatService", client_encoding="UTF8")
conn.autocommit = True
cur = conn.cursor()
cur.execute("select table_name from information_schema.tables where table_schema='public' order by 1")
print("tables:", [r[0] for r in cur.fetchall()])
cur.execute("""select column_name,data_type from information_schema.columns
               where table_name='chatService_feedback' order by ordinal_position""")
print("feedback cols:", cur.fetchall())
cur.execute("select count(*) from \"chatService_feedback\"")
print("feedback rows:", cur.fetchone()[0])
conn.close()