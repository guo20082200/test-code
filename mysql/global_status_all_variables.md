# MySQL 全局状态变量全览（SHOW GLOBAL STATUS）

> 采集时间：2026-12-04　|　版本：8.4.13（MySQL Community Server - GPL）　|　变量总数：**497**　|　本地 Docker 实例 mysql8.4

**说明**
1. 除少量瞬时值（如 pending、Threads_*、pages_dirty）外，绝大多数为**自启动以来的累计计数器**，看速率需差分
2. 加粗提示的为**告警级**变量；`核心`标记的为最常用监控项
3. 每个变量的说明都是逐变量撰写的；X Protocol、Ssl 等大组按名称逐个解码，低优先级变量标注"低优先级"

## 分组索引

| 分组 | 变量数 | 内容 | 关键告警/核心变量 |
|---|---:|---|---|
| 连接与会话 | 20 | 连接数、线程、连接错误——容量与并发压力 | `Threads_running` `Aborted_connects` |
| 流量 | 2 | 客户端收发字节（Traffic 面板数据源） | `Bytes_sent`（暴涨=大结果集事故） |
| 语句执行统计 (Com_*) | 166 | 各语句类型执行次数，共 166 种（Queries 面板选了 4 种） | `Com_select/insert/update/delete` |
| 语句与执行细节 | 30 | 慢查询、join/排序方式、handler 行操作——SQL 质量体检 | `Select_full_join` `Sort_merge_passes` `Slow_queries` |
| 临时表 | 3 | 内部临时表创建情况——内存不够就落盘 | `Created_tmp_disk_tables` |
| 表缓存与文件 | 15 | 表/文件打开计数与缓存命中 | `Opened_tables` 比值 |
| 事务与锁 | 8 | TPS、行锁等待——锁竞争核心 | `Innodb_row_lock_waits` |
| InnoDB 缓冲池 | 20 | 命中率、脏页、预读（Buffer Pool 面板） | 命中率 / `wait_free` |
| InnoDB 数据文件 I/O 与 Doublewrite | 18 | 磁盘读写与 pending（InnoDB data 面板） | `Innodb_data_pending_*`（硬告警） |
| InnoDB Redo Log | 17 | LSN/checkpoint/日志刷盘——写入路径健康度 | `log_waits` `os_log_pending_*` |
| InnoDB 行操作 | 8 | 存储引擎层实际增删改查行数 | rows_read vs 返回行数 |
| InnoDB Undo | 4 | 回滚表空间状态 | undo 数量与活跃状态 |
| 复制与 binlog | 5 | 主从复制与 binlog 缓存 | `Binlog_cache_disk_use` |
| Performance Schema | 34 | PS 内存不足的事件丢失计数 | `*_lost` 增长=内存不足 |
| SSL / TLS | 28 | 加密连接统计 | 证书有效期 |
| X Protocol (33060) | 78 | X 协议会话/字节，纯 SQL 场景全为 0 可忽略 | 无 |
| Key Cache (MyISAM) | 7 | MyISAM 缓存，8.4 全 InnoDB 下无意义 | 无（已过时） |
| 其他 | 34 | 其余低频变量 | — |


## 连接与会话

> 连接数、线程、连接错误——容量与并发压力

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Aborted_clients` | 4 | 客户端未正常关闭就断开的次数（应用未 close、超时被杀） |
| `Aborted_connects` | 3 | 连接握手失败次数（密码错、网络中断、超时）。持续增长需排查 |
| `Connection_errors_accept` | 0 | Connection_errors_accept（低优先级内部计数） |
| `Connection_errors_internal` | 0 | Connection_errors_internal（低优先级内部计数） |
| `Connection_errors_max_connections` | 0 | Connection_errors_max_connections（低优先级内部计数） |
| `Connection_errors_peer_address` | 0 | Connection_errors_peer_address（低优先级内部计数） |
| `Connection_errors_select` | 0 | Connection_errors_select（低优先级内部计数） |
| `Connection_errors_tcpwrap` | 0 | Connection_errors_tcpwrap（低优先级内部计数） |
| `Connections` | 77 | 累计连接尝试次数（成功+失败） |
| `Delayed_errors` | 0 | 延迟插入出错数（遗留，恒 0） |
| `Delayed_insert_threads` | 0 | 延迟插入线程数（MyISAM 遗留，恒 0） |
| `Delayed_writes` | 0 | 延迟插入写入行数（遗留，恒 0） |
| `Locked_connects` | 0 | 被锁加载的连接数 |
| `Max_used_connections` | 5 | 历史并发连接数峰值 |
| `Max_used_connections_time` | 2026-12-04 10:41:24 | 并发峰值出现的时间 |
| `Slow_launch_threads` | 0 | 创建耗时超过 launch_time 的线程数。增长=线程创建慢 |
| `Threads_cached` | 0 | 线程缓存中的空闲线程数 |
| `Threads_connected` | 5 | 当前打开的连接数 |
| `Threads_created` | 5 | 创建过的连接线程总数。持续增长=未用连接池/线程缓存不足 |
| `Threads_running` | 2 | 正在执行语句的线程数——并发压力核心指标 |

## 流量

> 客户端收发字节（Traffic 面板数据源）

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Bytes_received` | 43694066 | 自启动以来从客户端收到的累计字节（Traffic 面板入方向） |
| `Bytes_sent` | 279441071 | 自启动以来发给客户端的累计字节（Traffic 面板出方向） |

## 语句执行统计 (Com_*)

