-- =============================================================================
-- 激活码表 activation_code
-- 幂等脚本：库中缺什么补什么，可重复执行
-- 存储明文激活码，核销时直接匹配
-- =============================================================================

CREATE TABLE IF NOT EXISTS activation_code (
    id                   BIGSERIAL       PRIMARY KEY,
    code                 VARCHAR(48)     NOT NULL UNIQUE,
    used                 BOOLEAN         NOT NULL DEFAULT false,
    fetch_time           TIMESTAMP,
    fetch_user           VARCHAR(50),
    device_id            VARCHAR(100),
    expire_time          TIMESTAMP,
    remark               VARCHAR(200),
    official_status      VARCHAR(20),
    official_use_status  INTEGER,
    official_use_time    TIMESTAMP,
    official_product     VARCHAR(100),
    official_device      VARCHAR(200),
    official_code        INTEGER,
    official_checked_at  TIMESTAMP,
    official_autho_limit INTEGER,
    official_autho_status INTEGER,
    official_fixed_years INTEGER,
    official_fixed_months INTEGER,
    official_fixed_days  INTEGER,
    official_fixed_active_time TIMESTAMP,
    official_fixed_overdue_time TIMESTAMP,
    official_service_start_time TIMESTAMP,
    official_autho_mode  INTEGER,
    official_device_brand VARCHAR(100),
    official_batch_offline_code BOOLEAN,
    create_time          TIMESTAMP       NOT NULL DEFAULT NOW()
);

-- -----------------------------------------------------------------------------
-- 老库升级：官方联网验证字段（新库上面已建全，此处为已存在的旧表补列，幂等）
-- -----------------------------------------------------------------------------
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_status      VARCHAR(20);
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_use_status INTEGER;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_use_time   TIMESTAMP;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_product    VARCHAR(100);
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_device     VARCHAR(200);
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_code       INTEGER;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_checked_at TIMESTAMP;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_autho_limit INTEGER;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_autho_status INTEGER;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_fixed_years INTEGER;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_fixed_months INTEGER;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_fixed_days INTEGER;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_fixed_active_time TIMESTAMP;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_fixed_overdue_time TIMESTAMP;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_service_start_time TIMESTAMP;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_autho_mode INTEGER;
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_device_brand VARCHAR(100);
ALTER TABLE activation_code ADD COLUMN IF NOT EXISTS official_batch_offline_code BOOLEAN;

COMMENT ON TABLE  activation_code               IS '激活码表（存储明文激活码）';
COMMENT ON COLUMN activation_code.id             IS '主键（自增）';
COMMENT ON COLUMN activation_code.code           IS '激活码明文（唯一，最长 48 字符）';
COMMENT ON COLUMN activation_code.used           IS '使用状态：false=未使用，true=已使用/已核销';
COMMENT ON COLUMN activation_code.fetch_time     IS '被领取/核销时间';
COMMENT ON COLUMN activation_code.fetch_user     IS '获取人用户名（未获取时为 NULL）';
COMMENT ON COLUMN activation_code.device_id      IS '核销绑定的设备标识（未核销时为 NULL）';
COMMENT ON COLUMN activation_code.expire_time    IS '过期时间（NULL=永不过期）';
COMMENT ON COLUMN activation_code.remark         IS '备注（来源/批次/用途，最长 200 字符）';
COMMENT ON COLUMN activation_code.official_status      IS '官方验证状态枚举：USED/UNUSED/INVALID/NON_UOS/ERROR；NULL=未验证或存量数据';
COMMENT ON COLUMN activation_code.official_use_status IS '官方接口 use_status（1=已使用）；NULL=未取到有效状态';
COMMENT ON COLUMN activation_code.official_use_time   IS '官方记录的激活/使用时间';
COMMENT ON COLUMN activation_code.official_product    IS '官方产品名称（name_cn）';
COMMENT ON COLUMN activation_code.official_device     IS '官方记录的激活设备（manu_name + manu_device_name）';
COMMENT ON COLUMN activation_code.official_code       IS '官方接口顶层业务 code（0=请求成功，非 0=码无效或官方侧异常，NULL=未发起请求）';
COMMENT ON COLUMN activation_code.official_checked_at IS '本地最后一次官方验证结果发生变化（或首次验证）的时间';
COMMENT ON COLUMN activation_code.official_autho_limit IS '官方 row.autho_limit（授权数量/期限类型，1/2/3）';
COMMENT ON COLUMN activation_code.official_autho_status IS '官方 row.status（授权子类型，如 2=固定时长）';
COMMENT ON COLUMN activation_code.official_fixed_years IS '官方 row.fixed_years（固定授权年限）';
COMMENT ON COLUMN activation_code.official_fixed_months IS '官方 row.fixed_months（固定授权月数）';
COMMENT ON COLUMN activation_code.official_fixed_days  IS '官方 row.fixed_days（固定授权天数）';
COMMENT ON COLUMN activation_code.official_fixed_active_time IS '官方 row.fixed_active_time（固定授权生效时间）';
COMMENT ON COLUMN activation_code.official_fixed_overdue_time IS '官方 row.fixed_overdue_time（固定授权截止时间）';
COMMENT ON COLUMN activation_code.official_service_start_time IS '官方 row.service_start_time（售后服务开始时间）';
COMMENT ON COLUMN activation_code.official_autho_mode  IS '官方 row.autho_mode（授权模式，1=Open、2=OEM 等）';
COMMENT ON COLUMN activation_code.official_device_brand IS '官方 row.device_brand（设备品牌）';
COMMENT ON COLUMN activation_code.official_batch_offline_code IS '官方 row.is_batch_offline_active_code（是否批量离线激活码）';
COMMENT ON COLUMN activation_code.create_time    IS '创建时间（JPA @CreationTimestamp 自动填充）';

-- -----------------------------------------------------------------------------
-- 索引
-- -----------------------------------------------------------------------------
-- code 唯一索引通过 UNIQUE 约束自动创建

CREATE INDEX IF NOT EXISTS idx_activation_code_used
    ON activation_code (used);

CREATE INDEX IF NOT EXISTS idx_activation_code_fetch_user
    ON activation_code (fetch_user);

CREATE INDEX IF NOT EXISTS idx_activation_code_fetch_time
    ON activation_code (fetch_time DESC);

-- 复合索引：管理端列表「未使用在前按 ID 升序，已使用在后按 fetch_time 倒序」
CREATE INDEX IF NOT EXISTS idx_activation_code_used_fetch_time
    ON activation_code (used, fetch_time DESC);
