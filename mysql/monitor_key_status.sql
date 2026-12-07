-- ============================================================================
-- MySQL 8.4 核心状态指标一键监控脚本
-- 用法: mysql -uroot -p < monitor_key_status.sql
--   或在 mysql 客户端内: source /path/to/monitor_key_status.sql
-- 配套文档: global_status_all_variables.md「各分组重点关注指标」
-- ============================================================================

-- ============================================================================
-- 第 1 部分: 硬告警 (正常恒为 0, > 0 立即处理)
-- ============================================================================
SELECT '【硬告警】I/O 与缓冲池积压 (全部应为 0)' AS section;

SELECT
    VARIABLE_NAME  AS 指标,
    VARIABLE_VALUE AS 当前值
FROM performance_schema.global_status
WHERE VARIABLE_NAME IN (
    'Innodb_data_pending_reads',        -- 数据文件读积压  >0=读瓶颈
    'Innodb_data_pending_writes',       -- 数据文件写积压  >0=刷脏瓶颈
    'Innodb_data_pending_fsyncs',       -- fsync 积压      >0=落盘瓶颈
    'Innodb_os_log_pending_fsyncs',     -- redo fsync 积压 >0=日志盘瓶颈
    'Innodb_buffer_pool_wait_free'      -- 池满阻塞写入    >0=缓冲池过小
)
AND CAST(VARIABLE_VALUE AS UNSIGNED) > 0
UNION ALL
SELECT
    'Performance_schema_lost_events' AS 指标,
    SUM(CAST(VARIABLE_VALUE AS UNSIGNED)) AS 当前值
FROM performance_schema.global_status
WHERE VARIABLE_NAME LIKE 'Performance_schema_%_lost'
HAVING SUM(CAST(VARIABLE_VALUE AS UNSIGNED)) > 0;

-- 若上面无结果输出 = 硬告警全部通过

-- ============================================================================
-- 第 2 部分: 核心健康指标 (含阈值判定)
-- ============================================================================
SELECT '【健康指标】命中率 / 并发 / 锁 / 检查点' AS section;

SELECT
    -- 读缓存回报率
    ROUND((1 - bpr.v / bprq.v) * 100, 4)                                AS `缓冲池命中率%`,
    CASE WHEN (1 - bpr.v / bprq.v) * 100 >= 99 THEN 'OK'
         WHEN (1 - bpr.v / bprq.v) * 100 >= 95 THEN '偏低:考虑加内存'
         ELSE '异常:池太小/全表扫描泛滥' END                             AS `命中率判定`,
    -- 并发与连接
    tr.v                                                                AS `当前活跃线程`,
    tc.v                                                                AS `当前连接数`,
    CONCAT(ROUND(tc.v / mx.v * 100, 1), '%')                            AS `连接水位`,
    CASE WHEN tc.v / mx.v < 0.8 THEN 'OK' ELSE '警告:连接接近上限' END  AS `连接判定`,
    mxc.v                                                               AS `历史连接峰值`,
    -- 事务质量
    CONCAT(ROUND(rb.v / (cm.v + rb.v) * 100, 2), '%')                   AS `回滚率`,
    CASE WHEN cm.v + rb.v = 0 OR rb.v / (cm.v + rb.v) < 0.05 THEN 'OK'
         ELSE '警告:事务频繁失败' END                                    AS `回滚判定`,
    ROUND(lt.v / 1000, 1)                                               AS `行锁累计等待s`,
    ROUND(lta.v, 1)                                                     AS `行锁平均等待ms`,
    CASE WHEN lta.v < 10 THEN 'OK' ELSE '警告:锁竞争' END               AS `锁判定`,
    lw.v                                                                AS `行锁等待次数`,
    -- 检查点压力 (8.4 新增 redo 变量)
    FORMAT(cur_lsn.v - ckpt_lsn.v, 0)                                   AS `checkpoint_age`,
    CONCAT(ROUND((cur_lsn.v - ckpt_lsn.v) / 1024 / 1024, 1), ' MB')     AS `活跃日志量`