> 各语句类型执行次数，共 166 种（Queries 面板选了 4 种）

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Com_admin_commands` | 0 | 管理命令执行次数（ping、shutdown 等） |
| `Com_assign_to_keycache` | 0 | `ASSIGN TO KEYCACHE` 语句累计执行次数 |
| `Com_alter_db` | 0 | `ALTER DB` 语句累计执行次数 |
| `Com_alter_event` | 0 | `ALTER EVENT` 语句累计执行次数 |
| `Com_alter_function` | 0 | `ALTER FUNCTION` 语句累计执行次数 |
| `Com_alter_instance` | 0 | `ALTER INSTANCE` 语句累计执行次数 |
| `Com_alter_procedure` | 0 | `ALTER PROCEDURE` 语句累计执行次数 |
| `Com_alter_resource_group` | 0 | `ALTER RESOURCE GROUP` 语句累计执行次数 |
| `Com_alter_server` | 0 | `ALTER SERVER` 语句累计执行次数 |
| `Com_alter_table` | 0 | `ALTER TABLE` 语句累计执行次数 |
| `Com_alter_tablespace` | 0 | `ALTER TABLESPACE` 语句累计执行次数 |
| `Com_alter_user` | 0 | `ALTER USER` 语句累计执行次数 |
| `Com_alter_user_default_role` | 0 | `ALTER USER DEFAULT ROLE` 语句累计执行次数 |
| `Com_analyze` | 0 | `ANALYZE` 语句累计执行次数 |
| `Com_begin` | 0 | `BEGIN` 语句累计执行次数 |
| `Com_binlog` | 0 | `BINLOG` 语句累计执行次数 |
| `Com_call_procedure` | 0 | `CALL PROCEDURE` 语句累计执行次数 |
| `Com_change_db` | 9 | `CHANGE DB` 语句累计执行次数 |
| `Com_change_repl_filter` | 0 | `CHANGE REPL FILTER` 语句累计执行次数 |
| `Com_change_replication_source` | 0 | `CHANGE REPLICATION SOURCE` 语句累计执行次数 |
| `Com_check` | 0 | `CHECK` 语句累计执行次数 |
| `Com_checksum` | 0 | `CHECKSUM` 语句累计执行次数 |
| `Com_clone` | 0 | `CLONE` 语句累计执行次数 |
| `Com_create_db` | 3 | `CREATE DB` 语句累计执行次数 |
| `Com_create_event` | 0 | `CREATE EVENT` 语句累计执行次数 |
| `Com_create_function` | 0 | `CREATE FUNCTION` 语句累计执行次数 |
| `Com_create_index` | 0 | `CREATE INDEX` 语句累计执行次数 |
| `Com_create_procedure` | 0 | `CREATE PROCEDURE` 语句累计执行次数 |
| `Com_create_role` | 0 | `CREATE ROLE` 语句累计执行次数 |
| `Com_create_server` | 0 | `CREATE SERVER` 语句累计执行次数 |
| `Com_create_table` | 36 | `CREATE TABLE` 语句累计执行次数 |
| `Com_create_resource_group` | 0 | `CREATE RESOURCE GROUP` 语句累计执行次数 |
| `Com_create_trigger` | 0 | `CREATE TRIGGER` 语句累计执行次数 |
| `Com_create_udf` | 0 | `CREATE UDF` 语句累计执行次数 |
| `Com_create_user` | 0 | `CREATE USER` 语句累计执行次数 |
| `Com_create_view` | 0 | `CREATE VIEW` 语句累计执行次数 |
| `Com_create_spatial_reference_system` | 0 | `CREATE SPATIAL REFERENCE SYSTEM` 语句累计执行次数 |
| `Com_dealloc_sql` | 0 | `DEALLOC SQL` 语句累计执行次数 |
| `Com_delete` | 2 | `DELETE` 语句累计执行次数 |
| `Com_delete_multi` | 0 | `DELETE MULTI` 语句累计执行次数 |
| `Com_do` | 0 | `DO` 语句累计执行次数 |
| `Com_drop_db` | 0 | `DROP DB` 语句累计执行次数 |
| `Com_drop_event` | 0 | `DROP EVENT` 语句累计执行次数 |
| `Com_drop_function` | 0 | `DROP FUNCTION` 语句累计执行次数 |
| `Com_drop_index` | 0 | `DROP INDEX` 语句累计执行次数 |
| `Com_drop_procedure` | 0 | `DROP PROCEDURE` 语句累计执行次数 |
| `Com_drop_resource_group` | 0 | `DROP RESOURCE GROUP` 语句累计执行次数 |
| `Com_drop_role` | 0 | `DROP ROLE` 语句累计执行次数 |
| `Com_drop_server` | 0 | `DROP SERVER` 语句累计执行次数 |
| `Com_drop_spatial_reference_system` | 0 | `DROP SPATIAL REFERENCE SYSTEM` 语句累计执行次数 |
| `Com_drop_table` | 1 | `DROP TABLE` 语句累计执行次数 |
| `Com_drop_trigger` | 0 | `DROP TRIGGER` 语句累计执行次数 |
| `Com_drop_user` | 0 | `DROP USER` 语句累计执行次数 |
| `Com_drop_view` | 0 | `DROP VIEW` 语句累计执行次数 |
| `Com_empty_query` | 3 | `EMPTY QUERY` 语句累计执行次数 |
| `Com_execute_sql` | 0 | `EXECUTE SQL` 语句累计执行次数 |
| `Com_explain_other` | 0 | `EXPLAIN OTHER` 语句累计执行次数 |
| `Com_flush` | 1 | `FLUSH` 语句累计执行次数 |
| `Com_get_diagnostics` | 0 | `GET DIAGNOSTICS` 语句累计执行次数 |
| `Com_grant` | 0 | `GRANT` 语句累计执行次数 |
| `Com_grant_roles` | 0 | `GRANT ROLES` 语句累计执行次数 |
| `Com_ha_close` | 0 | `HA CLOSE` 语句累计执行次数 |
| `Com_ha_open` | 0 | `HA OPEN` 语句累计执行次数 |
| `Com_ha_read` | 0 | `HA READ` 语句累计执行次数 |
| `Com_help` | 0 | `HELP` 语句累计执行次数 |
| `Com_import` | 0 | `IMPORT` 语句累计执行次数 |
| `Com_insert` | 105 | `INSERT` 语句累计执行次数 |
| `Com_insert_select` | 0 | `INSERT SELECT` 语句累计执行次数 |
| `Com_install_component` | 0 | `INSTALL COMPONENT` 语句累计执行次数 |
| `Com_install_plugin` | 0 | `INSTALL PLUGIN` 语句累计执行次数 |
| `Com_kill` | 0 | `KILL` 语句累计执行次数 |
| `Com_load` | 0 | `LOAD` 语句累计执行次数 |
| `Com_lock_instance` | 0 | `LOCK INSTANCE` 语句累计执行次数 |
| `Com_lock_tables` | 0 | `LOCK TABLES` 语句累计执行次数 |
| `Com_optimize` | 0 | `OPTIMIZE` 语句累计执行次数 |
| `Com_preload_keys` | 0 | `PRELOAD KEYS` 语句累计执行次数 |
| `Com_prepare_sql` | 0 | `PREPARE SQL` 语句累计执行次数 |
| `Com_purge` | 0 | `PURGE` 语句累计执行次数 |
| `Com_purge_before_date` | 0 | `PURGE BEFORE DATE` 语句累计执行次数 |
| `Com_release_savepoint` | 0 | `RELEASE SAVEPOINT` 语句累计执行次数 |
| `Com_rename_table` | 0 | `RENAME TABLE` 语句累计执行次数 |
| `Com_rename_user` | 0 | `RENAME USER` 语句累计执行次数 |
| `Com_repair` | 0 | `REPAIR` 语句累计执行次数 |
| `Com_replace` | 0 | `REPLACE` 语句累计执行次数 |
| `Com_replace_select` | 0 | `REPLACE SELECT` 语句累计执行次数 |
| `Com_reset` | 0 | `RESET` 语句累计执行次数 |
| `Com_resignal` | 0 | `RESIGNAL` 语句累计执行次数 |
| `Com_restart` | 0 | `RESTART` 语句累计执行次数 |
| `Com_revoke` | 0 | `REVOKE` 语句累计执行次数 |
| `Com_revoke_all` | 0 | `REVOKE ALL` 语句累计执行次数 |
| `Com_revoke_roles` | 0 | `REVOKE ROLES` 语句累计执行次数 |
| `Com_rollback_to_savepoint` | 0 | `ROLLBACK TO SAVEPOINT` 语句累计执行次数 |
| `Com_savepoint` | 0 | `SAVEPOINT` 语句累计执行次数 |
| `Com_select` | 8046 | `SELECT` 语句累计执行次数 |
| `Com_set_option` | 124 | `SET OPTION` 语句累计执行次数 |
| `Com_set_password` | 0 | `SET PASSWORD` 语句累计执行次数 |
| `Com_set_resource_group` | 0 | `SET RESOURCE GROUP` 语句累计执行次数 |
| `Com_set_role` | 0 | `SET ROLE` 语句累计执行次数 |
| `Com_signal` | 0 | `SIGNAL` 语句累计执行次数 |
| `Com_show_binlog_events` | 0 | `SHOW BINLOG EVENTS` 语句累计执行次数 |
| `Com_show_binlogs` | 1 | `SHOW BINLOGS` 语句累计执行次数 |
| `Com_show_charsets` | 9 | `SHOW CHARSETS` 语句累计执行次数 |
| `Com_show_collations` | 9 | `SHOW COLLATIONS` 语句累计执行次数 |
| `Com_show_create_db` | 0 | `SHOW CREATE DB` 语句累计执行次数 |
| `Com_show_create_event` | 0 | `SHOW CREATE EVENT` 语句累计执行次数 |
| `Com_show_create_func` | 0 | `SHOW CREATE FUNC` 语句累计执行次数 |
| `Com_show_create_proc` | 0 | `SHOW CREATE PROC` 语句累计执行次数 |
| `Com_show_create_table` | 2 | `SHOW CREATE TABLE` 语句累计执行次数 |
| `Com_show_create_trigger` | 0 | `SHOW CREATE TRIGGER` 语句累计执行次数 |
| `Com_show_databases` | 11 | `SHOW DATABASES` 语句累计执行次数 |
| `Com_show_engine_logs` | 0 | `SHOW ENGINE LOGS` 语句累计执行次数 |
| `Com_show_engine_mutex` | 0 | `SHOW ENGINE MUTEX` 语句累计执行次数 |
| `Com_show_engine_status` | 4 | `SHOW ENGINE STATUS` 语句累计执行次数 |
| `Com_show_events` | 0 | `SHOW EVENTS` 语句累计执行次数 |
| `Com_show_errors` | 0 | `SHOW ERRORS` 语句累计执行次数 |
| `Com_show_fields` | 0 | `SHOW FIELDS` 语句累计执行次数 |
| `Com_show_function_code` | 0 | `SHOW FUNCTION CODE` 语句累计执行次数 |
| `Com_show_function_status` | 0 | `SHOW FUNCTION STATUS` 语句累计执行次数 |
| `Com_show_grants` | 4 | `SHOW GRANTS` 语句累计执行次数 |
| `Com_show_keys` | 1 | `SHOW KEYS` 语句累计执行次数 |
| `Com_show_binary_log_status` | 0 | `SHOW BINARY LOG STATUS` 语句累计执行次数 |
| `Com_show_open_tables` | 0 | `SHOW OPEN TABLES` 语句累计执行次数 |
| `Com_show_parse_tree` | 0 | `SHOW PARSE TREE` 语句累计执行次数 |
| `Com_show_plugins` | 9 | `SHOW PLUGINS` 语句累计执行次数 |
| `Com_show_privileges` | 4 | `SHOW PRIVILEGES` 语句累计执行次数 |
| `Com_show_procedure_code` | 0 | `SHOW PROCEDURE CODE` 语句累计执行次数 |
| `Com_show_procedure_status` | 0 | `SHOW PROCEDURE STATUS` 语句累计执行次数 |
| `Com_show_processlist` | 0 | `SHOW PROCESSLIST` 语句累计执行次数 |
| `Com_show_profile` | 0 | `SHOW PROFILE` 语句累计执行次数 |
| `Com_show_profiles` | 0 | `SHOW PROFILES` 语句累计执行次数 |
| `Com_show_relaylog_events` | 0 | `SHOW RELAYLOG EVENTS` 语句累计执行次数 |
| `Com_show_replicas` | 0 | `SHOW REPLICAS` 语句累计执行次数 |
| `Com_show_replica_status` | 0 | `SHOW REPLICA STATUS` 语句累计执行次数 |
| `Com_show_status` | 11127 | `SHOW STATUS` 语句累计执行次数 |
| `Com_show_storage_engines` | 9 | `SHOW STORAGE ENGINES` 语句累计执行次数 |
| `Com_show_table_status` | 2 | `SHOW TABLE STATUS` 语句累计执行次数 |
| `Com_show_tables` | 19 | `SHOW TABLES` 语句累计执行次数 |
| `Com_show_triggers` | 0 | `SHOW TRIGGERS` 语句累计执行次数 |
| `Com_show_variables` | 9 | `SHOW VARIABLES` 语句累计执行次数 |
| `Com_show_warnings` | 0 | `SHOW WARNINGS` 语句累计执行次数 |
| `Com_show_create_user` | 0 | `SHOW CREATE USER` 语句累计执行次数 |
| `Com_shutdown` | 0 | `SHUTDOWN` 语句累计执行次数 |
| `Com_replica_start` | 0 | `REPLICA START` 语句累计执行次数 |
| `Com_replica_stop` | 0 | `REPLICA STOP` 语句累计执行次数 |
| `Com_group_replication_start` | 0 | `GROUP REPLICATION START` 语句累计执行次数 |
| `Com_group_replication_stop` | 0 | `GROUP REPLICATION STOP` 语句累计执行次数 |
| `Com_stmt_execute` | 0 | `STMT EXECUTE` 语句累计执行次数 |
| `Com_stmt_close` | 0 | `STMT CLOSE` 语句累计执行次数 |
| `Com_stmt_fetch` | 0 | `STMT FETCH` 语句累计执行次数 |
| `Com_stmt_prepare` | 0 | `STMT PREPARE` 语句累计执行次数 |
| `Com_stmt_reset` | 0 | `STMT RESET` 语句累计执行次数 |
| `Com_stmt_send_long_data` | 0 | `STMT SEND LONG DATA` 语句累计执行次数 |
| `Com_truncate` | 0 | `TRUNCATE` 语句累计执行次数 |
| `Com_uninstall_component` | 0 | `UNINSTALL COMPONENT` 语句累计执行次数 |
| `Com_uninstall_plugin` | 0 | `UNINSTALL PLUGIN` 语句累计执行次数 |
| `Com_unlock_instance` | 0 | `UNLOCK INSTANCE` 语句累计执行次数 |
| `Com_unlock_tables` | 0 | `UNLOCK TABLES` 语句累计执行次数 |
| `Com_update` | 0 | `UPDATE` 语句累计执行次数 |
| `Com_update_multi` | 0 | `UPDATE MULTI` 语句累计执行次数 |
| `Com_xa_commit` | 0 | `XA COMMIT` 语句累计执行次数 |
| `Com_xa_end` | 0 | `XA END` 语句累计执行次数 |
| `Com_xa_prepare` | 0 | `XA PREPARE` 语句累计执行次数 |
| `Com_xa_recover` | 0 | `XA RECOVER` 语句累计执行次数 |
| `Com_xa_rollback` | 0 | `XA ROLLBACK` 语句累计执行次数 |
| `Com_xa_start` | 0 | `XA START` 语句累计执行次数 |
| `Com_stmt_reprepare` | 0 | `STMT REPREPARE` 语句累计执行次数 |

## 语句与执行细节

> 慢查询、join/排序方式、handler 行操作——SQL 质量体检

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Flush_commands` | 3 | FLUSH 命令执行次数 |
| `Handler_commit` | 4886 | 内部提交次数（含隐式提交，与 Com_commit 不同） |
| `Handler_delete` | 1008 | 在表中删除行的请求次数 |
| `Handler_discover` | 0 | NDB 集群发现表结构的次数 |
| `Handler_external_lock` | 41843 | 每次打开/锁定表的回调次数 |
| `Handler_mrr_init` | 0 | 多范围读(MRR)初始化次数 |
| `Handler_prepare` | 220 | 两阶段提交的准备次数 |
| `Handler_read_first` | 6640 | 读索引第一行的次数（全索引扫描的起点） |
| `Handler_read_key` | 241729 | 按索引定位读行的次数 |
| `Handler_read_last` | 1 | 读索引最后一行的次数（ORDER BY DESC 极值查询） |
| `Handler_read_next` | 42410051 | 按索引顺序读下一行次数 |
| `Handler_read_prev` | 0 | 按索引倒序读上一行次数 |
| `Handler_read_rnd` | 1844 | 按固定位置读行次数（排序后取行） |
| `Handler_read_rnd_next` | 32310641 | 按位置顺序读下一行的次数——值巨大=大量全表/索引扫描 |
| `Handler_rollback` | 13 | 内部回滚次数 |
| `Handler_savepoint` | 0 | 创建保存点次数 |
| `Handler_savepoint_rollback` | 0 | 回滚到保存点次数 |
| `Handler_update` | 205652 | 在表中更新行的请求次数 |
| `Handler_write` | 5586079 | 在表中插入行的请求次数 |
| `Prepared_stmt_count` | 0 | 当前已准备的语句数 |
| `Select_full_join` | 44 | 无索引的 JOIN（全表扫描 join）次数。**>0 持续增长是坏信号** |
| `Select_full_range_join` | 0 | 使用范围搜索的 join 次数 |
| `Select_range` | 643 | 使用索引范围的第一次读执行的 select 次数 |
| `Select_range_check` | 0 | 无索引时对每行做键检查的 join 次数。>0 说明 join 无索引 |
| `Select_scan` | 28654 | 全表扫描第一个表的 select 次数 |
| `Slow_queries` | 0 | 超过 long_query_time 的慢查询次数。增长需查慢日志 |
| `Sort_merge_passes` | 0 | 排序不得不做归并的次数。高=调大 sort_buffer_size |
| `Sort_range` | 0 | 范围执行的排序次数 |
| `Sort_rows` | 11049 | 排序后读取的行数 |
| `Sort_scan` | 709 | 全表扫描后执行的排序次数 |

