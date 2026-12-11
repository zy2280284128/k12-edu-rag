-- ============================================================
-- 学务域数据（MySQL，库 cs）
-- 学员 / 课程 / 报名 / 订单
--
-- 为什么单开 edu_* 而不是复用 cs_customer（运营商那套）：
--   字段语义完全对不上——套餐月费 vs 课时费、流量 GB vs 剩余课时。
--   硬塞进同一张表，后面每个查询都要在脑子里做一次翻译，出错只是时间问题。
--   原来的 cs_* 保留不动，客服页切到学务域后它们只是留着的历史数据。
-- 幂等：可重复执行。
-- ============================================================
USE cs;

CREATE TABLE IF NOT EXISTS edu_student (
  student_no    VARCHAR(24)  NOT NULL COMMENT '学员号',
  phone         VARCHAR(20)  NOT NULL COMMENT '手机号，登录与查询用',
  name          VARCHAR(40)  NOT NULL COMMENT '学员姓名',
  level         VARCHAR(16)  NOT NULL DEFAULT '普通学员' COMMENT 'VIP学员/普通学员',
  city          VARCHAR(32)  DEFAULT NULL,
  member_until  DATE         DEFAULT NULL COMMENT '会员有效期（VIP 才有）',
  joined_at     DATE         DEFAULT NULL COMMENT '入学日期',
  PRIMARY KEY (student_no),
  UNIQUE KEY uk_edu_student_phone (phone)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='学员档案';

CREATE TABLE IF NOT EXISTS edu_course (
  code          VARCHAR(24)   NOT NULL COMMENT '课程编码',
  name          VARCHAR(60)   NOT NULL,
  category      VARCHAR(24)   NOT NULL COMMENT '课程分类：编程开发/语言学习/青少素养/学历提升',
  stage         VARCHAR(40)   DEFAULT NULL COMMENT '适龄/阶段说明',
  price         DECIMAL(10,2) NOT NULL DEFAULT 0 COMMENT '标准价（元/期）',
  lessons       INT           NOT NULL DEFAULT 0 COMMENT '总课时',
  lesson_minutes INT          NOT NULL DEFAULT 45,
  PRIMARY KEY (code),
  KEY idx_edu_course_cat (category)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='课程目录';

CREATE TABLE IF NOT EXISTS edu_enrollment (
  id            BIGINT       NOT NULL AUTO_INCREMENT,
  student_no    VARCHAR(24)  NOT NULL,
  course_code   VARCHAR(24)  NOT NULL,
  class_name    VARCHAR(60)  DEFAULT NULL COMMENT '班型，如 Scratch 启蒙 A 班',
  teacher       VARCHAR(40)  DEFAULT NULL,
  lessons_total INT          NOT NULL DEFAULT 0,
  lessons_used  INT          NOT NULL DEFAULT 0,
  enrolled_at   DATE         DEFAULT NULL,
  status        VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/FINISHED/REFUNDED',
  PRIMARY KEY (id),
  KEY idx_edu_enroll_student (student_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='报名与课时消耗';

CREATE TABLE IF NOT EXISTS edu_order (
  id            BIGINT        NOT NULL AUTO_INCREMENT,
  order_no      VARCHAR(32)   NOT NULL,
  student_no    VARCHAR(24)   NOT NULL,
  course_code   VARCHAR(24)   DEFAULT NULL,
  amount        DECIMAL(10,2) NOT NULL DEFAULT 0,
  paid_at       DATETIME      DEFAULT NULL,
  channel       VARCHAR(16)   DEFAULT NULL COMMENT '微信/支付宝/对公转账',
  status        VARCHAR(16)   NOT NULL DEFAULT 'PAID' COMMENT 'PAID/REFUNDING/REFUNDED',
  invoice       VARCHAR(16)   NOT NULL DEFAULT 'NONE' COMMENT 'NONE/ISSUED/APPLIED',
  PRIMARY KEY (id),
  UNIQUE KEY uk_edu_order_no (order_no),
  KEY idx_edu_order_student (student_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='缴费订单';

-- ---------------------------------------------------------------- 种子数据
INSERT INTO edu_student (student_no, phone, name, level, city, member_until, joined_at) VALUES
  ('QH2024001', '13800138000', '向阳',   'VIP学员', '郑州', '2027-01-21', '2024-03-02'),
  ('QH2024002', '13900139000', '李思远', '普通学员', '郑州', '2026-08-15', '2025-06-18')
ON DUPLICATE KEY UPDATE name = VALUES(name), level = VALUES(level), member_until = VALUES(member_until);

INSERT INTO edu_course (code, name, category, stage, price, lessons, lesson_minutes) VALUES
  ('CP01', '少儿编程 · Scratch 启蒙', '青少素养', '7–9 岁 · 零基础',  4800.00, 48, 60),
  ('CP02', '少儿编程 · Python 基础',  '青少素养', '10–12 岁 · 有图形化基础', 5600.00, 48, 60),
  ('CP03', '少儿编程 · 算法进阶',     '青少素养', '13 岁以上 · 备赛方向', 6800.00, 48, 90),
  ('EN01', '成人英语 · 商务口语',     '语言学习', 'B1 及以上',        6200.00, 40, 60),
  ('JP01', '日语 · 零基础入门',       '语言学习', 'N5 起点',          3980.00, 36, 60),
  ('ZT01', '成人学历 · 专升本辅导',   '学历提升', '专科在读/毕业',     8800.00, 60, 90)
ON DUPLICATE KEY UPDATE name = VALUES(name), price = VALUES(price), lessons = VALUES(lessons);

INSERT INTO edu_enrollment (student_no, course_code, class_name, teacher, lessons_total, lessons_used, enrolled_at, status) VALUES
  ('QH2024001', 'CP02', 'Python 基础 · 周三 18:30 班', '陈老师', 48, 30, '2025-09-06', 'ACTIVE'),
  ('QH2024001', 'CP03', '算法进阶 · 周六 10:00 班',   '周老师', 48, 6,  '2026-11-14', 'ACTIVE'),
  ('QH2024001', 'EN01', '商务口语 · 周日 14:00 班',   'Amy',   40, 40, '2024-03-10', 'FINISHED'),
  ('QH2024002', 'CP01', 'Scratch 启蒙 · 周六 09:00 班', '王老师', 48, 12, '2026-09-05', 'ACTIVE'),
  ('QH2024002', 'JP01', '日语入门 · 周二 19:00 班',   '佐藤',  36, 4,  '2026-11-03', 'ACTIVE');

INSERT INTO edu_order (order_no, student_no, course_code, amount, paid_at, channel, status, invoice) VALUES
  ('QH202611140001', 'QH2024001', 'CP03', 6800.00, '2026-11-14 10:22:00', '微信',     'PAID',  'ISSUED'),
  ('QH202609060002', 'QH2024001', 'CP02', 5600.00, '2025-09-06 15:40:00', '支付宝',   'PAID',  'NONE'),
  ('QH202403100003', 'QH2024001', 'EN01', 6200.00, '2024-03-10 11:05:00', '对公转账', 'PAID',  'ISSUED'),
  ('QH202609050004', 'QH2024002', 'CP01', 4800.00, '2026-09-05 09:18:00', '微信',     'PAID',  'APPLIED'),
  ('QH202611030005', 'QH2024002', 'JP01', 3980.00, '2026-11-03 20:31:00', '微信',     'PAID',  'NONE')
ON DUPLICATE KEY UPDATE amount = VALUES(amount), status = VALUES(status);