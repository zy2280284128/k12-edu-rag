# -*- coding: utf-8 -*-
"""初始化 airag_auth 库：执行 sql/auth-schema.sql，可选创建首个管理员。
用法：
  python scripts\\init-auth-db.py                 # 只建表 + 种子
  python scripts\\init-auth-db.py --admin admin <设置一个强口令>  # 顺带建管理员（已存在则跳过）
"""
import argparse
import os
import re
import sys

import pymysql

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SQL_FILE = os.path.join(ROOT, "sql", "auth-schema.sql")


def conn(db=None):
    return pymysql.connect(
        host=os.getenv("MYSQL_HOST", "127.0.0.1"),
        port=int(os.getenv("MYSQL_PORT", "3306")),
        user=os.getenv("MYSQL_USER", "admin"),
        password=os.getenv("MYSQL_PASSWORD", "changeme"),
        charset="utf8mb4",
        database=db,
        autocommit=True,
    )


def split_sql(text):
    lines = []
    for ln in text.splitlines():
        s = ln.strip()
        if not s or s.startswith("--"):
            continue
        lines.append(ln)
    body = "\n".join(lines)
    return [x.strip() for x in body.split(";") if x.strip()]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--admin", nargs=2, metavar=("USERNAME", "PASSWORD"))
    ap.add_argument("--display-name", default="系统管理员")
    args = ap.parse_args()

    with open(SQL_FILE, encoding="utf-8") as f:
        stmts = split_sql(f.read())

    c = conn()
    with c.cursor() as cur:
        for s in stmts:
            cur.execute(s)
        print("schema ok, statements =", len(stmts))
        cur.execute("USE airag_auth")
        cur.execute("select count(*) from sys_user")
        print("users =", cur.fetchone()[0])

    if args.admin:
        import bcrypt  # noqa

        username, password = args.admin
        h = bcrypt.hashpw(password.encode(), bcrypt.gensalt(rounds=10)).decode()
        with c.cursor() as cur:
            cur.execute("USE airag_auth")
            cur.execute("select id from sys_user where username=%s", (username,))
            row = cur.fetchone()
            if row:
                cur.execute("update sys_user set password_hash=%s, status=1 where id=%s", (h, row[0]))
                uid = row[0]
                print("admin exists, password reset:", username, uid)
            else:
                cur.execute(
                    "insert into sys_user(username,password_hash,display_name,status) values(%s,%s,%s,1)",
                    (username, h, args.display_name),
                )
                uid = cur.lastrowid
                print("admin created:", username, uid)
            cur.execute(
                "insert ignore into sys_user_role(user_id,role_id) "
                "select %s, id from sys_role where code='admin'",
                (uid,),
            )
    c.close()


if __name__ == "__main__":
    main()