## 临时表

> 内部临时表创建情况——内存不够就落盘

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Created_tmp_disk_tables` | 5431 | 磁盘上创建的内部临时表次数（超 tmp_table_size/temptable_max_ram 时）。增长需调优 |
| `Created_tmp_files` | 8 | 创建临时文件次数 |
| `Created_tmp_tables` | 22069 | 创建内部临时表总次数 |

## 表缓存与文件

> 表/文件打开计数与缓存命中

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Open_files` | 2 | 当前打开的文件数 |
| `Open_streams` | 0 | 当前打开的流数（主要为日志） |
| `Open_table_definitions` | 161 | 当前已缓存的表定义(.frm 等价物)数 |
| `Open_tables` | 416 | 当前打开的表数量 |
| `Opened_files` | 2 | 累计打开文件次数 |
| `Opened_table_definitions` | 201 | 累计加载表定义次数 |
| `Opened_tables` | 496 | 累计打开表次数。Opened/Open 比值高=table cache 不足 |
| `Table_locks_immediate` | 11165 | 表锁立即获得的次数 |
| `Table_locks_waited` | 0 | 表锁等待次数（InnoDB 行锁为主，此值高罕见） |
| `Table_open_cache_hits` | 20660 | 表缓存命中次数 |
| `Table_open_cache_misses` | 496 | 表缓存未命中次数 |
| `Table_open_cache_overflows` | 0 | 表缓存溢出次数 |
| `Tc_log_max_pages_used` | 0 | 表缓存：log_max_pages_used（低优先级） |
| `Tc_log_page_size` | 0 | 表缓存：log_page_size（低优先级） |
| `Tc_log_page_waits` | 0 | 表缓存：log_page_waits（低优先级） |

