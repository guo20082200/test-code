# PostgreSQL 性能优化和监控面试题（含答案）

> 索引原理与 EXPLAIN 细节见《01-PostgreSQL索引知识点合集》；shared_buffers / WAL / checkpoint 的参数背景见《02-PostgreSQL存储引擎》《03-PostgreSQL的日志体系》；分区与分布式架构调整见《06-PostgreSQL分库分表》。
> 本文以 PG 15/16 为准，版本差异单独标注。

## 目录

1. Q1. 性能优化方法论
2. Q2. 参数调优清单
3. Q3. 监控体系
4. Q4. 磁盘与容量规划
5. Q5. 场景题三连
6. Q6. 数据目录与系统文件
7. Q7. 存储 IO 与缓存命中指标
8. Q8. 监控面板与连接视图实操
9. Q9. 流量与结果集体量指标
10. Q10. 锁与阻塞类故障排查
11. Q11. OOM、崩溃恢复慢与 XID 回卷
12. Q12. 误删恢复与一页速查

## 问题索引

| 编号 | 问题 | 关键词 |
|---|---|---|
| [Q1](#q1-性能优化方法论) | 一条 SQL 从慢到快的完整优化流程？批量操作怎么优化？ | pg_stat_statements、auto_explain、EXPLAIN BUFFERS、COPY、分批 UPDATE |
| [Q2](#q2-参数调优清单) | 核心参数怎么调？为什么 work_mem 比 MySQL 的 sort_buffer 更危险？ | shared_buffers、work_mem 乘法、effective_cache_size、autovacuum |
| [Q3](#q3-监控体系) | 哪些指标必须监控告警？pg_stat_* 视图怎么用？ | pg_stat_activity、pg_stat_database、pg_stat_user_tables、exporter |
| [Q4](#q4-磁盘与容量规划) | 磁盘选型对 PG 的影响？WAL/脏页/临时文件的 IO 模式差异？空间告警怎么处理？ | IOPS、pg_wal、复制槽、表膨胀、临时文件 |
| [Q5](#q5-场景题三连) | CPU 100% 排查树？备库磁盘满但 WAL 必须保留？千万级流水表容量规划？ | wait_event、max_slot_wal_keep_size、分区、pg_partman |
| [Q6](#q6-数据目录与系统文件) | PGDATA 里都有什么？为什么 PG 是堆表而不是索引组织表？ | base/、pg_wal、relfilenode、pg_catalog、ctid |
| [Q7](#q7-存储-io-与缓存命中指标) | IO 指标怎么读？命中率怎么算？PG 没有 pending 计数器怎么告警？ | pg_stat_io、blks_hit、pg_stat_bgwriter、track_io_timing |
| [Q8](#q8-监控面板与连接视图实操) | 面板哪些可用？pg_stat_activity 的 state 怎么解码？连接数怎么对账？ | state 五态、numbackends、idle in transaction、pgbouncer |
| [Q9](#q9-流量与结果集体量指标) | PG 没有 Bytes_sent 怎么看流量？怎么区分查询变"多"还是变"重"？ | tup_returned、tup_fetched、rows、temp_bytes、pg_stat_kcache |
| [Q10](#q10-锁与阻塞类故障排查) | 行锁堆积、死锁、DDL 锁连锁阻塞怎么排查？共同根源是什么？ | pg_blocking_pids、pg_locks、deadlock_timeout、ACCESS EXCLUSIVE |
| [Q11](#q11-oom崩溃恢复慢与-xid-回卷) | 实例被 OOM 怎么算内存总账？恢复为什么慢？XID 回卷是什么？ | work_mem 爆炸、WAL 重放、relfrozenxid、freeze |
| [Q12](#q12-误删恢复与一页速查) | 误删数据怎么恢复？故障第一动作速查表？告警基线怎么定？ | PITR、延迟备库、恢复窗口、硬告警 |

## 考点导览（追问链 → 题目）

1. 性能优化方法论：SQL 优化逐级升级、批量操作 → Q1。
2. 参数调优清单：连接数/shared_buffers/work_mem/autovacuum → Q2。
3. 监控体系：核心指标、告警分级、pg_stat_* 视图 → Q3。
4. 磁盘与容量规划：IOPS、三种落盘物的 IO 模式、空间告警 → Q4。
5. 场景题：CPU 100%、备库 WAL 保留、千万级流水表 → Q5。
6. 数据目录与系统文件：PGDATA 布局、堆表 vs 索引组织表、系统 catalog → Q6。
7. 监控指标实操：pg_stat_io、命中率、checkpoint 健康度 → Q7。
8. 监控面板踩坑：state 五态解码、连接对账、空面板替代 → Q8。
9. 流量指标：「PG 没有字节计数器」这一差异 → tup_* / rows / temp_bytes 替代 → Q9。
10. 锁与阻塞故障：行锁堆积、死锁、DDL 锁排队 → Q10。
11. 可用性故障：OOM 内存总账、恢复慢、连接风暴、XID 回卷 → Q11。
12. 数据安全与速查：误删恢复优先级、一页速查表、告警基线 → Q12。

---

## Q1. 性能优化方法论

**问题：** 一条 SQL 从慢到快的完整优化流程是什么？每一级升级的决策依据？批量 INSERT/UPDATE 怎么优化？

**答案：**

### 一、逐级升级的优化阶梯（决策依据：代价从低到高）

```text
第0级 定位:   pg_stat_statements 抓 TOP SQL（按 total_exec_time/mean_exec_time）
              → EXPLAIN (ANALYZE, BUFFERS) 看实际计划与真实 IO
              → 需要采样慢查询就用 auto_explain 自动记录执行计划
第1级 索引:   缺索引补索引 / 表达式索引 / 部分索引 / INCLUDE 覆盖列
              依据: 计划里出现 Seq Scan + rows 巨大 → 先想索引（改动最小收益最大）
第2级 SQL改写: select * 瘦身 / 深分页改 keyset / 大 IN 改 = ANY($1) / join 改写
              依据: 索引已最优，但写法让规划器没得选（如 where f(col)=x）
第3级 参数:   shared_buffers / work_mem / autovacuum / random_page_cost (见 Q2)
              依据: 多条 SQL 共同反映资源不足（blks_read 高、临时文件多、死元组堆积）
第4级 架构:   读写分离 → 分区表 → 缓存 → 分库分表/Citus (见《06》)
              依据: 单机资源天花板，单点优化已无解
原则: 逐级升级，上一级没做透不谈下一级 —— "一上来就分库分表"是反面答案
```

每一步都要**量化验证**。PG 的优势是数据极其丰富，before/after 至少对比四项：

```text
① 执行时间        pg_stat_statements.total_exec_time / mean_exec_time
② 扫描与命中      EXPLAIN (ANALYZE, BUFFERS) 里的 rows 与 Buffers: shared hit/read
③ 是否落盘        排序/哈希是否出现 "Sort Method: external merge  Disk: xxxkB"
④ 计划形态        是否从 Seq Scan 变成 Index Scan / Index Only Scan / Bitmap Heap Scan
```

### 二、批量操作优化

```text
INSERT:
  ✗ for 循环单条 INSERT 1000 次（1000 次网络往返 + 1000 次事务提交）
  ✓ 多值 INSERT: INSERT INTO t VALUES (...),(...),(...)  一次往返一个事务
  ✓ 超大批次再切片: 单语句控制在 1~5MB/500~1000 行，避免单事务过大
  ✓ 真·海量导入: COPY t FROM '/path/file.csv' (FORMAT csv)
      —— PG 的 COPY 是批量装载的最优解，比 INSERT 快一个数量级
  ✓ 程序侧: COPY FROM STDIN（libpq 的 COPY 协议）或 psycopg2 的 copy_expert
  ✓ 导入前: 删掉非必要索引/外键，导完重建（建索引比逐行维护快得多）
  ✓ 大批量导入可临时 SET LOCAL maintenance_work_mem 加速建索引

批量 UPDATE（大事务拆小）:
  ✗ 一条 UPDATE 改 500 万行 → 巨大事务：生成 500 万 dead tuple、WAL 一次性暴涨、
     锁持有时间长、长事务阻塞 VACUUM 的 xmin horizon（表直接膨胀）
  ✓ 按主键分批: UPDATE ... WHERE id BETWEEN a AND b  (或 ctid 分片)
     循环执行、每批独立提交、批间 sleep —— 给 autovacuum 和 IO 喘息机会
  ✓ PG 没有 LIMIT 的 UPDATE 语法，分批要靠 WHERE 区间 或
     UPDATE ... WHERE ctid IN (SELECT ctid FROM t WHERE ... LIMIT 2000)
```

**面试收束：** 方法论一句话——**"定位 → 索引 → 改写 → 参数 → 架构"五级阶梯逐级升级，每级用 EXPLAIN 的 rows、Buffers、临时文件落盘三项数据验证**；批量操作一句话——**"合并减少往返、分批控制事务大小"**；PG 特有的加分点：**大事务不仅慢，还会拖住 VACUUM 的可见性水位导致表膨胀**——这是 PG 里"事务大小"必须控制的第一性原因。

---

## Q2. 参数调优清单

**问题：** `max_connections`、`shared_buffers`、`work_mem`、`effective_cache_size` 各怎么调？为什么 `work_mem` 比 MySQL 的 `sort_buffer_size` 更危险？

**答案：**

### 一、全局参数四件套

```text
max_connections (默认 100):
  重点不是调大，而是: 连接池复用(pgbouncer) + statement_timeout 杀长查询
  PG 是"一连接一进程"（fork），每个 backend 常驻约 5~10MB 私有内存
  → max_connections 调大 = 进程数与内存线性增长，OOM 风险陡增
  连接打满的根因通常是慢查询堆积 / 连接泄漏（idle in transaction），
  调大只是把风险推迟

shared_buffers (默认 128MB):
  经验: 专用 DB 服务器给物理内存的 25%（不是 MySQL 的 60%~75%！）
  依据: PG 依赖 OS page cache 做第二层缓存（见《02》），
        给 shared_buffers 过多反而挤压 OS cache，双缓存收益下降
  验证: 命中率应 > 99%（blks_hit / (blks_hit+blks_read)，见 Q7）
  注意: 需重启生效；huge_pages=try 可减少页表开销

work_mem (默认 4MB)  ★ PG 内存调优第一杀手:
  作用: 单个"排序/哈希"算子可用内存，超过就落临时文件（external merge）
  危险点: 不是"每连接一份"，而是"每个算子节点各一份 × 并行 worker 各一份"
  算术: 一个查询含 3 个 Sort/HashAgg + 2 个并行 worker
        = 4MB × 3 × (1 leader + 2 workers) = 36MB 单查询
        200 并发 × 36MB = 7.2GB 瞬时需求 → OOM
  正确做法: 保持默认或适度调大（8~32MB），只对确认的复杂查询
           SET LOCAL work_mem = '64MB'（事务/语句级，用完即释放）

maintenance_work_mem (默认 64MB):
  给 VACUUM / CREATE INDEX / ALTER TABLE ADD FK 用，不计入 work_mem 账户
  大表建索引/autovacuum 频繁时可调到 512MB~1GB（按最大表规模定）
```

### 二、规划器与 IO 相关参数

```text
random_page_cost (默认 4.0):  SSD 上建议 1.1 —— 不调会导致规划器不敢走索引
seq_page_cost (默认 1.0):     基准单位，通常不动
effective_cache_size (默认 4GB):
  不是分配内存！只是告诉规划器"OS 层大概能缓存多少"，
  经验值 = 物理内存的 50%~75%，影响索引扫描的代价估算
effective_io_concurrency (默认 1):  SSD/NVMe 建议 200，提升位图扫描预读并发
track_io_timing (默认 off):  开启后 pg_stat_database/pg_stat_io 才有真实的读写耗时
```

### 三、为什么 work_mem 比 MySQL 的 session buffer 更危险（必考）

```text
MySQL:  sort_buffer_size 是 PER-SESSION —— 一个会话同时只有一份
        风险 = 单份大小 × 并发连接数

PG:     work_mem 是 PER-OPERATION —— 一个查询可以有多个排序/哈希节点，
        每个节点各拿一份；并行查询时每个 worker 再各拿一份
        风险 = 单份 × 节点数 × 并行度 × 并发数   ← 三重乘法

结论: PG 里把 work_mem 调到 256MB 是典型的自毁操作；
      正确姿势是"全局小 + 关键语句 SET LOCAL 临时大"，
      并用 EXPLAIN 的 "Sort Method: external merge Disk:" 判断哪个查询真的缺内存
```

**面试收束：** 参数调优一句话——**shared_buffers 只给 25%（把余量留给 OS cache），work_mem 必须当"三重乘法"算，规划器参数（random_page_cost / effective_cache_size）要跟着硬件和 OS 缓存走**；最加分的一句：MySQL 的 buffer pool 越大越好，PG 的 shared_buffers 不是越大越好——这是两套缓存架构的根本差异，调参千万不能照抄。

---

## Q3. 监控体系

**问题：** PG 的核心监控指标清单？哪些告警必须配、误报怎么治理？`pg_stat_*` 系列视图怎么用？

**答案：**

### 一、核心指标清单（按优先级）

| 类别 | 指标 | 采集来源 |
|---|---|---|
| 可用性 | 存活探测、连接数/max_connections 比例 | `pg_isready`、`pg_stat_activity` 计数 |
| 吞吐 | TPS、QPS（xact_commit + xact_rollback、tup_* 差分） | `pg_stat_database` |
| 慢查询 | TOP SQL、总耗时、平均耗时 | `pg_stat_statements` + `auto_explain` |
| 缓存 | 命中率（>99%）、shared_buffers 使用 | `pg_stat_database.blks_hit/blks_read` |
| 复制 | 延迟（pg_wal_lsn_diff）、复制槽堆积 | `pg_stat_replication`、`pg_replication_slots` |
| 维护 | 死元组比例、autovacuum 进度、XID 年龄 | `pg_stat_user_tables`、`pg_stat_progress_vacuum`、`age(relfrozenxid)` |
| 资源 | 磁盘 IO 利用率/延迟、剩余容量、CPU | OS 层（node_exporter）+ `pg_stat_io`(PG16) |
| 日志 | error 关键字、死锁次数、checkpoint 频率 | 日志文件、`pg_stat_database.deadlocks` |

PG 与 MySQL 的一个实操差异：**PG 一个连接只能连一个库**，所以 `pg_stat_*` 是**库级/实例级视图**，多库实例要逐库采集，监控工具通常按 `datname` 汇总。

### 二、告警配置与误报治理

```text
必须配的告警 (P0-P1):
  实例宕机 / 连接数 > 85% max_connections
  磁盘 > 85%（尤其 pg_wal 目录增速异常，见 Q4）
  复制中断（pg_stat_replication 为空 / replay_lag 持续增长）
  长事务（xact_start 超 60s，尤其 state='idle in transaction'）
  死元组比例失控 + autovacuum 长期不推进（XID 年龄逼近回卷，见 Q11）
误报治理三板斧:
  ① 阈值分级: 预警(75%)与告警(90%)分开，告警才叫人
  ② 持续时间条件: "命中率<99% 持续 5 分钟"而非瞬时值（吸收采样抖动）
  ③ 告警归因: 每条告警必须落到处置 runbook；一周没人理的告警要么降噪要么删
```

### 三、pg_stat_* 常用排查语句（对应 MySQL 的 sys 库）

```sql
-- 1) 谁在消耗资源（对应 sys.session，PG 的 pg_stat_activity 信息更全）
SELECT pid, usename, datname, state,
       now() - xact_start AS xact_age,      -- 事务年龄（长事务排查）
       now() - query_start AS query_age,    -- 语句年龄
       wait_event_type, wait_event,         -- 在等什么（锁/IO/LWLock）
       left(query, 100) AS query
FROM pg_stat_activity
WHERE state <> 'idle'
ORDER BY xact_start NULLS LAST;

-- 2) TOP SQL（对应 sys.statement_analysis，按总耗时/平均耗时看）
SELECT queryid, calls, round(total_exec_time::numeric,2) AS total_ms,
       round(mean_exec_time::numeric,2) AS mean_ms,
       rows, shared_blks_read, shared_blks_hit,
       round(100.0*shared_blks_hit/nullif(shared_blks_hit+shared_blks_read,0),2) AS hit_pct
FROM pg_stat_statements
ORDER BY total_exec_time DESC LIMIT 10;

-- 3) 全表扫描最多的表（对应 sys.schema_table_statistics 的思路）
SELECT relname, seq_scan, seq_tup_read,
       idx_scan, n_live_tup, n_dead_tup,
       round(100.0*n_dead_tup/nullif(n_live_tup+n_dead_tup,0),1) AS dead_pct
FROM pg_stat_user_tables
ORDER BY seq_tup_read DESC LIMIT 10;

-- 4) 从未被使用的索引（对应 sys.schema_unused_indexes，下线依据）
SELECT schemaname, relname, indexrelname, idx_scan, pg_size_pretty(pg_relation_size(indexrelid))
FROM pg_stat_user_indexes
WHERE idx_scan = 0 AND indexrelid NOT IN (SELECT conindid FROM pg_constraint)
ORDER BY pg_relation_size(indexrelid) DESC;

-- 5) 锁等待现场：谁堵谁（对应 sys.innodb_lock_waits）
SELECT pid, pg_blocking_pids(pid) AS blocked_by, state, wait_event_type,
       now()-xact_start AS xact_age, left(query,80) AS query
FROM pg_stat_activity
WHERE cardinality(pg_blocking_pids(pid)) > 0;
```

**面试收束：** 监控一句话——**指标按"可用性 > 复制 > 缓存 > 维护 > 资源"分级，P0 告警配 runbook**；PG 相比 MySQL 的两个优势：**`pg_stat_activity` 直接给出 wait_event 与 xact_start（不用再拼锁表）、`pg_blocking_pids()` 内置函数一行定位阻塞源**；两个必须记住的 PG 专属维护指标：**死元组比例**与**XID 年龄**——它们对应的是"表膨胀"和"数据库停止服务"两类事故。

---

## Q4. 磁盘与容量规划

**问题：** 机械盘/SSD/NVMe 对 PG 的影响？WAL/脏页/临时文件的 IO 模式差异？磁盘空间告警的紧急处理？

**答案：**

### 一、磁盘选型的影响

```text
机械盘:  随机 IOPS ~200 → 只配当备份归档库，在线库不可用
SSD:    随机 IOPS 万级   → 在线库底线配置
NVMe:   随机 IOPS 十万级、微秒级延迟 → 高写入场景标配
影响的关键链路: checkpointer/bgwriter 刷脏(随机写 8KB 页) / WAL fsync(顺序写)
             / 临时文件(排序哈希溢出，顺序大块写)
             —— 本质是"磁盘随机写能力"与"脏页产生速度"的匹配问题
```

### 二、PG 的三种落盘物的 IO 模式差异

| | WAL（pg_wal） | 脏数据页 | 临时文件 |
|---|---|---|---|
| 写模式 | **顺序追加**，写满切 16MB 新段 | **随机写**（8KB 页散落在各表文件） | 顺序大块写（work_mem 溢出时） |
| 读模式 | 崩溃恢复/复制时**顺序读** | 随机读 | 排序时顺序读回 |
| 空间特征 | 受 `max_wal_size` 与**复制槽**约束（可撑盘） | 随表膨胀增长（可撑盘） | 用完即删，但**峰值可很大** |
| IO 关键点 | fsync 延迟直接决定提交 RT | checkpoint 时批量刷脏的吞吐 | 大排序/大哈希的溢出量 |
| 谁在写 | walwriter / 提交的 backend | bgwriter / checkpointer / 前台淘汰 | 执行查询的 backend |

记忆抓手：**WAL 是"顺序写的朋友"（WAL 的根基），脏页和临时文件是"随机写/大块写的负担"**；PG 没有 undo 表空间（与 MySQL 的关键差异），但有**表膨胀**这个等价问题。

### 三、磁盘空间告警的紧急处理

```text
判断优先级: 先定位谁在吃盘（PG 的顺序与 MySQL 完全不同）
  ① pg_wal 暴涨 —— PG 最常见的元凶，且绝大多数是"复制槽"或"归档失败"造成
     查: SELECT slot_name, active, restart_lsn,
                pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)) AS retained
         FROM pg_replication_slots;
     → 失效槽（active=false）先确认再删: SELECT pg_drop_replication_slot('xxx')
     → 归档失败: 查 archive_command 是否卡住、pg_stat_archiver.failed_count
  ② 表膨胀（n_dead_tup 巨大 / 磁盘占用远大于实际数据）
     查: SELECT relname, n_live_tup, n_dead_tup, last_autovacuum FROM pg_stat_user_tables
     治理: autovacuum 调优 / VACUUM (FULL) / pg_repack（在线，不锁表）
  ③ 临时文件: pg_stat_database.temp_bytes 增长 → 查出 work_mem 不足的大排序
  ④ 日志文件: logging_collector 未配 rotation 时的 postgresql-*.log
绝对不能做: rm -rf pg_wal/*  ← 直接毁库！WAL 只能由 checkpoint 回收
紧急扩容/迁移: 在线扩盘 > 数据迁出 > 停机迁移（最后手段）
治本: 复制槽加 max_slot_wal_keep_size 兜底 + WAL 归档到对象存储 + 容量提前量
```

**面试收束：** 磁盘一句话——**在线库 SSD/NVMe 是底线，瓶颈在随机写（脏页）与临时文件，WAL 的顺序写是 PG 的设计红利**；PG 的空间告警标准动作与 MySQL 不同：**先查复制槽和归档器（不是先删 WAL 文件！）→ 再治表膨胀 → 临时文件查 work_mem**；最加分的一句：**`rm pg_wal` 是最常见的"救磁盘救成毁库"操作**，WAL 只能通过 checkpoint 回收、通过 `max_slot_wal_keep_size` 兜底。

---

## Q5. 场景题三连

**问题：** ① 线上 CPU 100% 的完整排查？② 备库磁盘将满但 WAL 必须保留两天怎么办？③ 月度千万级新增流水表的容量规划与归档设计？

**答案：**

### 场景一：CPU 100% 排查树

```text
① 定位是谁:  pg_stat_activity 按 state='active' + query_start 排序找长查询
             → 但要先排除 wait_event：等锁/等 IO 的进程不烧 CPU（见 Q10）
             → 无长查询但 CPU 高 → 查 pg_stat_statements 的 calls 高但单次短的语句
               （高频短查询的聚合放大）
② 诊断为什么: 对 TOP SQL 逐条 EXPLAIN (ANALYZE, BUFFERS)
             → Seq Scan + rows 巨大 / 排序落盘 / 嵌套循环放大 / 统计信息过期选错计划
             → 特别注意 parallel workers：并行查询把 CPU 打满但吞吐没提升
             → 检查 JIT：短查询却触发 JIT 编译，CPU 白烧（jit_above_cost 调高或关）
③ 优化:      补索引/改写 SQL/更新统计信息 ANALYZE（走 Q1 阶梯 1~2 级），灰度验证
④ 兜底止血（优化生效前）:
   - pg_terminate_backend(pid) 杀掉卡死会话（对比 pg_cancel_backend 更温柔）
   - 业务降级（非核心查询下线）
   - 限流: statement_timeout / idle_in_transaction_session_timeout
   - 扩容只读副本分摊查询（流复制备库，见《04》）
⑤ 复盘: 加监控（慢 SQL 数、CPU 持续水位、wait_event 分布），慢 SQL 卡点进发布流程
答题要点: 先止血（KILL/降级/限流）再优化；PG 特有的一步是"先看 wait_event，别把等锁当成在算"
```

### 场景二：备库磁盘将满，但 WAL 必须保留两天

```text
先澄清约束: 为什么要留两天? → 通常是从库重建/审计/防误删回溯
           → 备库上占盘的是"streaming 收到的 WAL + restore 失败的归档 WAL"

方案组合（多管齐下）:
① WAL 压缩归档: 用 pgBackRest / WAL-G 边收边压缩（zstd/lz4，压缩比 5~10 倍）
   本地只留 1 天窗口，两天承诺由对象存储兑现
   或 pg_receivewal --compress（PG15+ 支持压缩归档）
② 异地/对象存储: 实时归档到 S3/OSS（便宜 10 倍），本地 pg_wal 只保留必要窗口
③ 重新评估保留策略（最高优先级）:
   两天是硬约束还是习惯？现在从库重建走"pg_basebackup + WAL 归档"，
   根本不依赖两天前的本地 WAL —— 把"为什么留两天"打掉
④ 治理存量:
   - 查复制槽是否 active=false 却在无限制保留（max_slot_wal_keep_size）
   - 备库不要跑长查询（hot standby 冲突会阻塞 WAL 回放，见《04》）
   - wal_compression = on（FPW 压缩，直接减小 WAL 体积）
答题框架: 压缩/归档是"空间换地方"，重估保留策略是"消灭需求本身" —— 后者最加分
```

### 场景三：月度千万级新增流水表的容量规划与归档设计

```text
容量推演（先算账再决策）:
  单行 200B × 1000 万/月 = 2GB/月纯数据
  PG 的放大系数比 InnoDB 更高:
    + 索引放大 x2~3（每行 24B 元组头 + 对齐 + ItemId）
    + 死元组残留（更新/删除后未 VACUUM，膨胀 ×1.2~2）
    + 每 8KB 页的 fillfactor 预留
  → 实际约 6~8GB/月，一年 80~100GB
  → 单表尚可扛，但必须未雨绸缪（PG 大表 VACUUM 会越来越慢）

设计组合:
① 声明式分区:  PARTITION BY RANGE (create_time) 按月分区
   → 查询带时间条件自动分区剪枝；归档 = DETACH PARTITION / DROP 秒级完成
   → 用 pg_partman 自动建分区与清理
   → 注意: 分区表解决"管理与清理"，不解决单机容量；且每个分区独立建索引
② 冷热分离:  热数据（3 个月内）在线；3 个月前 DETACH 后归档到归档库/对象存储
   归档作业限速搬移（COPY | gzip，控制批量与并发），不影响在线库
③ 索引克制:  流水表只建高频查询索引（时间+账户），避免写放大与 HOT 失效
   → 记住 HOT update 的前提是"更新的列不在索引里"（见《01》Q6）
④ 容量水位:  磁盘按"18 个月增长 + 峰值冗余 x2"规划，配 >75% 告警（Q4）
⑤ 维护配套:  分区表逐分区 autovacuum 参数可单独设置；
             老分区可以直接 DROP 而不必 VACUUM（省掉最大的一块维护成本）
答题要点: 先亮算术（含 PG 特有的元组头/死元组放大），再给"分区+归档"组合；
         加分点: 指出"DROP 分区"比"DELETE + VACUUM"便宜几个数量级
```

**面试收束：** 场景题通用框架——**先止损（KILL/降级/限流）→ 再定位（wait_event/pg_stat_statements/EXPLAIN）→ 后根治（优化/架构/消灭需求）**；三个场景各有灵魂一问：CPU 题考"止血优先于优化，且 PG 要先分清在算还是在等"，磁盘题考"消灭需求优于满足需求，且 WAL 绝不能 rm"，容量题考"算术先行、分区归档组合，PG 还要算死元组放大"。

---

## Q6. 数据目录与系统文件

**问题：** PGDATA 里都有什么文件？WAL 和事务状态落在哪？为什么 PG 是堆表而不是索引组织表（整表一个 .ibd）？系统 catalog 有什么特点？

**答案：**

### 一、数据目录布局（PG 15/16）

```text
PGDATA 怎么查:  SHOW data_directory;
/var/lib/pgsql/16/data/
├── base/                    # ★ 每个数据库一个子目录（以 dboid 命名），
│   └── 16384/               #    里面是每张表/索引的 relfilenode 文件
│       ├── 16385            #    ← 表 t（1GB 分段，超过就 16385.1/.2）
│       └── 16385_fsm        #    空闲空间映射（FSM）
│       └── 16385_vm         #    可见性映射（VM，index-only scan 与 vacuum 用）
├── global/                  # ★ 集群级系统表（pg_database、pg_tablespace、pg_control）
├── pg_wal/                  # ★ WAL 预写日志，16MB 段（000000010000000000000001…）
│   └── archive_status/      #    归档状态标记（.ready / .done）
├── pg_xact/                 # ★ CLOG：事务提交状态位图（对应 MySQL 的"是否提交"账本）
├── pg_multixact/            # 多事务 ID（行级共享锁场景）
├── pg_subtrans/             # 子事务状态
├── pg_commit_ts/            # 提交时间戳（track_commit_timestamp=on 时）
├── pg_stat/  pg_stat_tmp/    # 统计信息持久化（PG15+ 共享内存统计的落盘）
├── pg_logical/  pg_replslot/ # 逻辑解码快照 / 复制槽
├── pg_tblspc/               # 表空间软链接
├── postgresql.conf          # 主配置
├── postgresql.auto.conf     # ALTER SYSTEM 写入（优先级高于主配置）
└── pg_hba.conf  pg_ident.conf  # 认证规则
```

三类关键落盘物与丢失后果：

| 落盘物 | 位置 | 丢失后果 |
|---|---|---|
| WAL | `pg_wal/` | 丢已提交事务、无法崩溃恢复、无法 PITR |
| CLOG（事务状态） | `pg_xact/` | 无法判断事务提交状态 → 全库可见性混乱 |
| 数据页 | `base/<dboid>/<relfilenode>` | 数据丢失（要靠 WAL + PITR 兜底） |

对照 MySQL：**PG 没有 `undo_00x`（因为旧版本就在表里）、没有 `binlog.*`（WAL 一肩挑），但多出 `pg_xact`（事务状态）和 `pg_multixact`（多元组锁）**。

### 二、为什么 PG 是堆表（对应 MySQL "整表一个 .ibd" 的聚簇设计）

```text
InnoDB:  主键树叶子直接存整行（索引即数据），二级索引叶子存主键值 → 回表再查主键树
         .ibd 一表一文件，主键相邻行物理相邻（局部性红利）

PG:      表是"堆"（heap）—— 行按写入顺序堆在页里，没有任何排序保证
         所有索引（包括主键）都是独立的 B-tree，叶子存 ctid（块号+偏移）
         → 通过索引访问 = 索引找 ctid → 回堆表取行（回表）
         → PG 没有"聚簇索引"，只有 CLUSTER 命令做一次性重排（不会持续维持）

好处:
  ① 写入快: 追加即可，不用为了"主键有序"做页分裂与搬移
  ② 更新不搬行: 主键不变时永远不重排（配合 HOT 可原地扩展）
  ③ 多索引平等: 没有"一个主键索引 + 一堆二级索引"的不对称
代价:
  ① 索引访问必回表（Index Only Scan 是例外，需 VM 全可见）
  ② 没有"主键范围扫描 = 顺序读"的局部性红利 → CLUSTER 才补一次
  ③ 随机主键(UUID)不会像 InnoDB 那样页分裂，但会让索引膨胀、写入分散
一句话对比: InnoDB 用 B+ 树组织数据，PG 用堆组织数据、索引用 ctid 指路
```

### 三、系统 catalog 的记忆法

```text
PG 的系统表就是普通表（heap），可以被 SQL 直接查、可以 JOIN —— 这是巨大优势：

pg_class        表的"户口本"（relname / relkind / relpages / relfrozenxid）
pg_attribute    列定义（attname / atttypid / attnum / attnotnull）
pg_index / pg_constraint   索引与约束定义
pg_statistic    统计信息（ANALYZE 产出，规划器读它估算选择率）
pg_proc / pg_type / pg_namespace / pg_tablespace …

信息模式（SQL 标准兼容层）:
  information_schema.tables / columns / routines …（可移植，但查询慢）

统计与监控视图（PG 特有，直接当表查）:
  pg_stat_* / pg_statio_* / pg_locks / pg_settings / pg_stat_progress_*

记忆: MySQL 是"四库分工"（mysql/information_schema/performance_schema/sys），
      PG 是"一个 pg_catalog 全包 + information_schema 兼容视图 + pg_stat_* 运行时视图"
```

**面试收束：** 一句话分层——**"pg_wal（日志）+ pg_xact（提交状态）+ base/（堆表文件，1GB 分段）"构成 PGDATA 全景**；PG 与 MySQL 最根本的存储差异是 **"堆表 + ctid 索引"vs"索引即数据的聚簇表"**：前者写入快、更新不搬行，后者范围扫描局部性好；加分点：PG 的 catalog 就是普通表、能直接 SQL 查询，而 MySQL 8.0 之前是 `.FRM` 文件、之后是 `mysql.ibd` 且不可直接读。

---

## Q7. 存储 IO 与缓存命中指标

**问题：** PG 的磁盘 IO 指标怎么读？缓存命中率怎么算？哪些信号是"硬告警"？

**答案：**

### 一、指标所处的层次（与 MySQL 的 Innodb_data_* 对应关系）

```text
SQL 层:      客户端查询
               │
共享缓存层:  shared_buffers → blks_hit（逻辑读命中）
               │ 未命中
缓冲页层:    blks_read（从 OS/磁盘读入 8KB 页）
               │
文件 IO 层:  pg_stat_io.read_bytes / write_bytes / fsyncs  (PG16+)
               │  或 pg_stat_database.blk_read_time / blk_write_time（需 track_io_timing=on）
               ↓
磁盘:        fsync（落盘保证）

对应关系速查:
  MySQL Innodb_buffer_pool_read_requests  ≈  blks_hit + blks_read
  MySQL Innodb_buffer_pool_reads          ≈  blks_read
  MySQL Innodb_data_read/written (字节)    ≈  pg_stat_io.read_bytes / write_bytes (PG16)
  MySQL Innodb_data_pending_* (排队)      ≈  PG 无直接计数器，用 wait_event 替代（见下）
```

### 二、核心视图与判读

| 视图 | 关键字段 | 判读 |
|---|---|---|
| `pg_stat_database` | `blks_read / blks_hit` | 全局 IO 与命中率的基础来源 |
| `pg_stat_database` | `temp_files / temp_bytes` | **持续增长 = work_mem 不足，排序/哈希在落盘** |
| `pg_stat_database` | `blk_read_time / blk_write_time` | 真实 IO 耗时（需 `track_io_timing=on`，注意有性能开销） |
| `pg_stat_io`（PG16+） | `reads/writes/extends/hits/evictions/fsyncs` + `*_time` | **按 backend_type / object / context 细分的 IO 账本** |
| `pg_stat_bgwriter`（PG15+） | `buffers_clean / maxwritten_clean / buffers_alloc` | 背景写是否跟得上、是否频繁触发"超过上限提前退出" |
| `pg_stat_checkpointer`（PG15+） | `num_timed / num_requested / write_time / buffers_written` | **`num_requested` 占比高 = max_wal_size 太小，checkpoint 被 WAL 逼着做** |
| `pg_stat_wal`（PG14+） | `wal_bytes / wal_buffers_full / wal_sync_time` | WAL 生成速度、buffer 打满次数、fsync 耗时 |

组合速查：

| 组合 | 判断 |
|---|---|
| `blks_read` 高 + 命中率低 | shared_buffers 或 OS cache 不足 → 先看内存是否被挤压 |
| `blks_read` 高 + 命中率正常 | 大表顺序扫描/预读 → 查执行计划与 seq_scan 次数 |
| `temp_bytes` 持续增长 | work_mem 不足 → 找 `Sort Method: external merge Disk` 的语句 |
| `pg_stat_checkpointer.num_requested` 高 | WAL 生成快于 checkpoint 间隔 → 调大 `max_wal_size` |
| `maxwritten_clean` 持续增长 | bgwriter 单轮写满 100 页就退出 → 调大 `bgwriter_lru_maxpages` |
| `wal_buffers_full` 增长 | WAL 写入并发高 → 调大 `wal_buffers`（默认 -1 自动，最大 16MB） |

### 三、两个必会公式（读看命中率、写看 WAL）

```sql
-- 命中率（库级，≥99% 健康）
SELECT datname,
       blks_hit, blks_read,
       round(100.0*blks_hit/nullif(blks_hit+blks_read,0), 2) AS hit_pct
FROM pg_stat_database
WHERE datname IS NOT NULL
ORDER BY blks_read DESC;

-- 表级 IO 热点（类比 MySQL 的 sys.schema_table_statistics）
SELECT relname, heap_blks_read, heap_blks_hit,
       round(100.0*heap_blks_hit/nullif(heap_blks_hit+heap_blks_read,0),2) AS hit_pct,
       idx_blks_read
FROM pg_statio_user_tables
ORDER BY heap_blks_read DESC LIMIT 10;
```

```text
PG 的"写侧"要看的是 WAL 而不是"写合并比":
  WAL 是顺序追加，不存在 MySQL 里"fsync / writes 合并比"这个指标
  真正对应的是:
    ① wal_bytes 增速  → 写入量与放大程度（FPW 是主要放大源）
    ② wal_sync_time  → 提交 fsync 的真实延迟（直接决定 commit RT）
    ③ synchronous_commit / commit_delay → 是否已在做组提交摊薄 fsync
```

### 四、PG 没有 pending 计数器，硬告警怎么配？

```text
MySQL 用 Innodb_data_pending_reads/writes/fsyncs 恒 0 作硬告警；
PG 没有等价的排队计数器，但有两套更强的替代:

① wait_event 视角（最灵敏，实时）:
   SELECT wait_event_type, wait_event, count(*)
   FROM pg_stat_activity WHERE state='active' GROUP BY 1,2;
   硬告警信号:
     wait_event_type='IO'          → 等磁盘（IODataFileRead / IOWalSync / IOWalWrite）
     wait_event='BufferContent'    → 等 buffer 锁（热页争用）
     wait_event='BufferMapping'    → buffer mapping 分区锁争用（高并发指纹）
     wait_event_type='Lock'        → 等表锁/行锁（见 Q10）
   持续出现 IO 类等待 = 磁盘瓶颈，等价于 MySQL 的 pending > 0

② 时间视角（pg_stat_io，PG16+）:
   SELECT backend_type, object, context, reads, read_time,
          round(read_time*1000.0/nullif(reads,0),2) AS avg_read_us
   FROM pg_stat_io ORDER BY read_time DESC;
   单次平均读延迟 > 1ms（SSD）说明存储已经跟不上

③ 缓存侧硬告警:
   命中率 < 99% 持续 5 分钟
   pg_stat_checkpointer.num_requested 占比 > 50%（checkpoint 被逼着跑）
```

**面试收束：** 监控口径一句话——**读的方向用"命中率"（≥99%），写的方向在 PG 里要看"WAL 增速与 fsync 延迟"而不是 MySQL 的合并比，排队问题用 `wait_event` 替代 pending 计数器**；两个最加分的点：**PG 没有 `Innodb_data_pending_*` 这类计数器，`wait_event` 就是它的等价物（而且是实时语义）**；**`pg_stat_checkpointer.num_requested` 高是"max_wal_size 太小"的指纹**，这一条能直接对应到写入毛刺的根因。

---

## Q8. 监控面板与连接视图实操

**问题：** 常见 PG 监控面板（DBeaver/pgAdmin/pgwatch/Grafana）哪些数据可用、哪些是坑？`pg_stat_activity` 的状态怎么解码？连接指标怎么对账？

**答案：**

### 一、面板可用性总评（对照 MySQL 的六面板）

| 面板/指标 | 数据源 | 可用性 | 结论 |
|---|---|---|---|
| Traffic（字节流量） | **PG 无内建字节计数器** | ❌ 见 Q9 | 需 pg_stat_kcache 或 OS 网卡指标替代 |
| Queries（QPS/语句数） | `pg_stat_database.xact_commit`、`pg_stat_statements.calls` | ✅ | 保留，须配 `pg_stat_statements` 扩展 |
| 磁盘 IO | `pg_stat_io`（PG16）/ `blks_read` | ✅ | 保留，配 `wait_event='IO'` 硬告警（Q7） |
| Sessions | `pg_stat_activity` 按 `state` 分组 | ✅ | 保留，重点盯 `idle in transaction` |
| 内存明细 | `pg_backend_memory_contexts`（PG14+） | ⚠️ 需超管 | PG14+ 才可用，按进程查看内存上下文 |
| 索引效率 | `pg_stat_user_indexes.idx_scan` | ✅ | 但指标含义不同：看"是否被使用"，不是 MyISAM 键缓存命中率 |

**面试亮点：** PG 里真正"无意义"的面板是 **Key Efficiency**（MyISAM 键缓存命中率）——PG 没有 MyISAM，也就没有 key buffer，这类指标套过来恒为 0；而 MySQL 里那个"InnoDB memory 空面板"，在 PG 里有真实的替代物：`pg_backend_memory_contexts`。

### 二、pg_stat_activity 的 state 解码（PG 版"Command 列"）

```sql
SELECT state, wait_event_type, wait_event, count(*)
FROM pg_stat_activity WHERE backend_type='client backend'
GROUP BY 1,2,3 ORDER BY 4 DESC;
```

```text
state 六态语义（这是 PG 排查的第一把尺子）:
  active                        → 正在执行（可能正在算，也可能在等锁/等 IO，要看 wait_event）
  idle                          → 空闲（等客户端下一条命令），应稳定 = 连接池大小
  idle in transaction           → ★ 开了事务没提交！长事务的第一嫌疑（锁 + 拖住 VACUUM）
  idle in transaction (aborted) → 事务里出过错但没回滚，仍在持锁
  fastpath function call        → 正在执行快路径函数（老式）
  disabled                      → track_activities 被关闭

语义陷阱: state='active' + wait_event_type='Lock' 其实什么都没算，
         只是排队等锁 —— 只看 active 数量会把"等锁"误判成"在算"

backend_type 分类（PG10+，看实例内部在干什么）:
  client backend / autovacuum worker / checkpointer / background writer /
  walwriter / walreceiver / walsender / logical replication worker / parallel worker
```

### 三、连接指标对账（瞬时快照 vs 累计计数器）

```text
                     瞬时快照（面板 2s 刷新）                 累计计数器（只增）
              ┌────────────────────────────────┐
pg_stat_activity │ active 5 + idle 20 + idle in tx 2 = 27 │
              └────────────────────────────────┘
     SUM(numbackends) over pg_stat_database   = 27        ← 当前连接总数（含内部）
     max_connections = 100, superuser_reserved_connections = 3
     可用普通连接上限 = 100 - 3 = 97
     历史峰值: pg_stat_database 无此字段 → 只能靠监控端自采 max() 曲线
     sessions（PG14+，累计）= 一生来过多少个会话（与当前压力无关）
     连接风暴信号: sessions 陡增 + 失败连接 sessions_fatal / sessions_killed
```

记忆：**看当下用 `numbackends`（或 pg_stat_activity 计数）、看忙闲用 `state='active'`、看隐患用 `idle in transaction`、看历史靠监控端自己存曲线（PG 没有 Max_used_connections 这种内建峰值指标）**。

### 四、三个实操坑与替代方案

```text
坑1: 采集 pg_stat_activity 本身有成本，但远小于 MySQL 旧版 PROCESSLIST 的全局锁
     → PG 用无锁的共享内存快照，高并发下采样不会造成明显抖动
     → 但 select * 会把 query 长文本全拉回，只取需要的列

坑2: 一个连接只能连一个库（PG 不支持跨库查询！）
     → pg_stat_activity 是实例级，pg_stat_user_tables 是库级
     → 多库实例必须逐库采集，监控工具要循环 datname

坑3: pg_stat_statements 必须 shared_preload_libraries 预加载 + 重启，
     否则 queries 面板直接空白；track 也要配（track=top/all，PG13+ 可 track_planning）
     
超管专属内存面板替代（PG14+）:
  SELECT backend_type, count(*), pg_size_pretty(sum(total_bytes)) AS total
  FROM pg_backend_memory_contexts GROUP BY 1 ORDER BY sum(total_bytes) DESC;
  -- 单进程逐上下文:
  SELECT name, pg_size_pretty(total_bytes) FROM pg_backend_memory_contexts
  ORDER BY total_bytes DESC LIMIT 20;
  → 能看到 work_mem 的真实消耗点（哪一步排序/哈希吃了多少），
    是 MySQL 里 performance_schema.memory_summary 的对应物
```

**面试收束：** 面板实操一句话——**PG 里真正值得盯的是"IO 等待、state 结构、idle in transaction"**，字节流量类面板在 PG 根本不存在（Q9 展开），而 MyISAM 键缓存类指标纯属时代错配；两个进阶点最加分：**`state='active'` 不等于"在算"，必须结合 `wait_event` 判读**；**PG 没有内建的"历史峰值连接数"，也没有 `Innodb_data_pending_*`，这两个 MySQL 常用指标在 PG 都要靠 `wait_event` + 监控端自采曲线替代**——能说出"指标不是照抄的"，说明真做过迁移。

---

## Q9. 流量与结果集体量指标

**问题：** PG 没有 `Bytes_sent/Bytes_received`，流量怎么看？怎么区分查询变"多"还是变"重"？出方向暴涨怎么查？

**答案：**

### 一、最关键的差异：PG 不统计字节流量

```text
MySQL:  SHOW GLOBAL STATUS 里有 Bytes_sent / Bytes_received，直接换算 KB/s
PG:     ★ 没有内建的字节流量计数器 ★
        pg_stat_database 只有"行数"和"块数"，没有"字节数"

为什么: PG 的统计采集在共享内存里做轻量计数，协议层字节数没有进统计框架
       （逻辑复制、libpq、协议开销都不计入任何统计视图）

替代方案（按成本从低到高）:
  ① 行数代理:  tup_returned / tup_fetched（见下）—— 判断"大结果集"够用
  ② 查询级:    pg_stat_statements.rows（返回行数）+ 平均行数
  ③ 扩展:      pg_stat_kcache（PoWA 组件，用 getrusage 采真实 read_bytes/write_bytes）
  ④ OS 层:     node_exporter 的 node_network_* —— 但这是网卡视角（含复制与其它流量）
  ⑤ 日志:      log_statement + 日志解析算结果规模（成本高）
```

对照 MySQL 的两个方向：

| | MySQL | PG 等价物 |
|---|---|---|
| 入方向（提交压力） | `Bytes_received` | `pg_stat_statements.calls` + `pg_stat_database.xact_commit` |
| 出方向（结果集体量） | `Bytes_sent` | `tup_returned`（顺序扫描行）/ `tup_fetched`（索引取行）+ `pg_stat_statements.rows` |

### 二、tup_returned vs tup_fetched：PG 特有的判读

```text
tup_returned  顺序扫描"看过的行数"（Seq Scan 遍历了多少行）
tup_fetched   索引扫描"真正取出的行数"（Index/Bitmap 返回的行）

判读:
  tup_returned 远大于 tup_fetched
    → 大量全表扫描（没走索引，或走索引仍扫了海量行）← 最典型的问题指纹
  tup_fetched 陡增 + blks_hit 同步增长
    → 索引取行量暴涨 → 大结果集/缺分页/索引失效
  两者都平稳增长 → 真实业务增长

公式:
  全表扫描强度 = tup_returned / (tup_returned + tup_fetched)   越高越糟
```

### 三、形态判读（对应 MySQL 的 In/Out 比值）

| 形态（PG 口径） | 含义 | 排查方向 |
|---|---|---|
| `xact_commit` 高 + `tup_returned` 低 | 写入型负载（短事务点写） | WAL 生成量、主备延迟（《04》） |
| `tup_fetched` 高 + `temp_bytes` 低 | 读取型负载（索引点查为主） | 正常，看命中率 |
| **`tup_returned` 突然暴涨** | 某查询开始全表扫（索引失效/WHERE 丢失）—— **比 CPU 告警出现更早** | 先查 `pg_stat_statements` 排序 `shared_blks_read` |
| `temp_bytes` 突然暴涨 | 大排序/大哈希落盘（work_mem 不够或结果集变大） | 找 `Sort Method: external merge` |
| `wal_bytes` 突然暴涨 | 大批量写 / 大事务 / 批量 UPDATE | 查长事务与批量作业 |
| 所有指标同时归零 | 断连/实例挂 | 结合 `pg_isready` 与 `pg_stat_activity` |

经验法则：**OLTP 场景下 `tup_fetched / xact_commit`（每事务取行数）突然从个位数变成上千，几乎必是大结果集查询**——这是 PG 里替代"出入比 100 倍"的判断方式。

### 四、诊断 SQL

```sql
-- 1) 找"大结果集"SQL（出方向暴涨的元凶）
SELECT queryid, calls, rows,
       round(rows::numeric/nullif(calls,0),1) AS avg_rows_per_call,
       round(total_exec_time::numeric,1) AS total_ms,
       left(query, 80) AS query
FROM pg_stat_statements
ORDER BY rows DESC LIMIT 10;

-- 2) 找"空扫"SQL（tup_returned 类型的浪费）
SELECT queryid, calls, rows, shared_blks_read,
       round(shared_blks_read::numeric/nullif(calls,0),1) AS blks_per_call,
       left(query, 80) AS query
FROM pg_stat_statements
ORDER BY shared_blks_read DESC LIMIT 10;

-- 3) 数据库级流量画像
SELECT datname, xact_commit, tup_returned, tup_fetched,
       tup_inserted+tup_updated+tup_deleted AS writes,
       temp_bytes, pg_size_pretty(temp_bytes) AS temp_pretty
FROM pg_stat_database WHERE datname IS NOT NULL
ORDER BY tup_returned DESC;

-- 4) WAL 生成量（PG14+，等价于"写入流量"）
SELECT wal_records, wal_fpi, pg_size_pretty(wal_bytes) AS wal,
       wal_buffers_full, wal_sync_time
FROM pg_stat_wal;
```

```text
注意三点:
① 重启归零: pg_stat_* 在实例重启后重置（pg_stat_statements 也依赖 stats_reset），
   第一个差分点不可信
② 观察者效应: 监控自身每 2s 查一次 pg_stat_statements 也会进统计（calls 里能看到），
   建议给监控 SQL 打 /* monitor */ 注释，分析时排除
③ 精度 = 采样间隔: 1s 采样会把秒内抖动平均掉；大结果集查询在窗口内的条数波动
   会表现为锯齿——锯齿本身就是"单条重查询"的指纹
```

**面试收束：** Traffic 一句话——**"QPS 告诉你数据库有多忙，结果集体量告诉你数据库在搬多少数据"**；PG 必须回答的第一个差异：**没有字节流量计数器，用 `tup_returned/tup_fetched/rows/temp_bytes` 这套"行与块"的代理指标**；三个必答点：`tup_returned >> tup_fetched` 是全表扫描指纹、`temp_bytes` 暴涨是 work_mem 不足、`wal_bytes` 是 PG 的写入流量账本；加分点：观察者效应（监控查询自己也会被统计），以及"单向可比、绝对值不可比"——PG 看趋势，MySQL 看字节。

---

## Q10. 锁与阻塞类故障排查

**问题：** 行锁等待堆积、死锁、DDL 锁连锁阻塞三类故障分别怎么定位与解决？它们的共同根源是什么？

**答案：**

```text
排查总原则: 先止损（终止阻塞源/切主备）→ 再定位 → 后根治
定位顺序:   现象 → pg_stat_activity（看 state + wait_event）→ pg_locks（看锁对象）
             → pg_blocking_pids（看谁堵谁）→ 慢日志/pg_stat_statements → 系统资源

PG 的一个巨大便利: pg_blocking_pids(pid) 是内置函数，
直接返回"阻塞这个 PID 的所有 PID 数组"，不用手写锁等待 JOIN
```

### 一、行锁等待堆积（PG 没有锁等待超时报错，会一直等）

```sql
-- 一步定位阻塞链：谁堵了谁
SELECT pid,
       pg_blocking_pids(pid) AS blocked_by,          -- ← 核心函数
       now()-xact_start AS xact_age,
       state, wait_event_type, wait_event,
       left(query, 80) AS query
FROM pg_stat_activity
WHERE cardinality(pg_blocking_pids(pid)) > 0;

-- 看具体锁对象与锁模式
SELECT l.pid, l.locktype, l.relation::regclass, l.mode, l.granted,
       a.state, left(a.query, 60) AS query
FROM pg_locks l LEFT JOIN pg_stat_activity a USING (pid)
WHERE NOT l.granted OR l.relation IS NOT NULL
ORDER BY l.relation, l.pid;
```

```text
关键差异（与 MySQL 必对比的点）:
  PG 默认【没有锁等待超时】—— 一个等锁的语句会永远等下去（除非配 lock_timeout）
  MySQL 默认 innodb_lock_wait_timeout=50s 就报 1205 错误
  → 所以 PG 里"应用不报错但接口挂住"往往是等锁，必须先看 wait_event_type='Lock'

解决:  SELECT pg_terminate_backend(阻塞源pid)   ← 强杀连接
      SELECT pg_cancel_backend(pid)             ← 只取消当前语句（更温和，首选）
根治:  找到"开了事务不提交"的代码（交互式事务、事务里调 RPC —— 事务被外部依赖绑架）
预防:  lock_timeout = '3s'（让等锁快速失败，避免雪崩）；
      idle_in_transaction_session_timeout = '60s'（自动杀掉僵尸事务）；
      监控 xact_start 超 60s 即告警
```

### 二、死锁（报错 40P01 deadlock detected）

```text
认知:  PG 由内核在 deadlock_timeout（默认 1s）后检测到环，直接终止其中一个事务
       —— 死锁本身不致命，重点是【消除发生的模式】
定位:  错误日志里的 "deadlock detected" 段（含两个事务的语句、持锁、等锁）
       加 log_lock_waits = on 可记录长时间等锁的语句（辅助分析）
消除模式三招:
  ① 统一多表/多行加锁顺序（业务层排序后加锁；批量更新按主键升序分批）
  ② 缩小事务，减少同时持有的锁（事务里不要放 RPC / 不要放用户交互）
  ③ WHERE 条件补索引 —— 没索引时 PG 会因为"扫描过的行都要加锁"而大面积加锁，
     两个事务扫同一批行的不同顺序就会互相等 → 经典无索引死锁
     ★但要说明: PG 没有 MySQL 的"间隙锁(gap lock)"，不会把行锁放大成范围锁，
       它的死锁主要来自"多行加锁顺序不一致"，机制与 InnoDB 不同
```

### 三、DDL 连锁阻塞（对应 MySQL 的 MDL 事故）

```text
现象:  ALTER TABLE 一直等（wait_event='relation' / Lock:relation）
       之后该表【所有新查询】全部排在它后面 —— 典型连锁事故

根因（PG 的锁队列是"先到先得 + 冲突就排队"，且后来者不会插队）:
  DDL 需要 ACCESS EXCLUSIVE 锁（最强锁，与所有锁冲突）
  → 若表上有一个长查询/长事务正持有 ACCESS SHARE
  → DDL 排队等待
  → 之后来的普通 SELECT 也要拿 ACCESS SHARE，但它不与"已排队的 DDL"兼容
  → 全部排在 DDL 后面（即使它与当前持锁者兼容）← 这就是连锁雪崩
  PG11+ 的优化: 检测到"后面有更强锁在排队"时，可以让后来的弱锁请求饿死/让步，
  缓解了一部分，但长事务 + DDL 的组合同样会卡住

定位:
  SELECT pid, locktype, relation::regclass, mode, granted, state,
         wait_event_type, now()-xact_start AS xact_age
  FROM pg_locks l JOIN pg_stat_activity a USING (pid)
  WHERE relation = 'your_table'::regclass;

解决:  杀掉长事务 → DDL 自动继续
预防:  DDL 前查 pg_stat_activity 确认无长事务 + 低峰执行；
      用 lock_timeout 让 DDL 快速失败而不是无限排队；
      大表变更优先用 CREATE INDEX CONCURRENTLY / ALTER ... 的轻量路径；
      第三方在线变更工具（pg_repack / pg_online_schema_change）
```

### 四、三类故障的共同根源

```text
              ┌────────────────────────────────────────┐
              │    "该结束的事务没结束"                  │
              └────────────────────────────────────────┘
        ┌──────────────────┼──────────────────┐
   行锁堆积            死锁               DDL 连锁
   长事务不放行锁   加锁顺序不一致     长事务持有旧表锁
                                     DDL 排队 → 全表排队
→ 所以锁类监控的第一对象永远是【长事务清单】：
  SELECT pid, state, now()-xact_start AS age, left(query,60)
  FROM pg_stat_activity
  WHERE xact_start IS NOT NULL AND now()-xact_start > interval '60 seconds'
  ORDER BY age DESC;
  尤其是 state='idle in transaction' —— PG 里最危险的状态
```

**面试收束：** 三类锁故障一个共同根源——**"该结束的事务没结束"**；PG 与 MySQL 的两个关键差异必须说清：**① PG 默认没有锁等待超时，等锁会无限挂住，必须先看 `wait_event_type='Lock'` 而不是等应用报错；② PG 没有间隙锁，死锁源于多行加锁顺序而非范围锁放大**；最加分的两点：**`pg_blocking_pids()` 一行定位阻塞链**，以及 **`idle in transaction` 是 PG 最危险的状态（既持锁又拖住 VACUUM 的 xmin horizon）**。

---

## Q11. OOM、崩溃恢复慢与 XID 回卷

**问题：** 实例被 OOM Kill 怎么排查？崩溃恢复为什么慢？重启后的连接风暴怎么治？XID 回卷是什么？

**答案：**

### 一、OOM Kill（进程被系统杀掉）

```text
定位:  dmesg -T | grep -i "killed process"   ← 确认是内核 OOM Killer 干的
       journalctl -k | grep -i oom
       PG 侧线索: 日志里 "server process was terminated by signal 9: Killed"

内存总账（PG 内存 = 五笔账相加，比 MySQL 多一笔"备份/维护"）:
  ① shared_buffers                  → 物理内存的 25%（《02》）
  ② max_connections × 每连接私有内存 → temp_buffers(8MB) + catalog_cache + 会话状态
  ③ work_mem 的爆炸项（最大风险）    → work_mem × 算子节点数 × 并行度 × 并发数
     ★ 这是 PG 最常见的 OOM 原因（见 Q2 的三重乘法）
  ④ maintenance_work_mem × autovacuum_max_workers
     → 默认 64MB × 3 = 192MB，但大表建索引/手动 VACUUM 时会瞬时拉高
  ⑤ 其他: wal_buffers(≤16MB) + 大对象的 TOAST 解压 + 排序结果 + JIT 编译内存
  五笔账之和 > 物理内存（或容器 memory limit）→ 高峰期被 OOM

解决:
  容器环境 memory limit 必须与 PG 配置匹配（limit 内留 10~20% 余量）
  别盲目调大 max_connections（一连接一进程，成本线性增长）
  用 pgbouncer 把"应用连接数"与"数据库进程数"解耦
  ★ work_mem 一定要按并发 × 节点 × 并行度算总账，只对热点语句 SET LOCAL 临时调大
```

### 二、崩溃恢复慢（重启十分钟起不来）

```text
根因:  恢复 = startup 进程从 checkpoint 记录的 redo LSN 开始，重放之后的所有 WAL
       → 恢复时间 ≈ 需要重放的 WAL 量 + 重放后要刷的脏页量
       两个加剧因素:
         ① checkpoint_timeout 调得太大 / max_wal_size 太大 → 积攒更多待重放 WAL
         ② checkpoint 期间被中断（频繁崩溃）→ 每次都要从头重放很长一段
       另外: PG 的 WAL 重放是【单进程串行】的（不像 MySQL 有并行复制），
             大实例恢复慢是天生短板，只能靠控制 checkpoint 间隔来压制

预防:
  checkpoint_timeout 与 max_wal_size 要匹配写入量
  （max_wal_size 不是越大越好！越大 = 崩溃后要重放的 WAL 越多 = 恢复越慢）
  监控 checkpoint 频率: pg_stat_checkpointer.num_timed 与 num_requested
  减少 FPW: 调大 checkpoint 间隔反而增加 FPW 风险；wal_compression=on 降低 WAL 体积

加速:  恢复本身不可并行；能做的是缩短"需要重放的距离"。
      重启后的性能恢复靠 OS cache 自然预热（PG 没有 MySQL 的 ib_buffer_pool 热页清单，
      PG15 起有 pg_prewarm 扩展，可手动/自动预热关键表）
```

### 三、连接风暴（重启后雪崩）

```text
现象:  PG 重启或抖动 → 应用瞬间全部重连（每个连接 fork 一个进程）
       → 进程数暴增、内存暴涨、认证与初始化 CPU 飙升
       → 响应变慢 → 更多超时重连 → 二次风暴（恶性循环）

解决:
  应用连接池配重连退避（指数退避 backoff）
  前置 pgbouncer 做连接数硬限流（session / transaction / statement 三种池化模式，
    transaction 模式最省连接但要注意 prepared statement 的兼容性）
  max_connections 与 pgbouncer 的 pool_size 分开规划；
  idle_session_timeout / idle_in_transaction_session_timeout 及时回收
  PG14+ 支持 client_connection_check_interval，客户端断开后可及时释放后端
```

### 四、XID 回卷（PG 独有、MySQL 完全没有的"停机级"故障）

```text
原理:  事务 ID 是 32 位，约 21 亿（2^31）就回卷。
       PG 用"xmin 比较"判断可见性，一旦回卷，旧事务会被误判为"未来事务"→ 数据消失
       保护机制: 当 age(datfrozenxid) 超过 vacuum_freeze_max_age（默认 2 亿）时，
                强制 autovacuum 做冻结（把旧元组标记为 FrozenXID）；
                接近 20 亿时数据库会主动拒绝新命令：
                "database is not accepting commands to avoid wraparound data loss"

监控（必配告警）:
  SELECT datname, age(datfrozenxid) AS xid_age,
         round(100.0*age(datfrozenxid)/2000000000, 2) AS pct_of_limit
  FROM pg_database ORDER BY xid_age DESC;
  → 超过 50% 就要介入，超过 80% 是紧急事故

根因与治理:
  ① 长事务/长 Vacuum 阻塞: 有比 oldest xmin 更老的事务在跑，冻结无法推进
     → 杀长事务（idle in transaction 是头号元凶）
  ② 复制槽长期 inactive: 备库不消费，主库无法回收旧 xmin
     → 清理失效槽
  ③ autovacuum 跟不上: 大表多、max_workers 少、cost_limit 低
     → 调 autovacuum 参数 / 手动 VACUUM FREEZE 关键表
  ★这是 PG 运维里唯一"不做就必然出事"的维护项，比表膨胀严重得多
```

**面试收束：** 可用性故障一句话——**OOM 是"内存账没算平"（PG 里 work_mem 的三重乘法是第一嫌疑），恢复慢是"WAL 待重放量太大"（checkpoint/max_wal_size 的债，且 PG 的 redo 单进程串行），连接风暴是"客户端重连没有刹车"**；PG 特有的压轴考点：**XID 回卷**——MySQL 完全没有这个问题，而 PG 处理不当会直接拒绝服务，所以 **`age(datfrozenxid)` 是必须配告警的第一维护指标**；三个加分细节：`pg_prewarm` 预热、`client_connection_check_interval` 释连接、`max_wal_size` 不是越大越好。

---

## Q12. 误删恢复与一页速查

**问题：** 误删数据/误 UPDATE 的恢复手段优先级？线上故障的"现象 → 第一动作"速查表？日常告警基线怎么定？

**答案：**

### 一、误删恢复三板斧（PG 没有 undo，所以手段与 MySQL 不同）

```text
第一动作: 立即止血写库！
  ALTER SYSTEM SET default_transaction_read_only = on;  -- 最快的一刀（新会话只读）
  SELECT pg_reload_conf();      -- 或用 pg_ctl 立即把库切成只读
  别慌张做"补救式"操作 —— 二次写入会让恢复更难（覆盖 WAL、推进 xmin）

① 延迟备库（delayed standby，recovery_min_apply_delay = '30min'）★优先级最高
   直接从备库取误删前数据，分钟级恢复
   ← 生产核心库的标配保险，必须在出事前就配好
   注意: 延迟回放会让备库的 xmin 滞后，主库的 VACUUM 会被拖住（要权衡延迟时长）

② 全量备份 + WAL 回放（PITR）★真正的兜底
   pg_basebackup 全备 + 连续 WAL 归档（pgBackRest / barman / WAL-G 是标准组合）
   恢复到误操作前一刻:
     recovery_target_time = '2026-12-09 10:29:00+08'
     recovery_target_action = 'promote'      -- 或 pause 起来先核对
     restore_command = '...'                 -- 取归档 WAL
     建 recovery.signal 后启动
   恢复完导出误删的行 → 再导入生产（不要直接把生产切过去）

③ 逻辑解码/扩展补救（没有"闪回"，只能近似）
   - pg_dirtyread 扩展: 读未被 VACUUM 回收的 dead tuple（窗口极短，VACUUM 后失效）
   - 逻辑解码（test_decoding / wal2json）回放 WAL 找到旧值
   - pg_rewind 只用于"主备角色修复"，不能用来恢复数据
   ★PG 没有 MySQL 的 binlog2sql/MyFlash 那种成熟闪回，所以【备份 + PITR 是唯一可靠路径】
     这也是 PG 运维必须提前建好备份体系的原因

预防:
  - 权限收敛（业务账号不给 DELETE/UPDATE 权限，走接口层）
  - 审核平台拦截无 WHERE 的 UPDATE/DELETE
  - 危险操作先 SELECT 确认再事务包裹执行（PG 的 DDL/DML 都在事务里，可 ROLLBACK）
  - 核心库必配延迟备库 + WAL 归档监控（pg_stat_archiver.failed_count）
```

### 二、一页速查（现象 → 第一动作）

```text
应用报连接不上/连接数打满  → pg_stat_activity 看 state 分布 → 杀 idle in transaction / 上 pgbouncer
接口突然变慢                → pg_stat_activity 看 wait_event → pg_stat_statements TOP → EXPLAIN
报"等锁"/接口挂住不返回     → pg_blocking_pids(pid) 找阻塞源 → pg_cancel_backend（PG 不会超时！）
DDL 卡住、全表查询排队      → pg_locks 查 ACCESS EXCLUSIVE 排队 → 杀长事务
主备延迟大                  → pg_stat_replication 看 replay_lsn 差值 → 查大事务/长事务
备库磁盘告警                → 先查 pg_replication_slots 与归档器（不是删 WAL！）
实例 OOM 重启               → dmesg 确认 → 五笔内存账（work_mem 三重乘法优先查）
XID 年龄告警                → age(datfrozenxid) → 杀长事务 + VACUUM FREEZE
表异常大/查询变慢           → n_dead_tup 比例 → autovacuum 调优 / pg_repack
误删数据                    → 立刻只读！延迟备库 / 备份+PITR（PG 无闪回）
```

### 三、日常告警基线（三层）

```text
硬告警（正常恒"无"，出现即告警）:
  wait_event_type='IO' 持续出现（磁盘瓶颈，PG 里替代 MySQL 的 pending>0）
  wait_event_type='Lock' 持续出现 + 存在 > 60s 的事务
  pg_stat_replication 为空 / replay_lag 持续增长（复制中断）
  pg_stat_archiver.failed_count 增长（归档失败，WAL 会堆满磁盘）
  age(datfrozenxid) > 10 亿（XID 回卷，PG 独有的停机级风险）
  死锁次数（pg_stat_database.deadlocks）持续增长

阈值告警:
  命中率 ≥ 99% | 连接数 < 80% max_connections | 事务回滚率 < 5%
  n_dead_tup/(n_live_tup+n_dead_tup) < 20%
  pg_stat_checkpointer.num_requested / (num_timed+num_requested) < 50%
  磁盘使用率 < 75%（预警）/ 85%（告警）

趋势告警（突然变化 = 事故前兆）:
  tup_returned 暴涨（全表扫描，Q9）| temp_bytes 暴涨（work_mem 不足）
  wal_bytes 暴涨（大事务/批量写）| seq_scan 增长且 idx_scan 下降（索引失效）
  sessions 陡增 + sessions_fatal（连接风暴）
```

**面试收束：** 这三块合起来就是 PG DBA 日常的骨架——**误删恢复按"延迟备库 > PITR > 逻辑补救"的优先级，且 PG 没有可靠的闪回，所以备份与归档必须在出事前建好**；速查表的价值是**把"先止血再定位"固化成第一动作**，PG 版还多两条专属动作：**等锁不会超时（先查 `pg_blocking_pids`）、磁盘满先查复制槽（绝不 rm pg_wal）**；告警基线的分层心法：**恒无的是硬告警、有健康线的是阈值告警、平稳是常态的是趋势告警**，再加 PG 独有的一条 **XID 年龄**——它是唯一"不做就必然宕机"的维护红线。

---

## 速查卡

```text
问: SQL 优化流程?           → 定位→索引→改写→参数→架构五级阶梯；用 EXPLAIN 的 rows/Buffers/临时文件三项验证
问: shared_buffers 给多少?   → 物理内存 25%（不是 MySQL 的 60%~75%），余量留给 OS cache
问: work_mem 能调大吗?       → 不能盲目！风险 = 单份 × 算子节点数 × 并行度 × 并发数（三重乘法）
问: 参数四件套?              → max_connections 靠连接池 | shared_buffers 25% | work_mem 克制 | random_page_cost SSD→1.1
问: 监控指标优先级?          → 可用性 > 复制 > 缓存 > 维护(死元组/XID) > 资源；P0 告警配 runbook
问: 硬告警盯什么?            → wait_event='IO'/'Lock' 持续 | 命中率<99% | 复制中断 | 归档失败 | XID 年龄
问: 磁盘空间告警怎么办?      → 先查复制槽与归档器（绝不 rm pg_wal）→ 再治表膨胀 → 临时文件查 work_mem
问: CPU 100% 排查树?         → 先止血 → 先看 wait_event（在算还是在等）→ pg_stat_statements TOP → EXPLAIN
问: 两个必会公式?            → 命中率 = blks_hit/(blks_hit+blks_read) ≥99% | PG 写侧看 wal_bytes 与 wal_sync_time（无合并比）
问: PG 有流量字节指标吗?     → 没有！用 tup_returned/tup_fetched/rows/temp_bytes 代理；tup_returned≫tup_fetched = 全表扫
问: 三类锁故障共同根源?      → "该结束的事务没结束"；第一动作 pg_blocking_pids(pid)；PG 等锁不会超时
问: PG 最大的维护红线?        → XID 回卷（age(datfrozenxid)，2^31 归零→拒服务），MySQL 没有这个问题
问: 误删数据恢复优先级?      → 立刻只读！延迟备库 > 备份+PITR > 逻辑补救（PG 无可靠闪回，备份必须提前建好）
```

一句话：**优化走阶梯、参数对硬件（shared_buffers 25% + work_mem 克制）、监控盯 wait_event 与命中率、磁盘先查复制槽、故障先止损再定位——PG 与 MySQL 的方法论同构，但四个参数/机制绝不可照抄：shared_buffers 比例、work_mem 三重乘法、无字节流量指标、无 undo 闪回。**

