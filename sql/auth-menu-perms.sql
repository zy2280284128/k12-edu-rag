-- ============================================================
-- 菜单（页面）权限点：把"访客能看到哪些页签"变成一份可配置的数据
-- 库：airag_auth（MySQL）
-- 幂等：重复执行不会重复插入，也不会覆盖已有授权之外的东西
--
-- 为什么菜单也要进权限表：
--   以前导航是写死在 5 个 html 里的，谁能看到什么页签只能靠改代码。
--   现在每个页签对应一个 menu:* 权限点，角色页勾一下就能控制可见性，
--   网关的 PageAuthWebFilter 再用同一份数据拦直接敲 URL 的情况——
--   前端隐藏是体验，服务端拦截才是权限。
-- ============================================================
USE airag_auth;

INSERT INTO sys_permission (code, name, type, parent_id, sort) VALUES
  ('menu:console', '工作台',     'MENU', 0, 1),
  ('menu:chat',    '问答工作台', 'MENU', 0, 2),
  ('menu:cs',      '智能客服',   'MENU', 0, 3),
  ('menu:kb',      '知识管理',   'MENU', 0, 4),
  ('menu:eval',    '运营与评测', 'MENU', 0, 5)
ON DUPLICATE KEY UPDATE name = VALUES(name), type = VALUES(type), sort = VALUES(sort);

-- 管理员：全部菜单（顺带把新增的权限点也补上）
INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r CROSS JOIN sys_permission p WHERE r.code = 'admin';

-- 维护者：五个页面全给（他自己的活就在知识管理和运营里）
INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r JOIN sys_permission p
  ON p.code IN ('menu:console','menu:chat','menu:cs','menu:kb','menu:eval')
WHERE r.code = 'editor';

-- 访客：只留问答工作台和智能客服两个页签
INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r JOIN sys_permission p
  ON p.code IN ('menu:chat','menu:cs')
WHERE r.code = 'viewer';

-- 访客原有的两个菜单权限点之外，把之前错误给到访客的管理类权限点收回：
-- 只读角色不该有"处理工单""看统计""上传文档"这些入口，留着就是越权的口子
DELETE rp FROM sys_role_permission rp
  JOIN sys_role r ON r.id = rp.role_id
  JOIN sys_permission p ON p.id = rp.permission_id
WHERE r.code = 'viewer'
  AND p.code IN ('cs:ticket:handle','cs:stats','kb:doc:write','kb:category:manage',
                 'eval:run','admin:user:read','admin:user:write','admin:role:read','admin:role:write','admin:audit:read');