## 事务与锁

> TPS、行锁等待——锁竞争核心

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Com_commit` | 1 | COMMIT 次数（与 Com_rollback 之和 ÷ 时间 = TPS） |
| `Com_rollback` | 0 | ROLLBACK 次数。占比高=业务事务频繁失败 |
| `Innodb_row_lock_current_waits` | 0 | 当前正在等待行锁的数量 |
| `Innodb_row_lock_time` | 0 | 行锁累计等待时间（毫秒） |
| `Innodb_row_lock_time_avg` | 0 | 行锁平均等待时长（毫秒） |
| `Innodb_row_lock_time_max` | 0 | 行锁最长等待时长（毫秒） |
| `Innodb_row_lock_waits` | 0 | 行锁等待发生次数。**持续增长=锁竞争** |
| `Ongoing_anonymous_transaction_count` | 0 | Ongoing_anonymous_transaction_count（低优先级内部计数） |

## InnoDB 缓冲池

> 命中率、脏页、预读（Buffer Pool 面板）

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Innodb_buffer_pool_dump_status` | Dumping of buffer pool not started | 缓冲池热页清单导出状态（停机保温） |
| `Innodb_buffer_pool_load_status` | Buffer pool(s) load completed at 261204  9:44:16 | 重启后按清单预热缓冲池的状态 |
| `Innodb_buffer_pool_resize_status` | 0 | 在线调整池大小的进行中状态 |
| `Innodb_buffer_pool_resize_status_code` | 0 | 调整状态码（0=无操作） |
| `Innodb_buffer_pool_resize_status_progress` | 0 | 调整进度百分比 |
| `Innodb_buffer_pool_pages_data` | 4581 | 当前缓存的数据页数 |
| `Innodb_buffer_pool_bytes_data` | 75055104 | 数据页字节数（pages_data × 16KB） |
| `Innodb_buffer_pool_pages_dirty` | 0 | 当前脏页数（已修改未刷盘） |
| `Innodb_buffer_pool_bytes_dirty` | 0 | 脏页字节数 |
| `Innodb_buffer_pool_pages_flushed` | 20825 | 累计刷出的脏页数 |
| `Innodb_buffer_pool_pages_free` | 3611 | 空闲页数 |
| `Innodb_buffer_pool_pages_misc` | 0 | 行锁/AHI/change buffer 等内部管理页数 |
| `Innodb_buffer_pool_pages_total` | 8192 | 缓冲池总页数（×16KB = innodb_buffer_pool_size） |
| `Innodb_buffer_pool_read_ahead_rnd` | 0 | 随机预读次数（8.0+ 已废弃，恒 0） |
| `Innodb_buffer_pool_read_ahead` | 0 | 线性预读次数（预读整 extent） |
| `Innodb_buffer_pool_read_ahead_evicted` | 0 | 预读页未被使用即被挤出的次数。高=无效预读 |
| `Innodb_buffer_pool_read_requests` | 87626418 | 逻辑读总次数（命中率公式分母） |
| `Innodb_buffer_pool_reads` | 1039 | 物理读次数：未命中被迫读磁盘（命中率公式分子） |
| `Innodb_buffer_pool_wait_free` | 0 | 因池满被迫等待刷脏的次数。**>0 = 池满阻塞写入（硬告警）** |
| `Innodb_buffer_pool_write_requests` | 806158 | 缓冲池收到的写请求总次数 |

## InnoDB 数据文件 I/O 与 Doublewrite

> 磁盘读写与 pending（InnoDB data 面板）

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Innodb_data_fsyncs` | 4581 | fsync 累计次数（与 writes 之比看写入合并度） |
| `Innodb_data_pending_fsyncs` | 0 | 排队中的 fsync 数。**>0 = 落盘瓶颈（硬告警）** |
| `Innodb_data_pending_reads` | 0 | 排队中的读 I/O 数。**>0 = 读瓶颈（硬告警）** |
| `Innodb_data_pending_writes` | 0 | 排队中的写 I/O 数。**>0 = 刷脏瓶颈（硬告警）** |
| `Innodb_data_read` | 17031680 | 从数据文件读入的累计字节（DBeaver InnoDB data 曲线） |
| `Innodb_data_reads` | 1065 | 数据文件读操作次数 |
| `Innodb_data_writes` | 34230 | 数据文件写操作次数 |
| `Innodb_data_written` | 415968768 | 写出到数据文件的累计字节（含 doublewrite 放大） |
| `Innodb_dblwr_pages_written` | 4419 | 经 doublewrite 写入的页数 |
| `Innodb_dblwr_writes` | 52 | doublewrite buffer 写入次数（配合上行看每次写多少页） |
| `Innodb_page_size` | 16384 | InnoDB 页大小（默认 16384 字节=16KB） |
| `Innodb_pages_created` | 3561 | 缓冲池中新建页的次数（如插入产生的新页） |
| `Innodb_pages_read` | 1038 | 从磁盘读入缓冲池的页数 |
| `Innodb_pages_written` | 20825 | 缓冲池刷盘的页数 |
| `Innodb_sampled_pages_read` | 0 | 随机读采样（INNODB_METRICS）读取的页数 |
| `Innodb_sampled_pages_skipped` | 0 | 采样跳过的页数 |
| `Innodb_num_open_files` | 17 | InnoDB 当前打开的文件数 |
| `Innodb_truncated_status_writes` | 0 | SHOW ENGINE INNODB STATUS 截断写入次数 |

## InnoDB Redo Log

> LSN/checkpoint/日志刷盘——写入路径健康度

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Innodb_redo_log_read_only` | OFF | redo 是否只读（正常 OFF） |
| `Innodb_redo_log_uuid` | 4218962465 | redo 的唯一标识 UUID |
| `Innodb_redo_log_checkpoint_lsn` | 93801323 | 最近的 checkpoint LSN（之前日志已可丢弃） |
| `Innodb_redo_log_current_lsn` | 93801323 | 当前写入位置 LSN。current − checkpoint = checkpoint age（活跃日志量） |
| `Innodb_redo_log_flushed_to_disk_lsn` | 93801323 | 已刷到磁盘的 LSN |
| `Innodb_redo_log_logical_size` | 512 | redo 逻辑大小（未 checkpoint 的活跃部分） |
| `Innodb_redo_log_physical_size` | 68812800 | redo 物理文件占用大小 |
| `Innodb_redo_log_capacity_resized` | 104857600 | 最近完成的 redo 容量调整值 |
| `Innodb_redo_log_resize_status` | OK | redo 在线扩缩容的状态 |
| `Innodb_log_waits` | 0 | 日志缓冲太小被迫等待刷盘的次数。增长=调大 innodb_log_buffer_size |
| `Innodb_log_write_requests` | 521206 | 写入 redo 缓冲的请求次数 |
| `Innodb_log_writes` | 13116 | redo 刷到磁盘的次数 |
| `Innodb_os_log_fsyncs` | 4300 | redo 的 fsync 次数 |
| `Innodb_os_log_pending_fsyncs` | 0 | redo 排队中的 fsync 数。**>0 = 日志盘瓶颈** |
| `Innodb_os_log_pending_writes` | 0 | redo 排队中的写数 |
| `Innodb_os_log_written` | 66622976 | 写入 redo 的累计字节 |
| `Innodb_redo_log_enabled` | ON | redo log 是否启用（8.4 支持 disable_redo，仅只读场景） |

