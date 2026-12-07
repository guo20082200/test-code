-- ============================================================================
-- Fundamentals 基本面数据 — PostgreSQL 表结构
-- 对应接口文档：doc/quant/fundamentals/02-profile.md（GET /profile）
-- 数据来源：Twelve Data API（https://api.twelvedata.com/profile）
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 表：company_profile — 公司概况表
-- 存储 /profile 接口返回的公司基本信息：名称、行业、板块、CEO、总部地址等。
-- 同一标的不同交易所各存一条，唯一键为 (symbol, mic_code)。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS td_company_profile (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, -- 自增主键
    symbol       VARCHAR(32)  NOT NULL,              -- 标的代码，如 AAPL；优先股用点号分隔，如 BRK.A
    exchange     VARCHAR(64),                        -- 交易所名称，如 NASDAQ
    mic_code     VARCHAR(16),                        -- 交易所市场标识码（MIC，ISO 10383），如 XNGS
    name         VARCHAR(255),                       -- 公司名称，如 Apple Inc.
    sector       VARCHAR(128),                       -- 所属板块，如 Technology
    industry     VARCHAR(128),                       -- 所属行业，如 Consumer Electronics
    employees    INTEGER,                            -- 员工数量
    website      TEXT,                               -- 公司官网（注意清洗原始数据中的反引号等脏字符）
    description  TEXT,                               -- 公司简介
    type         VARCHAR(64),                        -- 证券类型，如 Common Stock
    ceo          VARCHAR(255),                       -- 首席执行官姓名
    address      VARCHAR(255),                       -- 地址 1（街道）
    address2     VARCHAR(255),                       -- 地址 2（部门/楼层等）
    city         VARCHAR(128),                       -- 城市
    zip          VARCHAR(32),                        -- 邮政编码
    state        VARCHAR(64),                        -- 州/省，如 CA
    country      VARCHAR(64),                        -- 国家，如 United States
    phone        VARCHAR(64),                        -- 联系电话
    fetched_at   TIMESTAMPTZ  NOT NULL DEFAULT now(), -- 数据拉取时间
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(), -- 数据更新时间
    -- 唯一约束：同一标的不同交易所各存一条
    -- PG15+ 可改为 UNIQUE NULLS NOT DISTINCT (symbol, mic_code) 以处理 mic_code 为空的情况
    CONSTRAINT uk_company_profile_symbol_mic UNIQUE (symbol, mic_code)
);

COMMENT ON TABLE  td_company_profile            IS '公司概况表（Twelve Data /profile 接口）';
COMMENT ON COLUMN td_company_profile.id         IS '自增主键';
COMMENT ON COLUMN td_company_profile.symbol     IS '标的代码，如 AAPL';
COMMENT ON COLUMN td_company_profile.exchange   IS '交易所名称，如 NASDAQ';
COMMENT ON COLUMN td_company_profile.mic_code   IS '市场标识码（MIC，ISO 10383），如 XNGS';
COMMENT ON COLUMN td_company_profile.name       IS '公司名称';
COMMENT ON COLUMN td_company_profile.sector     IS '所属板块';
COMMENT ON COLUMN td_company_profile.industry   IS '所属行业';
COMMENT ON COLUMN td_company_profile.employees  IS '员工数量';
COMMENT ON COLUMN td_company_profile.website    IS '公司官网';
COMMENT ON COLUMN td_company_profile.description IS '公司简介';
COMMENT ON COLUMN td_company_profile.type       IS '证券类型，如 Common Stock';
COMMENT ON COLUMN td_company_profile.ceo        IS '首席执行官姓名';
COMMENT ON COLUMN td_company_profile.address    IS '地址 1（街道）';
COMMENT ON COLUMN td_company_profile.address2   IS '地址 2';
COMMENT ON COLUMN td_company_profile.city       IS '城市';
COMMENT ON COLUMN td_company_profile.zip        IS '邮政编码';
COMMENT ON COLUMN td_company_profile.state      IS '州/省';
COMMENT ON COLUMN td_company_profile.country    IS '国家';
COMMENT ON COLUMN td_company_profile.phone      IS '联系电话';
COMMENT ON COLUMN td_company_profile.fetched_at IS '数据拉取时间';
COMMENT ON COLUMN td_company_profile.updated_at IS '数据更新时间';

-- ----------------------------------------------------------------------------
-- 索引：按板块 / 国家筛选的常用查询
-- ----------------------------------------------------------------------------
CREATE INDEX IF NOT EXISTS idx_company_profile_sector  ON td_company_profile (sector);   -- 按板块查询
CREATE INDEX IF NOT EXISTS idx_company_profile_country ON td_company_profile (country);  -- 按国家查询

-- ----------------------------------------------------------------------------
-- 写入/更新示例：幂等 upsert，适配定时同步场景
-- 同一 (symbol, mic_code) 已存在时更新全部业务字段并刷新时间戳
-- ----------------------------------------------------------------------------
-- INSERT INTO td_company_profile (
--     symbol, exchange, mic_code, name, sector, industry, employees,
--     website, description, type, ceo, address, address2,
--     city, zip, state, country, phone, fetched_at, updated_at
-- ) VALUES (
--     'AAPL', 'NASDAQ', 'XNGS', 'Apple Inc.', 'Technology', 'Consumer Electronics', 167000,
--     'https://www.apple.com', 'Apple Inc. is a technology company...', 'Common Stock',
--     'Mr. John Ternus', 'One Apple Park Way', 'MS 927-4GC',
--     'Cupertino', '95014', 'CA', 'United States', '(408) 996-1010', now(), now()
-- )
-- ON CONFLICT (symbol, mic_code) DO UPDATE SET
--     exchange     = EXCLUDED.exchange,
--     name         = EXCLUDED.name,
--     sector       = EXCLUDED.sector,
--     industry     = EXCLUDED.industry,
--     employees    = EXCLUDED.employees,
--     website      = EXCLUDED.website,
--     description  = EXCLUDED.description,
--     type         = EXCLUDED.type,
--     ceo          = EXCLUDED.ceo,
--     address      = EXCLUDED.address,
--     address2     = EXCLUDED.address2,
--     city         = EXCLUDED.city,
--     zip          = EXCLUDED.zip,
--     state        = EXCLUDED.state,
--     country      = EXCLUDED.country,
--     phone        = EXCLUDED.phone,
--     fetched_at   = now(),
--     updated_at   = now();