FROM
    (SELECT CAST(MAX(CASE WHEN VARIABLE_NAME='Innodb_buffer_pool_reads' THEN VARIABLE_VALUE END) AS UNSIGNED) v
     FROM performance_schema.global_status WHERE VARIABLE_NAME='Innodb_buffer_pool_reads') bpr,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_buffer_pool_read_requests') bprq,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Threads_running') tr,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Threads_connected') tc,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Max_used_connections') mxc,
    (SELECT CAST(@@max_connections AS UNSIGNED) v) mx,
    -- Com_* 不在 global_status 表中(由 SHOW 动态合成), 从语句事件统计表取等价值
    (SELECT MAX(CASE WHEN EVENT_NAME='statement/sql/commit' THEN COUNT_STAR END) v
     FROM performance_schema.events_statements_summary_global_by_event_name
     WHERE EVENT_NAME IN ('statement/sql/commit','statement/sql/rollback')) cm,
    (SELECT MAX(CASE WHEN EVENT_NAME='statement/sql/rollback' THEN COUNT_STAR END) v
     FROM performance_schema.events_statements_summary_global_by_event_name
     WHERE EVENT_NAME IN ('statement/sql/commit','statement/sql/rollback')) rb,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_row_lock_time') lt,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_row_lock_time_avg') lta,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_row_lock_waits') lw,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_redo_log_current_lsn') cur_lsn,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_redo_log_checkpoint_lsn') ckpt_lsn;

-- ============================================================================
-- 第 3 部分: 流量与语句结构 (与历史快照差分看速率)
-- ============================================================================
SELECT '【流量与语句】累计值 (速率 = 与上次快照差分 ÷ 间隔秒数)' AS section;

SELECT
    FORMAT(br.v, 0)                                 AS `Bytes_received`,
    FORMAT(bs.v, 0)                                 AS `Bytes_sent`,
    FORMAT(cs.v + ci.v + cu.v + cd.v, 0)            AS `DML总计`,
    cs.v                                            AS `select`,
    ci.v                                            AS `insert`,
    cu.v                                            AS `update`,
    cd.v                                            AS `delete`,
    sq.v                                            AS `慢查询`,
    sfj.v                                           AS `无索引JOIN`,
    cdt.v                                           AS `磁盘临时表`,
    bdu.v                                           AS `binlog落盘事务`,
    tc.v                                            AS `累计建线程`,
    irr.v                                           AS `InnoDB读行数`
FROM
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Bytes_received') br,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Bytes_sent') bs,
    (SELECT COUNT_STAR v FROM performance_schema.events_statements_summary_global_by_event_name
     WHERE EVENT_NAME='statement/sql/select') cs,
    (SELECT COUNT_STAR v FROM performance_schema.events_statements_summary_global_by_event_name
     WHERE EVENT_NAME='statement/sql/insert') ci,
    (SELECT COUNT_STAR v FROM performance_schema.events_statements_summary_global_by_event_name
     WHERE EVENT_NAME='statement/sql/update') cu,
    (SELECT COUNT_STAR v FROM performance_schema.events_statements_summary_global_by_event_name
     WHERE EVENT_NAME='statement/sql/delete') cd,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Slow_queries') sq,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Select_full_join') sfj,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Created_tmp_disk_tables') cdt,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Binlog_cache_disk_use') bdu,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Threads_created') tc,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_rows_read') irr;

-- ============================================================================
-- 第 4 部分: Buffer Pool 水位
-- ============================================================================
SELECT '【缓冲池水位】' AS section;

SELECT
    CONCAT(ROUND(pd.v / pt.v * 100, 1), '%')        AS `数据占比`,
    CONCAT(ROUND(dirty.v / pt.v * 100, 1), '%')     AS `脏页占比`,
    CONCAT(ROUND(pf.v * 16 / 1024, 1), ' MB')       AS `空闲空间`,
    CASE WHEN pf.v = 0 AND wf.v > 0 THEN '警告:池满阻塞写入'
         WHEN pf.v = 0 THEN '注意:无空闲页'
         ELSE 'OK' END                              AS `水位判定`,
    ra.v                                            AS `预读次数`,
    rae.v                                           AS `无效预读(应不增)`
FROM
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_buffer_pool_pages_data') pd,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_buffer_pool_pages_dirty') dirty,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_buffer_pool_pages_free') pf,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_buffer_pool_pages_total') pt,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_buffer_pool_wait_free') wf,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_buffer_pool_read_ahead') ra,
    (SELECT CAST(VARIABLE_VALUE AS UNSIGNED) v FROM performance_schema.global_status
     WHERE VARIABLE_NAME='Innodb_buffer_pool_read_ahead_evicted') rae;

-- ============================================================================
-- 附: 速率采集法 (在两个时间点各执行本脚本一次, 差分后除以间隔秒数)
--     例如 60 秒前后各跑一次:
--     QPS  = (DML总计2 - DML总计1) / 60
--     出向流量 B/s = (Bytes_sent2 - Bytes_sent1) / 60
-- ============================================================================