## InnoDB 行操作

> 存储引擎层实际增删改查行数

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Innodb_rows_deleted` | 1000 | InnoDB 删除的行数 |
| `Innodb_rows_inserted` | 122974 | InnoDB 插入的行数 |
| `Innodb_rows_read` | 63676954 | InnoDB 层读取的行数（含索引扫描触及的所有行，远大于返回行数） |
| `Innodb_rows_updated` | 0 | InnoDB 更新的行数 |
| `Innodb_system_rows_deleted` | 8 | 系统表删除行数 |
| `Innodb_system_rows_inserted` | 77 | 系统表插入行数 |
| `Innodb_system_rows_read` | 18108 | 系统表（数据字典等）读取的行数 |
| `Innodb_system_rows_updated` | 389 | 系统表更新行数 |

## InnoDB Undo

> 回滚表空间状态

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Innodb_undo_tablespaces_total` | 2 | undo 表空间总数 |
| `Innodb_undo_tablespaces_implicit` | 2 | 隐式（系统）undo 表空间数 |
| `Innodb_undo_tablespaces_explicit` | 0 | 显式创建的 undo 表空间数 |
| `Innodb_undo_tablespaces_active` | 2 | 活跃的 undo 表空间数 |

## 复制与 binlog

> 主从复制与 binlog 缓存

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Binlog_cache_disk_use` | 106 | binlog 相关：cache_disk_use（低优先级） |
| `Binlog_cache_use` | 108 | binlog 相关：cache_use（低优先级） |
| `Binlog_stmt_cache_disk_use` | 0 | binlog 相关：stmt_cache_disk_use（低优先级） |
| `Binlog_stmt_cache_use` | 2 | binlog 相关：stmt_cache_use（低优先级） |
| `Slave_open_temp_tables` | 0 | 从库打开的临时表数 |

## Performance Schema

> PS 内存不足的事件丢失计数

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Performance_schema_accounts_lost` | 0 | 内存不足导致丢失的 accounts 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_cond_classes_lost` | 0 | 内存不足导致丢失的 cond classes 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_cond_instances_lost` | 0 | 内存不足导致丢失的 cond instances 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_digest_lost` | 0 | 内存不足导致丢失的 digest 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_file_classes_lost` | 0 | 内存不足导致丢失的 file classes 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_file_handles_lost` | 0 | 内存不足导致丢失的 file handles 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_file_instances_lost` | 0 | 内存不足导致丢失的 file instances 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_hosts_lost` | 0 | 内存不足导致丢失的 hosts 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_index_stat_lost` | 0 | 内存不足导致丢失的 index stat 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_locker_lost` | 0 | 内存不足导致丢失的 locker 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_logger_lost` | 0 | 内存不足导致丢失的 logger 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_memory_classes_lost` | 0 | 内存不足导致丢失的 memory classes 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_metadata_lock_lost` | 0 | 内存不足导致丢失的 metadata lock 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_meter_lost` | 0 | 内存不足导致丢失的 meter 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_metric_lost` | 0 | 内存不足导致丢失的 metric 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_mutex_classes_lost` | 0 | 内存不足导致丢失的 mutex classes 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_mutex_instances_lost` | 0 | 内存不足导致丢失的 mutex instances 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_nested_statement_lost` | 0 | 内存不足导致丢失的 nested statement 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_prepared_statements_lost` | 0 | 内存不足导致丢失的 prepared statements 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_program_lost` | 0 | 内存不足导致丢失的 program 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_rwlock_classes_lost` | 0 | 内存不足导致丢失的 rwlock classes 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_rwlock_instances_lost` | 0 | 内存不足导致丢失的 rwlock instances 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_session_connect_attrs_longest_seen` | 130 | Performance Schema session connect attrs longest seen 相关计数 |
| `Performance_schema_session_connect_attrs_lost` | 0 | 内存不足导致丢失的 session connect attrs 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_socket_classes_lost` | 0 | 内存不足导致丢失的 socket classes 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_socket_instances_lost` | 0 | 内存不足导致丢失的 socket instances 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_stage_classes_lost` | 0 | 内存不足导致丢失的 stage classes 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_statement_classes_lost` | 0 | 内存不足导致丢失的 statement classes 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_table_handles_lost` | 0 | 内存不足导致丢失的 table handles 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_table_instances_lost` | 0 | 内存不足导致丢失的 table instances 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_table_lock_stat_lost` | 0 | 内存不足导致丢失的 table lock stat 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_thread_classes_lost` | 0 | 内存不足导致丢失的 thread classes 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_thread_instances_lost` | 0 | 内存不足导致丢失的 thread instances 相关统计事件数（增长=调大 performance_schema 内存） |
| `Performance_schema_users_lost` | 0 | 内存不足导致丢失的 users 相关统计事件数（增长=调大 performance_schema 内存） |

## SSL / TLS

> 加密连接统计

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Rsa_public_key` | -----BEGIN PUBLIC KEY-----
MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAzDNnR4efcWWmb/LzIDjQ
VeKu+UajNpEzXX4Ip7eZI7TOt2z7r1KLz88AxwSHrbuJNMbmxoeBhogpXzEiu70n
jEp146ddMQOVYjNLKkh+ImNmxe46faJtykQw5V5iZfRcsmujOL/fm9Seta4g3ml2
yOGvB7X3gykwA16DKYKxV9S0JuS79RD3Z4W1aObTEtfMymDbE1UAjZyHJjqEMoBu
mPY63dvsWxNh3B0Z4japOb0iAp2dGcEl8mXBDO13gW3DmWEnGD8ocp4UvKh8wHvf
7WarLVrLSHrEWcM9KDZwzS2PSrdmwsURJkqOzABzPwwFcXnPNW1vyxcFURAAKE6K
EwIDAQAB
-----END PUBLIC KEY-----
 | RSA 公钥（caching_sha2_password 明文通道密钥交换用） |
| `Ssl_accept_renegotiates` | 0 | 服务端 TLS 重新协商次数 |
| `Ssl_accepts` | 35 | 服务端接受的 TLS 握手次数 |
| `Ssl_callback_cache_hits` | 0 | 会话缓存回调命中次数 |
| `Ssl_cipher` | TLS_AES_256_GCM_SHA384 | 当前连接使用的加密套件 |
| `Ssl_cipher_list` | TLS_AES_128_GCM_SHA256:TLS_AES_256_GCM_SHA384:TLS_CHACHA20_POLY1305_SHA256:TLS_AES_128_CCM_SHA256:ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES128-GCM-SHA256:ECDHE-RSA-AES256-GCM-SHA384:ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305:ECDHE-ECDSA-AES256-CCM:ECDHE-ECDSA-AES128-CCM:DHE-RSA-AES128-GCM-SHA256:DHE-RSA-AES256-GCM-SHA384:DHE-RSA-AES256-CCM:DHE-RSA-AES128-CCM:DHE-RSA-CHACHA20-POLY1305 | 支持的加密套件列表 |
| `Ssl_client_connects` | 0 | 作为客户端发起的 TLS 连接数 |
| `Ssl_connect_renegotiates` | 0 | 客户端 TLS 重新协商次数 |
| `Ssl_ctx_verify_depth` | 18446744073709551615 | 证书链最大校验深度 |
| `Ssl_ctx_verify_mode` | 5 | 证书校验模式 |
| `Ssl_default_timeout` | 7200 | TLS 默认超时秒数 |
| `Ssl_finished_accepts` | 35 | 已完成的服务端 TLS 握手次数 |
| `Ssl_finished_connects` | 0 | 已完成的客户端 TLS 连接次数 |
| `Ssl_server_not_after` | Dec  1 01:44:10 2036 GMT | 服务器证书有效期至 |
| `Ssl_server_not_before` | Dec  4 01:44:10 2026 GMT | 服务器证书生效起始 |
| `Ssl_session_cache_hits` | 0 | TLS 会话缓存命中次数 |
| `Ssl_session_cache_misses` | 0 | TLS 会话缓存未命中次数 |
| `Ssl_session_cache_mode` | SERVER | 会话缓存模式 |
| `Ssl_session_cache_overflows` | 0 | 会话缓存溢出次数 |
| `Ssl_session_cache_size` | 128 | 会话缓存容量 |
| `Ssl_session_cache_timeout` | 300 | Ssl_session_cache_timeout（低优先级内部计数） |
| `Ssl_session_cache_timeouts` | 0 | 会话缓存超时次数 |
| `Ssl_sessions_reused` | 0 | 复用的 TLS 会话数 |
| `Ssl_used_session_cache_entries` | 0 | 在用的缓存条目数 |
| `Ssl_verify_depth` | 18446744073709551615 | 校验深度 |
| `Ssl_verify_mode` | 5 | 校验模式 |
| `Ssl_version` | TLSv1.3 | 当前连接的 TLS 协议版本 |
| `Tls_library_version` | OpenSSL 3.5.9 29 Sep 2026 | Tls_library_version（低优先级内部计数） |

