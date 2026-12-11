-- ============================================================
-- 账号域 schema（MySQL 8+ / 9.x），库名 airag_auth
-- 运行：python scripts\init-auth-db.py
-- ============================================================
CREATE DATABASE IF NOT EXISTS airag_auth
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
USE airag_auth;

-- 用户
CREATE TABLE IF NOT EXISTS sys_user (
  id            BIGINT       NOT NULL AUTO_INCREMENT,
  username      VARCHAR(50)  NOT NULL COMMENT '登录名，唯一',
  password_hash CHAR(60)     NOT NULL COMMENT 'BCrypt',
  display_name  VARCHAR(50)  NOT NULL,
  email         VARCHAR(120) DEFAULT NULL,
  phone         VARCHAR(20)  DEFAULT NULL,
  status        TINYINT      NOT NULL DEFAULT 1 COMMENT '1启用 0停用',
  token_version INT          NOT NULL DEFAULT 0 COMMENT '改密/撤权时+1，令旧token失效',
  failed_count  INT          NOT NULL DEFAULT 0,
  locked_until  DATETIME     DEFAULT NULL,
  last_login_at DATETIME     DEFAULT NULL,
  tenant_id     BIGINT       NOT NULL DEFAULT 1,
  remark        VARCHAR(200) DEFAULT NULL,
  created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_username (username),
  KEY idx_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='账号';

-- 角色
CREATE TABLE IF NOT EXISTS sys_role (
  id          BIGINT      NOT NULL AUTO_INCREMENT,
  code        VARCHAR(50) NOT NULL COMMENT 'admin/editor/viewer',
  name        VARCHAR(50) NOT NULL,
  description VARCHAR(200) DEFAULT NULL,
  is_builtin  TINYINT     NOT NULL DEFAULT 0 COMMENT '1内置，禁止删除',
  created_at  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='角色';

-- 权限点
CREATE TABLE IF NOT EXISTS sys_permission (
  id        BIGINT       NOT NULL AUTO_INCREMENT,
  code      VARCHAR(80)  NOT NULL COMMENT 'kb:doc:write',
  name      VARCHAR(50)  NOT NULL,
  type      VARCHAR(10)  NOT NULL COMMENT 'MENU/BUTTON/API',
  parent_id BIGINT       NOT NULL DEFAULT 0,
  sort      INT          NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='权限点';

-- 用户-角色
CREATE TABLE IF NOT EXISTS sys_user_role (
  user_id BIGINT NOT NULL,
  role_id BIGINT NOT NULL,
  PRIMARY KEY (user_id, role_id),
  KEY idx_role (role_id),
  CONSTRAINT fk_ur_user FOREIGN KEY (user_id) REFERENCES sys_user (id) ON DELETE CASCADE,
  CONSTRAINT fk_ur_role FOREIGN KEY (role_id) REFERENCES sys_role (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户角色';

-- 角色-权限
CREATE TABLE IF NOT EXISTS sys_role_permission (
  role_id       BIGINT NOT NULL,
  permission_id BIGINT NOT NULL,
  PRIMARY KEY (role_id, permission_id),
  CONSTRAINT fk_rp_role FOREIGN KEY (role_id) REFERENCES sys_role (id) ON DELETE CASCADE,
  CONSTRAINT fk_rp_perm FOREIGN KEY (permission_id) REFERENCES sys_permission (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='角色权限';

-- 角色-数据范围（分类级）
CREATE TABLE IF NOT EXISTS sys_role_scope (
  id         BIGINT      NOT NULL AUTO_INCREMENT,
  role_id    BIGINT      NOT NULL,
  scope_type VARCHAR(20) NOT NULL DEFAULT 'CATEGORY',
  scope_id   VARCHAR(64) NOT NULL COMMENT '分类id，ALL 表示全部',
  PRIMARY KEY (id),
  UNIQUE KEY uk_role_scope (role_id, scope_type, scope_id),
  CONSTRAINT fk_rs_role FOREIGN KEY (role_id) REFERENCES sys_role (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='角色数据范围';

-- 刷新令牌
CREATE TABLE IF NOT EXISTS sys_refresh_token (
  id          BIGINT      NOT NULL AUTO_INCREMENT,
  user_id     BIGINT      NOT NULL,
  token_hash  CHAR(64)    NOT NULL COMMENT 'SHA-256',
  expires_at  DATETIME    NOT NULL,
  revoked     TINYINT     NOT NULL DEFAULT 0,
  replaced_by BIGINT      DEFAULT NULL,
  client_ip   VARCHAR(45) DEFAULT NULL,
  created_at  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_token (token_hash),
  KEY idx_user (user_id),
  CONSTRAINT fk_rt_user FOREIGN KEY (user_id) REFERENCES sys_user (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='刷新令牌';

-- 登录日志
CREATE TABLE IF NOT EXISTS sys_login_log (
  id         BIGINT      NOT NULL AUTO_INCREMENT,
  username   VARCHAR(50) NOT NULL,
  user_id    BIGINT      DEFAULT NULL,
  ip         VARCHAR(45) DEFAULT NULL,
  user_agent VARCHAR(300) DEFAULT NULL,
  success    TINYINT     NOT NULL,
  reason     VARCHAR(100) DEFAULT NULL,
  cost_ms    INT         DEFAULT NULL,
  created_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  KEY idx_user_time (user_id, created_at),
  KEY idx_time (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='登录日志';

-- 操作审计
CREATE TABLE IF NOT EXISTS sys_audit_log (
  id          BIGINT       NOT NULL AUTO_INCREMENT,
  user_id     BIGINT       DEFAULT NULL,
  username    VARCHAR(50)  DEFAULT NULL,
  action      VARCHAR(80)  NOT NULL COMMENT 'kb.doc.delete / auth.role.assign',
  target_type VARCHAR(30)  DEFAULT NULL,
  target_id   VARCHAR(64)  DEFAULT NULL,
  detail      JSON         DEFAULT NULL,
  ip          VARCHAR(45)  DEFAULT NULL,
  result      VARCHAR(10)  NOT NULL DEFAULT 'OK',
  created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  KEY idx_action_time (action, created_at),
  KEY idx_user_time (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='操作审计';

-- ============================================================
-- 种子数据（幂等）
-- ============================================================
INSERT INTO sys_role (code, name, description, is_builtin) VALUES
  ('admin',  '管理员', '全部权限', 1),
  ('editor', '编辑',   '文档读写与问答', 1),
  ('viewer', '访客',   '只读问答', 1)
ON DUPLICATE KEY UPDATE name = VALUES(name), description = VALUES(description);

INSERT INTO sys_permission (code, name, type, parent_id, sort) VALUES
  ('chat:ask',            '问答',           'API',    0, 10),
  ('chat:cache:warm',     '预热缓存',       'BUTTON', 0, 20),
  ('chat:cache:clear',    '清空缓存',       'BUTTON', 0, 21),
  ('chat:agent:use',      '智能体问答',     'API',    0, 22),
  ('kb:doc:read',         '查看文档',       'API',    0, 30),
  ('kb:doc:write',        '上传/删除文档',  'BUTTON', 0, 31),
  ('kb:category:manage',  '分类管理',       'BUTTON', 0, 32),
  ('eval:run',            '发起评测',       'BUTTON', 0, 40),
  ('eval:read',           '查看评测',       'API',    0, 41),
  ('cs:ticket:handle',    '处理工单',       'BUTTON', 0, 50),
  ('cs:stats',            '客服统计',       'API',    0, 51),
  ('cs:transfer',         '转人工',         'API',    0, 52),
  ('admin:user:read',     '用户查看',       'MENU',   0, 60),
  ('admin:user:write',    '用户管理',       'BUTTON', 0, 61),
  ('admin:role:read',     '角色查看',       'MENU',   0, 62),
  ('admin:role:write',    '角色管理',       'BUTTON', 0, 63),
  ('admin:audit:read',    '审计查看',       'MENU',   0, 64)
ON DUPLICATE KEY UPDATE name = VALUES(name), type = VALUES(type), sort = VALUES(sort);

-- admin 全量
INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r CROSS JOIN sys_permission p WHERE r.code = 'admin';

INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r JOIN sys_permission p
  ON p.code IN ('chat:ask','chat:agent:use','chat:cache:warm','kb:doc:read','kb:doc:write',
                'eval:read','cs:ticket:handle','cs:stats','cs:transfer')
WHERE r.code = 'editor';

INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r JOIN sys_permission p
  ON p.code IN ('chat:ask','kb:doc:read','cs:transfer')
WHERE r.code = 'viewer';

INSERT IGNORE INTO sys_role_scope (role_id, scope_type, scope_id)
SELECT id, 'CATEGORY', 'ALL' FROM sys_role WHERE code = 'admin';

-- editor / viewer 显式给 ALL：数据范围"缺省 = 无权限"，
-- 不写这一条，等 P2 的分类过滤上线后这两个角色会一篇文章都检索不到
INSERT IGNORE INTO sys_role_scope (role_id, scope_type, scope_id)
SELECT id, 'CATEGORY', 'ALL' FROM sys_role WHERE code IN ('editor', 'viewer');
-- ---------------------------------------------------------------- 菜单权限点
-- 每个页签一个 menu:*，决定左侧导航是否出现；网关的 PageAuthWebFilter 用同一份数据
-- 拦"直接敲 URL"。改可见性只需在 /admin/roles.html 勾选，不用改代码。
INSERT INTO sys_permission (code, name, type, parent_id, sort) VALUES
  ('menu:console', '工作台',     'MENU', 0, 1),
  ('menu:chat',    '问答工作台', 'MENU', 0, 2),
  ('menu:cs',      '智能客服',   'MENU', 0, 3),
  ('menu:kb',      '知识管理',   'MENU', 0, 4),
  ('menu:eval',    '运营与评测', 'MENU', 0, 5)
ON DUPLICATE KEY UPDATE name = VALUES(name), type = VALUES(type), sort = VALUES(sort);

-- admin：全部（CROSS JOIN 会带上刚插入的 menu:*）
INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r CROSS JOIN sys_permission p WHERE r.code = 'admin';

-- editor：五个页面全给
INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r JOIN sys_permission p
  ON p.code IN ('menu:console','menu:chat','menu:cs','menu:kb','menu:eval')
WHERE r.code = 'editor';

-- viewer：只留问答工作台和智能客服
INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r JOIN sys_permission p
  ON p.code IN ('menu:chat','menu:cs')
WHERE r.code = 'viewer';