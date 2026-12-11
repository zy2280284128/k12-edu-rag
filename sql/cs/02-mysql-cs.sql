-- =============================================================================
-- 客服服务 · MySQL 部分（库：cs @ 127.0.0.1:3306）
--
-- 这里只放"客户业务档案"：客户 -> 套餐 -> 账单。
-- 它们本来就是运营商业务系统的数据，放在 MySQL 里最贴近真实架构；
-- 客服页用它做个性化回答（"我这个月为什么多了 38 块"），而不是拿知识库硬猜。
--
-- 注意：手机号是脱敏可查的唯一键，演示数据全部虚构，不对应任何真实用户。
-- =============================================================================

CREATE DATABASE IF NOT EXISTS cs DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
USE cs;

-- 客户档案
CREATE TABLE IF NOT EXISTS cs_customer (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY,
    phone        VARCHAR(20)  NOT NULL UNIQUE,
    name         VARCHAR(50)  NOT NULL,
    level        VARCHAR(20)  NOT NULL DEFAULT '普通',   -- 普通 / 银卡 / 金卡
    plan_code    VARCHAR(30)  NOT NULL,
    contract_end DATE         NULL,                      -- 合约到期日；NULL 表示无合约
    city         VARCHAR(30)  NULL,
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB;

-- 套餐目录
CREATE TABLE IF NOT EXISTS cs_plan (
    code           VARCHAR(30)   PRIMARY KEY,
    name           VARCHAR(60)   NOT NULL,
    monthly_fee    DECIMAL(10,2) NOT NULL,
    data_gb        INT           NOT NULL,
    voice_min      INT           NOT NULL,
    contract_months INT          NOT NULL DEFAULT 0,
    penalty_note   VARCHAR(255)  NULL
) ENGINE=InnoDB;

-- 账单（按月一期）
CREATE TABLE IF NOT EXISTS cs_bill (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    phone         VARCHAR(20)   NOT NULL,
    period        CHAR(7)       NOT NULL,               -- 2026-11
    amount        DECIMAL(10,2) NOT NULL,
    data_used_gb  DECIMAL(6,1)  NOT NULL DEFAULT 0,
    voice_used_min INT          NOT NULL DEFAULT 0,
    extra_fee     DECIMAL(10,2) NOT NULL DEFAULT 0,     -- 套餐外费用：这是"话费变多"的根因
    status        VARCHAR(10)   NOT NULL DEFAULT '未缴',
    paid_at       DATETIME      NULL,
    UNIQUE KEY uk_bill_phone_period (phone, period)
) ENGINE=InnoDB;

-- ---------------------------------------------------------------- 演示数据
INSERT INTO cs_plan (code, name, monthly_fee, data_gb, voice_min, contract_months, penalty_note) VALUES
  ('XY59',  '星享 59 套餐',   59.00,  20,  200, 12, '合约期 12 个月，提前解约按剩余月数 ×20 元计'),
  ('XY99',  '星享 99 套餐',   99.00,  60,  500, 12, '合约期 12 个月，提前解约按剩余月数 ×30 元计'),
  ('XY129', '星享 129 套餐', 129.00, 120, 1000, 24, '合约期 24 个月，提前解约按剩余月数 ×40 元计'),
  ('XY199', '星享 199 套餐', 199.00, 200, 2000, 24, '合约期 24 个月，提前解约按剩余月数 ×50 元计')
ON DUPLICATE KEY UPDATE name = VALUES(name), monthly_fee = VALUES(monthly_fee);

INSERT INTO cs_customer (phone, name, level, plan_code, contract_end, city) VALUES
  ('13800138000', '张 先生', '金卡', 'XY129', '2027-06-30', '郑州'),
  ('13900139000', '李 女士', '银卡', 'XY99',  '2026-12-31', '郑州'),
  ('13700137000', '王 先生', '普通', 'XY59',  NULL,         '洛阳')
ON DUPLICATE KEY UPDATE name = VALUES(name), plan_code = VALUES(plan_code);

INSERT INTO cs_bill (phone, period, amount, data_used_gb, voice_used_min, extra_fee, status, paid_at) VALUES
  ('13800138000', '2026-12', 167.00, 126.4, 412,  38.00, '未缴', NULL),
  ('13800138000', '2026-11', 129.00,  98.2, 336,   0.00, '已缴', '2026-11-05 10:12:00'),
  ('13800138000', '2026-10', 137.50, 121.0, 355,   8.50, '已缴', '2026-10-06 09:40:00'),
  ('13900139000', '2026-12',  99.00,  54.1, 260,   0.00, '未缴', NULL),
  ('13900139000', '2026-11', 109.00,  63.8, 289,  10.00, '已缴', '2026-11-08 14:20:00'),
  ('13700137000', '2026-12',  74.00,  22.6, 180,  15.00, '未缴', NULL)
ON DUPLICATE KEY UPDATE amount = VALUES(amount);