## X Protocol (33060)

> X 协议会话/字节，纯 SQL 场景全为 0 可忽略

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Mysqlx_aborted_clients` | 0 | X Protocol 统计：aborted_clients |
| `Mysqlx_address` | :: | X Protocol 统计：address |
| `Mysqlx_bytes_received` | 0 | X协议收到的字节 |
| `Mysqlx_bytes_received_compressed_payload` | 0 | 收到的压缩负载字节 |
| `Mysqlx_bytes_received_uncompressed_frame` | 0 | 收到的未压缩帧字节 |
| `Mysqlx_bytes_sent` | 0 | X协议发送给客户端的字节 |
| `Mysqlx_bytes_sent_compressed_payload` | 0 | 发送的压缩负载字节 |
| `Mysqlx_bytes_sent_uncompressed_frame` | 0 | X协议发送给客户端的字节 |
| `Mysqlx_compression_algorithm` | 0 | X Protocol 统计：compression_algorithm |
| `Mysqlx_compression_level` | 0 | X Protocol 统计：compression_level |
| `Mysqlx_connection_accept_errors` | 0 | X Protocol 统计：connection_accept_errors |
| `Mysqlx_connection_errors` | 0 | X Protocol 统计：connection_errors |
| `Mysqlx_connections_accepted` | 0 | X协议：已接受的连接数 |
| `Mysqlx_connections_closed` | 0 | X协议：已关闭的连接数 |
| `Mysqlx_connections_rejected` | 0 | X协议：被拒绝的连接数 |
| `Mysqlx_crud_create_view` | 0 | X Protocol 统计：crud_create_view |
| `Mysqlx_crud_delete` | 0 | X Protocol 统计：crud_delete |
| `Mysqlx_crud_drop_view` | 0 | X Protocol 统计：crud_drop_view |
| `Mysqlx_crud_find` | 0 | X Protocol 统计：crud_find |
| `Mysqlx_crud_insert` | 0 | X Protocol 统计：crud_insert |
| `Mysqlx_crud_modify_view` | 0 | X Protocol 统计：crud_modify_view |
| `Mysqlx_crud_update` | 0 | X Protocol 统计：crud_update |
| `Mysqlx_cursor_close` | 0 | X Protocol 统计：cursor_close |
| `Mysqlx_cursor_fetch` | 0 | X Protocol 统计：cursor_fetch |
| `Mysqlx_cursor_open` | 0 | X Protocol 统计：cursor_open |
| `Mysqlx_errors_sent` | 0 | X协议错误次数 |
| `Mysqlx_errors_unknown_message_type` | 0 | X协议错误次数 |
| `Mysqlx_expect_close` | 0 | X协议 Expect 块关闭数 |
| `Mysqlx_expect_open` | 0 | X协议 Expect 块打开数 |
| `Mysqlx_init_error` | 0 | X Protocol 统计：init_error |
| `Mysqlx_messages_sent` | 0 | X Protocol 统计：messages_sent |
| `Mysqlx_notice_global_sent` | 0 | X Protocol 统计：notice_global_sent |
| `Mysqlx_notice_other_sent` | 0 | X Protocol 统计：notice_other_sent |
| `Mysqlx_notice_warning_sent` | 0 | X Protocol 统计：notice_warning_sent |
| `Mysqlx_notified_by_group_replication` | 0 | X Protocol 统计：notified_by_group_replication |
| `Mysqlx_port` | 33060 | X协议监听端口 |
| `Mysqlx_prep_deallocate` | 0 | X Protocol 统计：prep_deallocate |
| `Mysqlx_prep_execute` | 0 | X Protocol 统计：prep_execute |
| `Mysqlx_prep_prepare` | 0 | X Protocol 统计：prep_prepare |
| `Mysqlx_rows_sent` | 0 | X Protocol 统计：rows_sent |
| `Mysqlx_sessions` | 0 | X Protocol 统计：sessions |
| `Mysqlx_sessions_accepted` | 0 | X Protocol 统计：sessions_accepted |
| `Mysqlx_sessions_closed` | 0 | X Protocol 统计：sessions_closed |
| `Mysqlx_sessions_fatal_error` | 0 | X Protocol 统计：sessions_fatal_error |
| `Mysqlx_sessions_killed` | 0 | X Protocol 统计：sessions_killed |
| `Mysqlx_sessions_rejected` | 0 | X Protocol 统计：sessions_rejected |
| `Mysqlx_socket` | /var/run/mysqld/mysqlx.sock | X Protocol 统计：socket |
| `Mysqlx_ssl_accepts` | 0 | X Protocol 统计：ssl_accepts |
| `Mysqlx_ssl_active` | 0 | X协议活跃 SSL 连接数 |
| `Mysqlx_ssl_cipher` | 0 | X Protocol 统计：ssl_cipher |
| `Mysqlx_ssl_cipher_list` | 0 | X Protocol 统计：ssl_cipher_list |
| `Mysqlx_ssl_ctx_verify_depth` | 18446744073709551615 | X Protocol 统计：ssl_ctx_verify_depth |
| `Mysqlx_ssl_ctx_verify_mode` | 5 | X Protocol 统计：ssl_ctx_verify_mode |
| `Mysqlx_ssl_finished_accepts` | 0 | X Protocol 统计：ssl_finished_accepts |
| `Mysqlx_ssl_server_not_after` | Dec  1 01:44:10 2036 GMT | X Protocol 统计：ssl_server_not_after |
| `Mysqlx_ssl_server_not_before` | Dec  4 01:44:10 2026 GMT | X Protocol 统计：ssl_server_not_before |
| `Mysqlx_ssl_verify_depth` | 0 | X Protocol 统计：ssl_verify_depth |
| `Mysqlx_ssl_verify_mode` | 0 | X Protocol 统计：ssl_verify_mode |
| `Mysqlx_ssl_version` | 0 | X Protocol 统计：ssl_version |
| `Mysqlx_stmt_create_collection` | 0 | X Protocol 统计：stmt_create_collection |
| `Mysqlx_stmt_create_collection_index` | 0 | X Protocol 统计：stmt_create_collection_index |
| `Mysqlx_stmt_disable_notices` | 0 | X Protocol 统计：stmt_disable_notices |
| `Mysqlx_stmt_drop_collection` | 0 | X Protocol 统计：stmt_drop_collection |
| `Mysqlx_stmt_drop_collection_index` | 0 | X Protocol 统计：stmt_drop_collection_index |
| `Mysqlx_stmt_enable_notices` | 0 | X Protocol 统计：stmt_enable_notices |
| `Mysqlx_stmt_ensure_collection` | 0 | X Protocol 统计：stmt_ensure_collection |
| `Mysqlx_stmt_execute_mysqlx` | 0 | X Protocol 统计：stmt_execute_mysqlx |
| `Mysqlx_stmt_execute_sql` | 0 | X协议执行的 SQL 语句数 |
| `Mysqlx_stmt_execute_xplugin` | 0 | X协议原生命令执行数 |
| `Mysqlx_stmt_get_collection_options` | 0 | X Protocol 统计：stmt_get_collection_options |
| `Mysqlx_stmt_kill_client` | 0 | X Protocol 统计：stmt_kill_client |
| `Mysqlx_stmt_list_clients` | 0 | X Protocol 统计：stmt_list_clients |
| `Mysqlx_stmt_list_notices` | 0 | X Protocol 统计：stmt_list_notices |
| `Mysqlx_stmt_list_objects` | 0 | X Protocol 统计：stmt_list_objects |
| `Mysqlx_stmt_modify_collection_options` | 0 | X Protocol 统计：stmt_modify_collection_options |
| `Mysqlx_stmt_ping` | 0 | X Protocol 统计：stmt_ping |
| `Mysqlx_worker_threads` | 2 | X协议工作线程相关 |
| `Mysqlx_worker_threads_active` | 0 | X协议工作线程相关 |

## Key Cache (MyISAM)

> MyISAM 缓存，8.4 全 InnoDB 下无意义

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Key_blocks_not_flushed` | 0 | MyISAM 键缓存中未刷盘的块数 |
| `Key_blocks_unused` | 6698 | MyISAM 键缓存未使用块数 |
| `Key_blocks_used` | 0 | 历史同时使用的最大块数 |
| `Key_read_requests` | 0 | MyISAM 键缓存逻辑读请求（Key Efficiency 面板分母） |
| `Key_reads` | 0 | MyISAM 键缓存未命中读磁盘次数（8.4 全 InnoDB 下≈0，面板无意义） |
| `Key_write_requests` | 0 | MyISAM 键缓存写请求次数 |
| `Key_writes` | 0 | MyISAM 键缓存落盘写次数 |

## 其他

> 其余低频变量

| 变量 | 当前值 | 说明 |
|---|---:|---|
| `Acl_cache_items_count` | 0 | Acl_cache_items_count（低优先级内部计数） |
| `Caching_sha2_password_rsa_public_key` | -----BEGIN PUBLIC KEY-----
MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAzDNnR4efcWWmb/LzIDjQ
VeKu+UajNpEzXX4Ip7eZI7TOt2z7r1KLz88AxwSHrbuJNMbmxoeBhogpXzEiu70n
jEp146ddMQOVYjNLKkh+ImNmxe46faJtykQw5V5iZfRcsmujOL/fm9Seta4g3ml2
yOGvB7X3gykwA16DKYKxV9S0JuS79RD3Z4W1aObTEtfMymDbE1UAjZyHJjqEMoBu
mPY63dvsWxNh3B0Z4japOb0iAp2dGcEl8mXBDO13gW3DmWEnGD8ocp4UvKh8wHvf
7WarLVrLSHrEWcM9KDZwzS2PSrdmwsURJkqOzABzPwwFcXnPNW1vyxcFURAAKE6K
EwIDAQAB
-----END PUBLIC KEY-----
 | Caching_sha2_password_rsa_public_key（低优先级内部计数） |
| `Current_tls_ca` | ca.pem | Current_tls_ca（低优先级内部计数） |
| `Current_tls_capath` | 0 | Current_tls_capath（低优先级内部计数） |
| `Current_tls_cert` | server-cert.pem | Current_tls_cert（低优先级内部计数） |
| `Current_tls_cipher` | 0 | Current_tls_cipher（低优先级内部计数） |
| `Current_tls_ciphersuites` | 0 | Current_tls_ciphersuites（低优先级内部计数） |
| `Current_tls_crl` | 0 | Current_tls_crl（低优先级内部计数） |
| `Current_tls_crlpath` | 0 | Current_tls_crlpath（低优先级内部计数） |
| `Current_tls_key` | server-key.pem | Current_tls_key（低优先级内部计数） |
| `Current_tls_version` | TLSv1.2,TLSv1.3 | Current_tls_version（低优先级内部计数） |
| `Deprecated_use_fk_on_non_standard_key_count` | 0 | Deprecated_use_fk_on_non_standard_key_count（低优先级内部计数） |
| `Deprecated_use_fk_on_non_standard_key_last_timestamp` | 0 | Deprecated_use_fk_on_non_standard_key_last_timestamp（低优先级内部计数） |
| `Deprecated_use_i_s_processlist_count` | 5422 | Deprecated_use_i_s_processlist_count（低优先级内部计数） |
| `Deprecated_use_i_s_processlist_last_timestamp` | 1796361399850693 | Deprecated_use_i_s_processlist_last_timestamp（低优先级内部计数） |
| `Error_log_buffered_bytes` | 1304 | Error_log_buffered_bytes（低优先级内部计数） |
| `Error_log_buffered_events` | 10 | Error_log_buffered_events（低优先级内部计数） |
| `Error_log_expired_events` | 0 | Error_log_expired_events（低优先级内部计数） |
| `Error_log_latest_write` | 1796348656965881 | Error_log_latest_write（低优先级内部计数） |
| `Global_connection_memory` | 0 | Global_connection_memory（低优先级内部计数） |
| `Max_execution_time_exceeded` | 0 | Max_execution_time_exceeded（低优先级内部计数） |
| `Max_execution_time_set` | 0 | Max_execution_time_set（低优先级内部计数） |
| `Max_execution_time_set_failed` | 0 | Max_execution_time_set_failed（低优先级内部计数） |
| `Not_flushed_delayed_rows` | 0 | 待写入的延迟行数（遗留） |
| `Queries` | 19584 | 所有语句执行总数（含存储过程内部、prepared statement） |
| `Questions` | 19583 | 客户端发来的语句总数（不含存储过程内部） |
| `Replica_open_temp_tables` | 0 | Replica_open_temp_tables（低优先级内部计数） |
| `Resource_group_supported` | ON | Resource_group_supported（低优先级内部计数） |
| `Secondary_engine_execution_count` | 0 | Secondary_engine_execution_count（低优先级内部计数） |
| `Telemetry_logs_supported` | ON | Telemetry_logs_supported（低优先级内部计数） |
| `Telemetry_metrics_supported` | ON | Telemetry_metrics_supported（低优先级内部计数） |
| `Telemetry_traces_supported` | ON | Telemetry_traces_supported（低优先级内部计数） |
| `Uptime` | 15079 | 服务器已运行秒数（所有平均速率的分母） |
| `Uptime_since_flush_status` | 15079 | 最近一次 FLUSH STATUS 以来的秒数 |


## 各分组重点关注指标

497 个变量中日常真正需要关注约 25 个，按分组列出（附健康标准）：

### 硬告警类（正常恒为 0，> 0 立即处理）

| 变量 | 异常含义 |
|---|---|
| `Innodb_data_pending_reads/writes/fsyncs` | 数据文件 I/O 积压 = 磁盘瓶颈 |
| `Innodb_os_log_pending_fsyncs` | redo 日志盘积压 |
| `Innodb_buffer_pool_wait_free` | Buffer Pool 满，阻塞写入 |
| `Performance_schema_*_lost`（任一） | PS 内存不足，监控数据在丢 |

### 阈值监控类

| 变量/指标 | 健康标准 |
|---|---|
| Buffer Pool 命中率 = 1 − `buffer_pool_reads`/`read_requests` | ≥ 99% |
| `Threads_running` | 长期 < CPU 核数 × 2，暴涨 = 锁等待/慢 SQL |
| `Threads_connected` | < max_connections × 80% |
| rollback 率 = `Com_rollback`/(commit+rollback) | < 5% |
| `Innodb_row_lock_time_avg` | < 10ms 量级；`row_lock_waits` 不持续增长 |
| checkpoint age = `redo_log_current_lsn` − `checkpoint_lsn` | 远小于 redo 容量 |
| `Slow_queries` | 趋势不增长，配合慢日志 |
| `Select_full_join` | 不增长（增长 = 无索引 JOIN 上线） |

### 趋势监控类

| 变量 | 信号 |
|---|---|
| `Bytes_sent` | 暴涨 = 大结果集事故（最常见线上信号） |
| `Bytes_received` | 暴涨 = 批量灌数/上游重试风暴 |
| `Com_select/insert/update/delete` | QPS 结构与读写比 |
| `Created_tmp_disk_tables` | 增长 = 内存临时表不够用 |
| `Innodb_rows_read` | 与返回行数比过大 = 索引选择性差 |
| `pages_dirty` / `pages_free` | 脏页水位 / 池剩余空间 |
| `Binlog_cache_disk_use` | 增长 = 大事务 binlog 落盘，调 binlog_cache_size |
| `Threads_created` | 增速 ≠ 0 = 未用连接池 |

### 整组忽略

Mysqlx_*（78 个，纯 SQL 场景全 0）、Key_*（MyISAM 遗留）、Ssl_*（除证书有效期 `Ssl_server_not_after`）、其余 160+ 种 Com_*、"其他"组 34 个。

## 一键监控脚本

配套的 SQL 脚本：[monitor_key_status.sql](monitor_key_status.sql)，覆盖上述全部 25 个核心指标，含阈值判定，可直接 `source` 执行。

## 语句计数指标的实际意义与局限（Com_* 为什么是弱指标）

### 计数指标里其实分两种，价值完全不同

| 类型 | 例子 | 价值 |
|---|---|---|
| **"干了多少活"型**（纯吞吐量） | `Com_select`、`Bytes_sent`、`Innodb_rows_read` | 只是负载规模的刻度，**本身无好坏**，只有变化才有信息量 |
| **"出了多少事"型**（事件计数） | `Aborted_connects`、`Select_full_join`、`Sort_merge_passes`、`Created_tmp_disk_tables`、`Innodb_row_lock_waits`、`Slow_queries` | **次数本身就是诊断结论**——正常应为 0 或不增长，一增长就指向明确问题 |

第二类是 166 个 Com_* 和相关计数里真正值钱的部分：`Select_full_join` 增长 = 无索引 JOIN 上线，`Created_tmp_disk_tables` 增长 = 内存临时表不够，无需任何差分就能直接报警。第一类（包括 Queries 面板选的 4 个 Com_）则只是"温度计"。

### 为什么"统计了查询次数"意义仍然不大

`Com_select` 这类纯计数是**最弱的监控维度**，原因有四：

1. **次数 ≠ 成本**。100 万次主键点查和 10 次千万行全表扫描，在 Com_select 里都只是"+1"——次数完全反映不了真实负载。决定数据库压力的是扫描行数、返回行数和执行时间，不是语句条数
2. **没有质量维度**。Com_* 不含延迟、不含 rows_examined、不含错误——看不出快慢，看不出哪条慢
3. **只能触发疑问，不能回答疑问**。QPS 曲线突增后，你仍然要去别处查"是谁干的"——Com_* 连语句文本都没有
4. **覆盖不全且有噪音**。不含 prepared statement 内部执行（那要算 `Queries`），又混入 DBeaver 轮询这类监控自身的流量（本机 8000+ 次 Com_select 大半是面板自己刷出来的）

所以 Com_* 的正确用法只有一个：**看趋势和突变**。读写比稳定在某个值，突然变了 → 有新业务上线或出问题了；绝对值本身没有参考意义。

### 更强的替代：digest 摘要统计（次数 + 时间 + 行数）

同一份"按语句类型统计"的需求，performance_schema 的 digest 统计每个维度都更强——按 **SQL 模板**（参数归一化后）聚合，同时给出次数、总耗时、扫描行数、返回行数：

```sql
-- TOP 慢 SQL 模板：按总耗时排序
SELECT
    DIGEST_TEXT                                    AS 语句模板,
    COUNT_STAR                                     AS 次数,
    ROUND(SUM_TIMER_WAIT/1e12, 2)                  AS 总耗时s,
    ROUND(AVG_TIMER_WAIT/1e9, 2)                   AS 平均延迟ms,
    SUM_ROWS_EXAMINED                              AS 扫描行数,
    SUM_ROWS_SENT                                  AS 返回行数,
    ROUND(SUM_ROWS_EXAMINED / NULLIF(COUNT_STAR,0)) AS 平均扫描行
FROM performance_schema.events_statements_summary_by_digest
ORDER BY SUM_TIMER_WAIT DESC
LIMIT 10;
```

| 对比维度 | Com_*（SHOW GLOBAL STATUS） | events_statements_summary_by_digest |
|---|---|---|
| 粒度 | 按语句类型（166 种） | 按 SQL 模板（能看到具体是哪条 SQL） |
| 次数 | ✅ | ✅ |
| 延迟 | ❌ | ✅ 平均/最大/P99 可算 |
| 扫描行数 | ❌ | ✅ |
| 定位问题 | 只能发现"有变化" | 直接给出元凶语句 |

一个关键派生指标：**扫描/返回比 = SUM_ROWS_EXAMINED / SUM_ROWS_SENT**，比值越大说明索引选择性越差，这是 Com_* 永远给不出的信息。

一句话总结：**Com_* 是体温计——只能告诉你"发烧了"，digest 才是体检报告——直接告诉你是哪个器官、什么问题。** 日常监控里 Com_* 计数保留用于趋势告警即可，性能分析一律走 digest / 慢日志。

## 重启后的变量归零与保留

**原则：`SHOW GLOBAL STATUS` 的变量几乎全部存在内存里，重启即归零。** 只有少数从磁盘状态/配置推导的变量会"保留"或重新加载。

### 归零变量（绝大多数，包括全部累计计数器）

| 分组 | 归零变量 |
|---|---|
| 运行时间 | `Uptime`、`Uptime_since_flush_status` → **变 0，重新计时** |
| 流量 | `Bytes_received`、`Bytes_sent` |
| 语句 | 全部 166 个 `Com_*`、`Queries`、`Questions`、`Slow_queries`、`Select_full_join`、`Sort_*`、`Handler_*` |
| 连接 | `Connections`、`Aborted_*`、`Connection_errors_*`、`Threads_created` |
| **`Max_used_connections`** | **历史峰值清零**——容量规划数据丢失，重启前记得记录 |
| InnoDB 计数器 | `Innodb_data_*`、`buffer_pool_read_requests/reads`、`pages_flushed`、`row_lock_*`、`rows_*`、`log_waits`、`dblwr_*` |
| binlog/复制 | `Binlog_cache_disk_use` 等 |
| Performance Schema | 全部 `*_lost` 及事件统计 |

比率类指标（命中率、回滚率、锁均值）**语义不受影响**——分子分母同时归零，从新数据重新累积。

### 重启后"保留"或"恢复"的少数

| 变量 | 为什么保留 |
|---|---|
| `Innodb_redo_log_current_lsn / checkpoint_lsn / flushed_to_disk_lsn` | **从磁盘 redo log 恢复**，LSN 继续推进不回退 |
| `Innodb_redo_log_uuid`、`Innodb_redo_log_enabled` | redo 文件头/配置 |
| `Innodb_page_size` | 配置值，非计数器 |
| `Innodb_buffer_pool_load_status` | 启动时从 `ib_buffer_pool` **恢复热页清单**——唯一"性能不归零"的机制：计数器归零但池子被快速预热回重启前的热数据页 |
| `Innodb_undo_tablespaces_*` | undo 表空间的磁盘状态 |
| `Max_connections`、`Innodb_buffer_pool_pages_total` | 配置值（`@@max_connections` 等） |
| `Current_tls_*`、`Rsa_public_key`、`Mysqlx_port/socket` | 证书/配置 |

### 对监控的实践影响

1. **监控图表会出现"假跳变"**：counter 归零后，差分监控（DBeaver/Prometheus 的 `rate()`）会画出巨大负值或异常尖峰——判断趋势前先看 `Uptime` 是否很小
2. **跨重启数据监控端要自己持久化**：`Max_used_connections`、月度流量等长期数据不能依赖服务器累计值（Prometheus 等持久化采样天然解决）
3. **重启刚发生的判断**：`Uptime < 300` 秒时所有速率/增长率指标无参考意义，等预热期过了再评估
4. **`FLUSH STATUS` 同样会清零计数器**（`Uptime_since_flush_status` 重新计时）——看到数据突然归零先排查这个

一句话：**除了 redo LSN、undo 状态和 buffer pool 热页清单这三样"磁盘派生"的东西，变量基本都会在重启那一刻归零重新开始。**

## 重点变量速查

```text
容量/并发:  Threads_connected / Threads_running / Max_used_connections
流量:       Bytes_received / Bytes_sent
语句:       Com_select+insert+update+delete = QPS 主力 / Slow_queries / Select_full_join
事务:       Com_commit+Com_rollback = TPS / Innodb_row_lock_waits / row_lock_time_avg
缓存:       命中率 = 1 - Innodb_buffer_pool_reads / read_requests
磁盘:       Innodb_data_pending_* / Innodb_os_log_pending_fsyncs / buffer_pool_wait_free
日志:       current_lsn - checkpoint_lsn = checkpoint age
基准:       Uptime（所有平均速率的分母）
```
