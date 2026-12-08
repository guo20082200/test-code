# MySQL 性能优化和监控面试题（含答案）

> 索引原理与 EXPLAIN 细节见《01-MySQL索引知识点合集》；Buffer Pool / redo / checkpoint 的参数背景见《02-mysql存储引擎》《03-MySQL的日志体系》；分库分表架构调整见《06-MySQL分库分表》。

## 目录

1. Q1. 性能优化方法论
2. Q2. 参数调优清单
3. Q3. 监控体系
4. Q4. 磁盘与容量规划
5. Q5. 场景题三连
6. Q6. 数据目录与系统文件
7. Q7. InnoDB data 与 Buffer Pool 指标
8. Q8. 监控面板实操要点
9. Q9. Traffic 网络流量指标
10. Q10. 锁与阻塞类故障排查
11. Q11. OOM 与崩溃恢复慢
12. Q12. 误删恢复与一页速查

## 问题索引

| 编号 | 问题 | 关键词 |
|---|---|---|
| [Q1](#q1-性能优化方法论) | 一条 SQL 从慢到快的完整优化流程？批量操作怎么优化？ | EXPLAIN、逐级升级、批量合并、LOAD DATA |
| [Q2](#q2-参数调优清单) | 核心参数怎么调？为什么 buffer/sort/join 参数不能盲目调大？ | buffer_pool、io_capacity、per-session 内存 |
| [Q3](#q3-监控体系) | 哪些指标必须监控告警？performance_schema / sys 怎么用？ | QPS/TPS、命中率、延迟、sys 库 |
| [Q4](#q4-磁盘与容量规划) | 磁盘选型对 MySQL 的影响？三种日志的 IO 模式差异？空间告警怎么紧急处理？ | IOPS、顺序/随机写、binlog 清理 |
| [Q5](#q5-场景题三连) | CPU 100% 排查树？从库磁盘满但 binlog 必须保留？千万级流水表容量规划？ | 排查树、紧急止损、归档设计 |
| [Q6](#q6-数据目录与系统文件) | datadir 里都有什么文件？三类日志在哪？为什么整表一个 .ibd？ | datadir 布局、ibdata1/mysql.ibd、系统库 |
| [Q7](#q7-innodb-data-与-buffer-pool-指标) | InnoDB 磁盘 IO 指标怎么读？命中率和合并比怎么算？哪些变量是硬告警？ | Innodb_data_*、pending、命中率、合并比 |
| [Q8](#q8-监控面板实操要点) | DBeaver 六面板哪些可用哪些是坑？连接指标怎么对账？空面板怎么替代？ | Sessions、Threads_*、弃用表、替代方案 |
| [Q9](#q9-traffic-网络流量指标) | Traffic 指标怎么读？为什么 Traffic ≠ 网卡流量？出方向暴涨说明什么？ | Bytes_sent/received、In/Out 比值、QPS 对照 |
| [Q10](#q10-锁与阻塞类故障排查) | 行锁等待堆积、死锁、MDL 连锁阻塞怎么排查？共同根源是什么？ | innodb_lock_waits、DEADLOCK 段、MDL |
| [Q11](#q11-oom-与崩溃恢复慢) | 实例被 OOM Kill 怎么算内存总账？崩溃恢复为什么慢？连接风暴怎么治？ | dmesg、内存账、checkpoint age、重连退避 |
| [Q12](#q12-误删恢复与一页速查) | 误删数据的恢复手段优先级？故障第一动作速查表？告警基线怎么定？ | 延迟从库、PITR、闪回、告警基线 |

## 考点导览（追问链 → 题目）

1. 性能优化方法论：SQL 优化逐级升级流程、批量操作 → Q1。
2. 参数调优清单：连接数/buffer pool/io capacity/session buffer → Q2。
3. 监控体系：核心指标、告警配置、performance_schema/sys → Q3。
4. 磁盘与容量规划：IOPS、日志 IO 模式、空间告警 → Q4。
5. 场景题：CPU 100%、从库磁盘满、千万级流水表 → Q5。
6. 数据目录与系统文件：datadir 布局、三类日志落盘位置、.ibd 聚簇设计 → Q6。
10. 锁与阻塞故障：行锁堆积、死锁消除模式、MDL 连锁事故 → Q10。
11. 可用性故障：OOM 内存总账、崩溃恢复慢、连接风暴 → Q11。
12. 数据安全与速查：误删恢复优先级、一页速查表、告警基线 → Q12。
7. 监控指标实操：Innodb_data_* / Buffer Pool 全变量、命中率与合并比 → Q7。
8. 监控面板踩坑：DBeaver 六面板可用性、连接变量对账、空面板替代 → Q8。
9. Traffic 网络流量指标：计数机制、统计范围边界、In/Out 比值判读 → Q9。

---

## Q1. 性能优化方法论

**问题：** 一条 SQL 从慢到快的完整优化流程是什么？每一级升级的决策依据？批量 INSERT/UPDATE 怎么优化？

**答案：**

### 一、逐级升级的优化阶梯（决策依据：代价从低到高）

```text
第0级 定位:   慢查询日志/slow log 抓 TOP SQL → EXPLAIN 看执行计划
第1级 索引:   缺索引补索引 / 联合索引调顺序 / 覆盖索引消回表
              依据: type 是 ALL/index → 先想索引 (改动最小收益最大)
第2级 SQL改写: select * 瘦身 / 深分页改游标 / 大 IN 拆批 / join 改写
              依据: 索引已最优, 但 SQL 写法让优化器没得选
第3级 参数:   buffer pool / io_capacity 等 (见 Q2)
              依据: 多条 SQL 共同反映资源不足 (命中率低/刷脏频繁)
第4级 架构:   读写分离 → 缓存 → 分库分表 (见《06》Q1 的五级台阶)
              依据: 单机资源天花板, 单点优化已无解
原则: 逐级升级, 上一级没做透不谈下一级 —— "一上来就分库分表"是反面答案
```

每一步都要**量化验证**：优化前后的执行时间、扫描行数（rows）、Buffer Pool 命中率对比，没有 before/after 数据的优化等于没做。

### 二、批量操作优化

```text
INSERT:
  ✗ for 循环单条 INSERT 1000 次 (1000 次网络往返 + 1000 次事务提交)
  ✓ INSERT INTO t VALUES (...),(...),(...)  合并 (一次往返, 一个事务)
  ✓ 超大批次再切片: 单语句控制在 1~5MB/500~1000 行, 避免超 max_allowed_packet
    和单个过大事务

批量 UPDATE (大事务拆小):
  ✗ 一条 UPDATE 改 500 万行 → 巨大事务: undo 暴涨/binlog 一次性写/主从延迟尖刺
  ✓ 按 id 分批: UPDATE ... WHERE id BETWEEN a AND b LIMIT 2000
    循环执行, 每批独立提交, 批间 sleep 释放资源 —— 让主从延迟和 IO 有喘息

LOAD DATA:  真正的海量导入 (百万行级文件)
  直接绕过 SQL 层解析, 从文件按行装载, 比 INSERT 快一个数量级
  配套: 导入前删二级索引导完再建 / UNIQUE_CHECKS=0 (在可控前提下)
```

**面试收束：** 方法论一句话——**"定位 → 索引 → 改写 → 参数 → 架构"五级阶梯逐级升级，每级用数据验证**；批量操作一句话——**"合并减少往返、分批控制事务大小"，两件事方向相反但目的一致：把总代价压到最低的同时别让单笔事务大到失控**。

---

## Q2. 参数调优清单

**问题：** 连接数、`innodb_buffer_pool_size`、`innodb_io_capacity`、会话级 buffer 各怎么调？为什么 sort_buffer_size/join_buffer_size 不能盲目调大？

**答案：**

### 一、全局参数四件套

```text
max_connections (默认 151):
  公式参考: 连接数 ≈ 核数*2 + 磁盘数, 生产 500~1000 常见
  重点不是调大而是: 连接池复用(应用端) + max_execution_time 杀长查询
  连接打满的根因通常是慢查询堆积, 调大 max_connections 只是放大风险

innodb_buffer_pool_size:
  经验: 专用 DB 服务器给物理内存的 60%~75%
  依据: 留 25%+ 给 per-session 内存/连接开销/OS 文件系统缓存
  8.0 支持在线动态调整 (innodb_buffer_pool_size 直改)
  验证: 命中率应 > 99% (Innodb_buffer_pool_read_requests 对比 reads)

innodb_io_capacity / _max:  告诉 InnoDB 磁盘的真实能力
  SSD: 2000~10000 / NVMe: 10000~50000
  调太低 → 刷脏太保守 → 脏页积压 → checkpoint 前移受阻(见《03》Q3 毛刺)
  调太高 → 刷脏激进抢占业务 IO

innodb_max_dirty_pages_pct:  脏页比例水位 (默认 90, 建议适当下调如 75)
  触发主动刷脏的阈值, 与 redo 水位机制(75%/90%)配合治理写入毛刺
```

### 二、会话级 buffer 为什么不能盲目调大（必考）

```text
sort_buffer_size / join_buffer_size / read_rnd_buffer_size:
  分配时机: 需要排序/join 的会话在用到时才分配
  致命点:  是 PER-SESSION 的 —— 每个并发连接独立一份
算术: sort_buffer 调到 32MB × 500 并发连接同时排序 = 16GB 内存瞬时需求
      → OOM 或 swap, 性能不升反降
正确做法: 保持默认(256KB~2MB 级别), 只对确认的复杂排序会话
         SET SESSION 级临时调大 (用完即释放)
```

**面试收束：** 参数调优一句话——**全局参数"对齐硬件"（buffer pool 对内存、io_capacity 对磁盘），会话参数"克制"（per-session 乘以并发数再算总账，默认值往往是对的）**；最加分的一句：连接数打满、内存吃紧的根因通常是慢 SQL，调参数是治标，治本回到 Q1 的 SQL 优化。

---

## Q3. 监控体系

**问题：** MySQL 的核心监控指标清单？哪些告警必须配、误报怎么治理？performance_schema / sys 库有哪些常用排查语句？

**答案：**

### 一、核心指标清单（按优先级）

| 类别 | 指标 | 采集来源 |
|---|---|---|
| 可用性 | 存活探测、连接数/max_connections 比例 | mysqld ping、`SHOW STATUS` |
| 吞吐 | QPS、TPS（Com_select/Com_insert... 差值） | `SHOW GLOBAL STATUS` |
| 慢查询 | 慢查询数趋势、TOP SQL | slow log + pt-query-digest |
| 缓存 | Buffer Pool 命中率（>99%）、脏页比例 | `SHOW ENGINE INNODB STATUS` |
| 复制 | 主从延迟（pt-heartbeat）、复制线程状态 | `SHOW REPLICA STATUS`（见《04》Q3） |
| 资源 | 磁盘 IO 利用率/延迟、磁盘剩余容量、CPU | OS 层（node_exporter） |
| 日志 | error log 错误关键字、锁等待/死锁次数 | error log、`SHOW ENGINE INNODB STATUS` |

### 二、告警配置与误报治理

```text
必须配的告警 (P0-P1):
  实例宕机 / 连接数 >85% / 磁盘 >85% 且增速异常
  复制中断(Slave_SQL_Running=No) / 延迟超阈值 / 死锁激增
误报治理三板斧:
  ① 阈值分级: 预警(75%)与告警(90%)分开, 告警才叫人
  ② 持续时间条件: "CPU>90% 持续 5 分钟"而非瞬时值 (吸收尖刺)
  ③ 告警归因: 每条告警必须能落到处置 runbook, 连续一周无人理的告警要么降噪要么删掉
```

### 三、performance_schema / sys 常用语句

```text
谁在消耗资源:   SELECT * FROM sys.session           (比 processlist 多开销/事务信息)
最耗 IO 的表:   SELECT * FROM sys.schema_table_statistics
                ORDER BY rows_fetched DESC LIMIT 10
最慢的 SQL 类型: SELECT * FROM sys.statement_analysis
                ORDER BY avg_latency DESC LIMIT 10  (聚合慢日志视角)
索引使用率:     sys.schema_unused_indexes            (下线索引依据)
锁等待现场:     sys.innodb_lock_waits                (谁等谁, 杀哪条)
未提交事务:     information_schema.innodb_trx        (长事务治理, 见《03》Q6)
```

**面试收束：** 监控一句话——**指标按"可用性 > 复制 > 缓存 > 资源"分级，P0 告警配 runbook**；误报治理的本质是**把告警从"事件通知"升级为"待办事项"**——每条告警都有归宿，没有归宿的告警就是噪音；sys 库是 performance_schema 的人话封装，五个视图（session/table_statistics/statement_analysis/unused_indexes/lock_waits）覆盖 90% 排查现场。

---

## Q4. 磁盘与容量规划

**问题：** 机械盘/SSD/NVMe 对 MySQL 的影响？redo/undo/binlog 的 IO 模式差异？磁盘空间告警的紧急处理？

**答案：**

### 一、磁盘选型的影响

```text
机械盘:  随机 IOPS ~200 → 只配当备份归档库, 在线库不可用
SSD:    随机 IOPS 万级   → 在线库底线配置
NVMe:   随机 IOPS 十万级, 微秒级延迟 → 高写入场景标配
影响的关键链路: 刷脏(随机写 16KB 页) / redo fsync(顺序但每事务一次)
             / doublewrite(写放大 x2) —— 《03》Q3 的毛刺问题
            本质上是磁盘能力与刷脏需求的匹配问题
```

### 二、三种日志的 IO 模式差异（呼应《03》Q1/Q3）

| | redo log | undo log | binlog |
|---|---|---|---|
| 写模式 | **顺序写**，循环覆盖 | 页内追加，随机分布在表空间 | **顺序追加**，写满换文件 |
| 读模式 | 崩溃恢复时顺序读重放 | 回滚/MVCC 按链随机读 | 追补/复制时顺序读 |
| 空间特征 | 固定环形，**不会撑盘** | 随长事务膨胀（可撑盘） | 随写入累积（**撑盘大户**） |
| IO 关键点 | fsync 延迟直接决定提交 RT | purge 时的后台随机 IO | 高峰期写入吞吐 |

记忆抓手：**redo 和 binlog 是"顺序写的朋友"（WAL 的根基），undo 和脏页是"随机写的负担"**——磁盘选型主要为后者买单。

### 三、磁盘空间告警的紧急处理

```text
判断优先级: 先确认谁在吃盘 (du 排查: binlog / undo / 数据文件 / 大表 / 日志)
binlog 是最常见元凶, 且能安全清:
  ① 首选: PURGE BINARY LOGS TO 'binlog.000xxx'
     (保留仍在被从库订阅/尚未同步的段, PURGE 前查 SHOW REPLICA STATUS)
  ② 检查 binlog_expire_logs_seconds 是否生效配置
不能删的: undo(膨胀是长事务问题, 见《03》Q6)、ibdata1(系统表空间只增不减)
紧急扩容/迁移:  在线扩盘 > 数据迁出 > 停机迁移 (最后手段)
治本: binlog 归档到对象存储 / 容量规划提前量 (Q5 场景三)
```

**面试收束：** 磁盘一句话——**在线库 SSD/NVMe 是底线，瓶颈常在"随机写"（脏页/undo）而顺序写（redo/binlog）是 MySQL 的设计红利**；空间告警的标准动作：**先定位吃盘者 → binlog 走 PURGE（保护从库订阅点）→ undo 治长事务 → 归档治本**，顺序不能反（盲目 rm binlog 文件会让从库断流）。

---

## Q5. 场景题三连

**问题：** ① 线上 CPU 100% 的完整排查？② 从库磁盘将满但 binlog 必须保留两天怎么办？③ 月度千万级新增流水表的容量规划与归档设计？

**答案：**

### 场景一：CPU 100% 排查树

```text
① 定位是谁:  SHOW PROCESSLIST / sys.session
             → 按 time 和 state 排序找长查询; 无慢查询但 CPU 高
             → 查 sys.statement_analysis (高频短查询聚合放大)
② 诊断为什么: 对 TOP SQL 逐条 EXPLAIN
             → type=ALL 全表扫 / rows 巨大 / filesort+temporary
③ 优化:      补索引/改写 SQL (走 Q1 阶梯 1~2 级), 灰度验证
④ 兜底止血 (优化生效前):
   - KILL 卡死会话;  业务降级(非核心查询下线)
   - 限流: 代理层限制并发/查询超时(max_execution_time)
   - 扩容只读实例分摊查询
⑤ 复盘: 加监控告警(慢查询数/CPU 持续水位), 慢 SQL 卡点进发布流程
答题要点: 先止血(KILL/降级/限流)再优化, 展示"稳定优先"的优先级意识
```

### 场景二：从库磁盘将满，但 binlog 必须保留两天

```text
先澄清约束: 为什么要保留两天? → 通常是从库重建/对账/审计需要
           → 从库上留着的是"拉过来的 relay log + 落地的 binlog"?

方案组合 (多管齐下):
① binlog 压缩: 8.0.16+ 复制链路支持 binlog 压缩传输;
   落盘历史 binlog 用 zstd 压缩归档(压缩比通常 5~10 倍), 需要时解压回放
② 异地/对象存储: 实时归档到 OSS/S3 (便宜 10 倍), 本地只留 1 天窗口
   保留两天的"承诺"由归档层兑现, 不必全靠本地盘
③ 重新评估保留策略与业务方对齐:
   两天是硬约束还是习惯值? 从库重建现在走"克隆插件/Xtrabackup 全备
   + GTID 自动定位"(见《04》Q8), 根本不依赖两天前的本地 binlog
   → 把"为什么留两天"打掉, 是最高优先级方案
④ 治理存量: relay log 自动清理(binlog_expire/relay_log_purge=ON)、
   binlog_row_image=MINIMAL 评估(减少行镜像体积)、错峰大事务减少峰值体积
答题框架: 压缩/归档是"空间换地方", 重估保留策略是"消灭需求本身"——后者最加分
```

### 场景三：月度千万级新增流水表的容量规划与归档设计

```text
容量推演 (先算账再决策):
  单行 200B × 1000 万/月 = 2GB/月 纯数据; 索引放大 x2~3 → 约 5~6GB/月
  一年 70GB+ —— 单表尚可扛(未到 Q1 的分层高线), 但要未雨绸缪
设计组合:
① 时间分区:  按 RANGE COLUMNS(create_time) 按月分区
   → 查询带时间条件自动分区裁剪; 归档 = DROP/PARTITION EXCHANGE 秒级完成
   → 注意: 分区表解决"管理与清理", 不解决单机容量 (与《06》Q1 呼应)
② 冷热分离:  热数据(3 个月内)在线; 3 个月前按月归档到归档库/对象存储
   归档作业用 pt-archiver 限速搬移, 不影响在线库
③ 索引克制:  流水表只建高频查询索引(时间+账户), 避免写放大
④ 容量水位:  磁盘按"18 个月增长 + 峰值冗余 x2"规划, 配 >75% 告警(Q4)
答题要点: 先亮算术(数据量/索引放大/年增量), 再给"分区+归档"组合,
         展示"规划先于扩容"的容量意识
```

**面试收束：** 场景题通用框架——**先止损（KILL/降级/限流）→ 再定位（监控/EXPLAIN）→ 后根治（优化/架构/消灭需求）**；三个场景各有灵魂一问：CPU 题考"止血优先于优化"，磁盘题考"消灭需求优于满足需求"，容量题考"算术先行、分区归档组合"——面试官考的不是背方案，是优先级判断力。

---

## Q6. 数据目录与系统文件

**问题：** datadir 里都有什么文件？三类日志的落盘位置？为什么 InnoDB 整表一个 .ibd 而不是数据索引分离？系统自带四个库各管什么？

**答案：**

### 一、数据目录布局（8.x）

```text
datadir 怎么查:  SELECT @@datadir;
/var/lib/mysql/
├── ibdata1                 # 系统表空间: change buffer 等内部结构 (8.0.20+ 双写已移到 .dblwr)
├── mysql.ibd               # ★ 数据字典: 8.0+ 全部元数据在这 (8.0 之前是 .FRM 文件)
├── undo_001 / undo_002     # ★ undo 表空间 (回滚 + MVCC)
├── #innodb_redo/           # ★ redo 目录: 32 个 #ib_redoN 文件 (8.0.30+)
├── binlog.00000N + binlog.index   # ★ binlog 及其索引清单
├── ib_buffer_pool          # 热页清单 (重启预热, 见 Q7 的 dump/load)
├── auto.cnf                # server UUID (复制用, server_id 的孪生)
├── test/xxx.ibd            # ★ 每张业务表一个表空间文件 (innodb_file_per_table)
└── *.pid / ca.pem ...      # 进程号 / SSL 证书
```

三类核心日志的落盘位置与丢失后果（呼应《03》Q1）：

| 日志 | 位置 | 丢失后果 |
|---|---|---|
| redo log | `#innodb_redo/` | 断电丢已提交事务 |
| undo log | `undo_001/002` | 无法回滚、MVCC 断链、长事务撑盘 |
| binlog | `binlog.*` | 主从断、无法 PITR |

### 二、为什么整表一个 .ibd（聚簇索引的设计红利）

```text
MyISAM:  .MYD 数据 + .MYI 索引分离, 索引叶子存数据文件的物理地址 (回表跨文件)
InnoDB:  主键树叶子直接存整行 (索引即数据); 二级索引叶子存主键值
好处:
  ① 局部性: 主键相邻的行物理相邻, 范围扫描 = 顺序读 (命中率红利的根源)
  ② 一表一文件: 备份/迁移/DROP 直接删文件
  ③ 崩溃恢复以表空间为原子单位, 无需跨文件同步
代价: 主键越长二级索引越大; 随机主键 (UUID) 导致页分裂 —— 自增主键最佳实践
     (呼应《02》Q1)
```

### 三、系统自带四库的记忆法

| 库 | 性质 | 一句话 |
|---|---|---|
| mysql | 真实表（mysql.ibd） | 管"谁能进来"——权限与账户 |
| information_schema | 内存视图（只读） | 管"有什么东西"——数据字典入口 |
| performance_schema | 内存引擎真实表 | 管"跑得怎么样"——运行时性能数据之源 |
| sys | 视图集合 | 前两者的翻译官（人话封装） |

**面试收束：** 一句话分层——**"数据字典（mysql.ibd）+ 三类日志（redo 目录/undo_00x/binlog.*）+ 一表一 ibd"构成 8.x 的磁盘全景**；.ibd 整表存放的本质是"索引即数据"的聚簇设计，代价由自增主键买单；四系统库按"谁能进来/有什么/跑得怎样/翻译官"记忆。

---

## Q7. InnoDB data 与 Buffer Pool 指标

**问题：** `Innodb_data_*` 系列怎么解读？Buffer Pool 命中率和写合并比怎么算？哪些变量是硬告警信号？

**答案：**

### 一、指标所处的 IO 层次

```text
SQL 层:    客户端查询
               │
缓存层:    Buffer Pool ← read_requests(逻辑读)
               │ 未命中
页层:      Innodb_pages_read / written (页, 16KB)
               │
文件IO层:  Innodb_data_read / written (字节) ← 本指标
               ↓
磁盘:      Innodb_data_fsyncs (落盘保证)
只统计表空间数据文件(.ibd); redo 有独立计数器(Innodb_log_writes/os_log_written)
```

### 二、核心变量与解读优先级

| 变量 | 含义 | 判读 |
|---|---|---|
| `data_read / data_written` | 累计读/写字节 | written 含 doublewrite 放大，**写 > 读是常态** |
| `data_reads / writes` | 累计次数 | 单次均读 ≈16KB 为正常单页读，**明显偏大 = 预读/全表扫** |
| `data_fsyncs` | 落盘次数 | 与 writes 的比值 = 写合并程度 |
| `data_pending_reads/writes/fsyncs` | **瞬时排队数** | **正常恒为 0，持续 > 0 = 磁盘瓶颈硬告警** |

组合速查：

| 组合 | 判断 |
|---|---|
| data_read 高 + 命中率低 | Buffer Pool 太小 → 加内存 |
| data_read 高 + 命中率正常 | 预读/全表扫描 → 查执行计划 |
| data_written 高 + pending=0 | 正常写入负载 |
| data_written 高 + pending 增长 | 磁盘瓶颈 → 调 io_capacity / 升级存储 |

### 三、两个必会公式（读看命中率、写看合并比）

```text
命中率 = 1 − Innodb_buffer_pool_reads(物理读) / Innodb_buffer_pool_read_requests(逻辑读)
  判定: ≥99% 健康 | 95~99% 偏低考虑加内存 | <95% 异常

合并比 = Innodb_data_fsyncs / Innodb_data_writes   (倒数更直观: 每次fsync承载写数)
  判定(看倒数): >10 很好 | 3~10 正常 | <3 合并差 | <1 每写必刷查 flush_method
  注意: 双1 时 redo 提交的 fsync 不可合并, 低负载下瞬时值波动正常, 看趋势
```

### 四、Buffer Pool 全变量监控优先级

```text
最高(硬告警):  pages_dirty 持续偏高 → 刷脏跟不上, 查 io_capacity (呼应《03》Q3 毛刺)
              wait_free > 0        → 池满阻塞写入 (第二个硬告警)
              命中率 < 99%
中等:         read_ahead_evicted 增长 → 预读页没用就被挤出, 无效 IO
              pages_free 长期为 0    → 换页压力前兆
参考:         pages_data/total → 池使用率 <80% 够用
              dump/load_status → 重启预热状态 (ib_buffer_pool 的作用)
监控口诀: pending 报警、读看命中率(≥99%)、写看合并比(每次fsync>3笔)、总量看趋势
```

**面试收束：** 监控口径一句话——**pending 是"硬告警"（正常恒 0），读的方向用"命中率"衡量缓存回报，写的方向用"合并比倒数"衡量刷盘效率**；单次均读 16KB 是"健康单页读"的锚点，明显偏大就是预读/全表扫描的指纹；与《03》Q3 串起来：pending_writes 增长 = 刷脏追不上 = checkpoint 压力 = 写入毛刺的预警。

---

## Q8. 监控面板实操要点

**问题：** DBeaver 六个监控面板哪些可用、哪些是坑？连接指标（Sessions 面板与 Threads_* 变量）怎么对账？"空面板"该用什么替代？

**答案：**

### 一、六面板可用性总评

| 面板 | 数据源 | 可用性 | 结论 |
|---|---|---|---|
| Traffic | Bytes_sent/received 差分 | ✅ | 保留，盯出方向暴涨 |
| Queries | Com_select/insert... 差分 | ⚠️ 弱 | 只是次数温度计，分析走 digest（Q3） |
| InnoDB data | Innodb_data_read/written 差分 | ✅ | 保留，配 pending 硬告警（Q7） |
| Server Sessions | PROCESSLIST 按 Command 分组 | ✅ | 保留，盯 Sleep 泄漏/Query 突增 |
| InnoDB memory | `Innodb_mem_*` 三个变量 | ❌ **空面板** | 变量在 8.x 根本不存在，用 PS memory_summary 替代 |
| Key Efficiency | Key_reads/requests | ❌ 无意义 | MyISAM 键缓存命中率，全 InnoDB 下恒 0/0 |

**面试亮点：后两个面板是"踩坑题"**——InnoDB memory 期望的三个变量官方从未提供（照搬旧版命名）；Key Efficiency 不但对象错误（MyISAM），公式还带 `100 - (reads×100/requests)/3` 的历史瑕疵（照抄 phpMyAdmin，末尾除 3 无物理意义，且全 InnoDB 下分母为 0）。

### 二、Server Sessions 面板：Command 解码与曲线判读

```text
SELECT Command, count(*) FROM information_schema.PROCESSLIST GROUP BY Command

关键取值:
  Sleep    → 空闲连接, 应稳定在连接池大小; 持续增长不回落 = 连接泄漏
  Query    → 正在执行的语句 (含等锁的); 长期 > 核数×2 查慢 SQL
  Binlog Dump → 主库向从库推送线程, 数量 = 从库个数 (呼应《04》Q1)
语义陷阱: SELECT SLEEP(6) 也算 Query —— 语句在执行中就算, 哪怕内容是"睡觉"
```

### 三、与连接组状态变量对账（瞬时快照 vs 累计计数器）

```text
                     瞬时快照(面板/2s刷新)              累计计数器(只增)
              ┌──────────────────────────┐
PROCESSLIST   │ Sleep 4 + Query 1 + Daemon 1 = 6 │  Connections=25 (累计尝试)
              └──────────────────────────┘  Threads_created=6 (累计建线程)
   合计 6 − Daemon 1 = Threads_connected = 5   (当前连接总数)
   其中真正在跑 = Threads_running              (忙并发, ⊂ connected)
   历史峰值     = Max_used_connections         (判断 max_connections 够不够)
```

记忆：**看当下用 connected、看忙闲用 running、看历史峰值用 max_used、Connections 只回答"一生来过多少人"（与当前压力无关，这也是它和面板值差数量级的原因）**。

### 四、两个实操坑与替代方案

```text
坑1: information_schema.PROCESSLIST 已弃用 (8.4 每查必警告)
     根因: 旧表查询要拿全局锁(LOCK_thd_list), 高并发下采样本身制造抖动
     替代: performance_schema.processlist (8.0.22+ 无全局锁, 8 列同名平移)
     且视野更全 (能看到服务端内部线程)
坑2: SHOW PROCESSLIST 的 INFO 列截断 100 字符
     完整 SQL 用 SHOW FULL PROCESSLIST

"空面板"的替代三件套 (InnoDB memory 想看的内容):
  ① performance_schema.memory_summary_global_by_event_name  (内存逐项记账)
     → buf_buf_pool ≈ buffer_pool_size 是健康锚点
     → memory/mysys/KEY_CACHE 8MB = 全 InnoDB 下的无谓占用, 可调小 key_buffer_size
  ② information_schema.INNODB_BUFFER_POOL_STATS (池水位/脏页/HIT_RATE)
  ③ SHOW ENGINE INNODB STATUS 的 BUFFER POOL AND MEMORY 段 (字典/AHI 唯一官方视图)
```

**面试收束：** 面板实操一句话——**六面板里真正值得盯的是"Traffic 出方向、InnoDB data 的 pending、Sessions 的连接结构"，InnoDB memory 与 Key Efficiency 是 MyISAM/旧版时代博物馆展品**；两个进阶点最加分：`PROCESSLIST` 弃用根因是**全局锁采样抖动**（监控自身不能成为故障源）、连接指标**"瞬时快照 vs 累计计数器"两种视角的对账关系**——说出这两点，说明你真用监控排过障而不是只会看图。

---

## Q9. Traffic 网络流量指标

**问题：** Traffic 面板的两个曲线怎么来的？为什么 Traffic ≠ 网卡流量？`Bytes_sent` 暴涨说明什么？怎么区分查询变"多"还是变"重"？

**答案：**

### 一、定义与计数机制

```text
入方向 Bytes_received: 客户端发给服务器的字节 (SQL 文本、INSERT 数据体、协议包)
出方向 Bytes_sent:     服务器返回给客户端的字节 (结果集、元数据、协议开销)
一句话: 入方向看客户端提交压力, 出方向看结果集大小

计数链条 (面试常追问"曲线怎么画出来的"):
  MySQL 逐包原子累加 (事件驱动, 只增不减, 重启归零)
  → SHOW GLOBAL STATUS 返回累计值 (本身不做计算)
  → 监控端每秒读一次, 相邻两次相减 = 速率 → 画成 KB/s 曲线
要点: "差分/速率"是监控端二次加工的, 服务端只提供累计账本
```

### 二、统计范围边界：Traffic ≠ 网卡流量（必考）

```text
计入:  客户端/服务器协议层一切流量 (含监控轮询查询自身)
不计入:
  ① 复制流量 (binlog 传输走独立复制线程)
  ② 组复制/MGR 内部通信
  ③ X Protocol 33060 端口 (有独立 Mysqlx_bytes_received/sent)
差异大时先查复制带宽 —— 这是"Traffic ≠ 网卡流量"的第一原因
```

### 三、In/Out 比值与形态判读

| 形态 | 含义 | 排查方向 |
|---|---|---|
| 入高、出低 | 写入型负载（批量导入/ETL） | binlog/redo 压力、主从延迟（《04》Q3） |
| 出高、入低 | 读取型负载（大结果集/缺分页） | 慢查询找大结果集 SQL |
| **出突然暴涨** | 某查询开始返回海量数据（索引失效/WHERE 丢失）——**最常见事故信号，比 CPU 告警出现更早** | 先抓 slow log |
| 入突然暴涨 | 上游疯狂重试/bulk load/连接池泄漏重复提交 | 查应用行为 |
| 流量归零 | 断连/网络故障/实例挂 | 结合 Threads_connected |

经验法则：**OLTP 出/入比通常 2~10 倍，突然变成 100 倍，几乎必是大结果集查询**。

### 四、与 QPS 对照：区分"变多"还是"变重"

```text
QPS 涨、流量不涨   → 查询变"轻" (点查/缓存命中, 容量规划问题)
QPS 平、流量涨     → 查询变"重" (单条返回数据变多, SQL 质量问题)
两者同步平稳上涨   → 真实业务增长 (扩容问题)
```

### 五、独特价值与其他信号联动

```text
故障定位:  流量曲线的突变点往往就是事故起点, 对时间线定位极快
负载画像:  接手陌生库先看 In/Out 比值 —— 写入型/读取型/空闲, 30 秒定性
发现偷跑:  流量对不上业务量 = 有东西在消耗 (失控 agent/定时拉全表/忘关轮询)
          —— 其他指标很难发现"无人使用却在消耗", 这是 Traffic 最独特的价值
容量:      出方向逼近网卡带宽 (1Gbps ≈ 125MB/s) → 压缩协议 → 结果集瘦身
          → 读写分离 → 升级网络, 云数据库上它还是账单预览
```

### 六、诊断 SQL 与注意事项

```sql
-- 找大结果集 SQL (出方向暴涨的元凶)
SELECT DIGEST_TEXT, COUNT_STAR, SUM_ROWS_SENT,
       SUM_ROWS_SENT/COUNT_STAR AS avg_rows_per_exec
FROM performance_schema.events_statements_summary_by_digest
ORDER BY SUM_ROWS_SENT DESC LIMIT 10;

-- 按账号拆流量 (定位哪个应用在拉数据)
SELECT USER, HOST,
       ROUND(MAX(CASE WHEN VARIABLE_NAME='Bytes_sent'
                THEN CAST(VARIABLE_VALUE AS UNSIGNED) END)/1024/1024,2) AS mb_out
FROM performance_schema.status_by_account
WHERE VARIABLE_NAME IN ('Bytes_received','Bytes_sent')
GROUP BY USER, HOST ORDER BY mb_out DESC LIMIT 10;
```

```text
注意三点:
① 重启归零: 重启后第一个差分点不可信 (负值/跳变)
② 观察者效应: 开着实时面板自身就有 ~16KB/s 底噪 (每秒一次 SHOW GLOBAL STATUS
   返回约 500 行) —— 生产环境只在从库/监控节点开实时面板
③ 精度 = 采样间隔: 1s 采样会把秒内抖动平均掉 (锯齿是大结果集查询
   落在窗口内条数波动的直观体现), 可调 updatePeriod
```

**面试收束：** Traffic 一句话——**"QPS 告诉你数据库有多忙，Traffic 告诉你数据库在搬运多少数据"——前者看负载量，后者看负载质**；三个必答点：统计范围不含复制流量（所以 ≠ 网卡流量）、出方向暴涨是大结果集事故的最早信号、与 QPS 对照区分查询"变多 vs 变重"；一个加分点：观察者效应（监控面板自身的 16KB/s 底噪），说明你知道"测量行为本身会污染测量"。

---

## Q10. 锁与阻塞类故障排查

**问题：** 行锁等待堆积、死锁、MDL 元数据锁三类故障分别怎么定位与解决？它们的共同根源是什么？

**答案：**

```text
排查总原则: 先止损 (KILL 阻塞源/切主从) → 再定位 → 后根治
定位顺序:   现象 → 看线程 (processlist) → 看锁 (data_locks) → 慢日志/digest → 系统资源
```

### 一、行锁等待堆积（报错 1205 Lock wait timeout）

```text
定位:  sys.innodb_lock_waits  ← 最方便, 自带 blocking_pid / blocking_sql (谁堵谁)
       performance_schema.data_lock_waits  ← 底层视图
       信号: Innodb_row_lock_waits 增长, row_lock_time_avg > 10ms
解决:  KILL 阻塞源会话; 根治 = 找到"开了事务不提交"的代码
       (交互式事务、事务里调 RPC —— 事务时长被外部依赖绑架)
预防:  information_schema.INNODB_TRX 的 trx_started 超 60s 即告警 (长事务监控, 呼应《03》Q6)
```

### 二、死锁（报错 1213 Deadlock found）

```text
认知:  InnoDB 自动回滚代价小的一方 —— 死锁本身不致命, 重点是【消除发生的模式】
定位:  SHOW ENGINE INNODB STATUS 的 LATEST DETECTED DEADLOCK 段
       → 读两个事务各持有什么锁、各在等什么锁 (还原死锁环)
       8.0+: innodb_print_all_deadlocks=ON 把每次死锁记入错误日志 (统计趋势)
消除模式三招:
  ① 统一多表/多行加锁顺序 (经典死锁链: 二级索引加锁后回聚簇索引加锁,
     两事务以相反顺序访问两级索引 —— 呼应《01》合集跨域追问)
  ② 缩小事务, 减少同时持有的锁
  ③ WHERE 条件补索引 —— 无索引时行锁放大为"扫描过的全部记录+间隙" (锁放大事故榜首)
```

### 三、MDL 元数据锁（DDL 卡死连锁阻塞全表）

```text
现象:  ALTER TABLE 一直 "Waiting for table metadata lock"
       → 之后该表【所有新查询】全部排队在它后面 —— 典型连锁事故
根因:  几乎都是长事务/未提交事务持有这张表的旧元数据, DDL 收尾的 MDL 排不上队
       (《02》Q10 的 INPLACE 收尾机制)
定位:  sys.schema_table_lock_waits / performance_schema.metadata_locks
解决:  KILL 长事务 → DDL 自动继续
预防:  DDL 前查 INNODB_TRX 确认无长事务 + 低峰执行 + 优先 INSTANT/INPLACE + 大表 gh-ost
```

**面试收束：** 三类锁故障一个共同根源——**"该结束的事务没结束"**：行锁堆积是长事务不放行锁，死锁是事务间加锁顺序不一致，MDL 事故是隐性长事务卡住 DDL 收尾——所以**锁类监控的第一对象永远是 `INNODB_TRX`（长事务清单）**，而不是锁本身；答题时能说出"sys.innodb_lock_waits 找 blocking_pid 是第一动作 + 死锁重点是消除模式不是处理现场"，就是有实战经验的信号。

---

## Q11. OOM 与崩溃恢复慢

**问题：** 实例被 OOM Kill 怎么排查？崩溃恢复为什么慢？重启后的连接风暴怎么治？

**答案：**

### 一、OOM Kill（进程被系统杀掉）

```text
定位:  dmesg | grep -i oom   ← 确认是内核 OOM Killer 干的, 不是 MySQL 自杀
内存总账 (MySQL 内存 = 四笔账相加):
  ① innodb_buffer_pool_size        → 物理内存的 50%~75% (《02》Q2)
  ② max_connections × 单连接峰值    → sort/join/read_rnd_buffer 是 per-session (《07》Q2 乘法陷阱)
  ③ performance_schema 内存         → 8.0+ 默认全开, 占上百 MB 量级
  ④ 其他: redo log buffer/双写/临时表/后台线程
  四笔账之和 > 物理内存(或容器 limit) → 高峰期被 OOM
解决:  容器环境 memory limit 必须与 MySQL 配置匹配 (limit 内留 10~20% 余量);
       别盲目调大 max_connections —— 连接打满的根因通常是慢 SQL (《07》Q2)
```

### 二、崩溃恢复慢（重启半小时起不来）

```text
根因:  恢复要重放 redo log —— checkpoint age 长期贴容量上限 = 攒了几 GB 未推进的日志
       + 大量脏页未刷盘 → 每一笔都要重放
预防:  innodb_redo_log_capacity 适中 (不是越大越好! 大容量 = 高水位时攒更多待重放日志)
       + 监控 checkpoint age 远小于容量 (《03》Q3)
加速:  重启后按 ib_buffer_pool 热页清单预热 (innodb_buffer_pool_dump_at_shutdown,
       load 时命中率立刻上来, 见 Q6/Q7 的 dump/load_status)
```

### 三、连接风暴（重启后雪崩）

```text
现象:  MySQL 重启或抖动 → 应用瞬间全部重连 → 连接打满 → 再次抖动 → 再风暴 (恶性循环)
解决:  应用连接池配重连退避 (backoff, 抖动间隔指数增长);
       服务端中间件限流兜底; wait_timeout 别配过小 (频繁重建加剧风暴)
```

**面试收束：** 可用性故障一句话——**OOM 是"内存账没算平"（四笔账相加对物理内存），恢复慢是"redo 高水位欠的债"（checkpoint age 决定重放量），连接风暴是"客户端重连没有刹车"**；三个加分点：容器 limit 匹配、redo 容量不是越大越好（与"恢复慢"的反直觉关联）、ib_buffer_pool 预热——都是踩过坑才说得出的细节。

---

## Q12. 误删恢复与一页速查

**问题：** 误删数据/误 UPDATE 的恢复手段优先级？线上故障的"现象 → 第一动作"速查表？日常告警基线怎么定？

**答案：**

### 一、误删恢复三板斧（按优先级）

```text
第一动作: 停止写库! 别慌张"补救式"操作, 二次写入会让恢复更难
① 延迟从库 (delayed replica, 配置延迟 N 分钟):  直接从从库取误删前数据, 分钟级恢复
   ← 生产核心库的标配保险, 优先级最高
② 全量备份 + binlog 回放 (PITR):  恢复全备到临时实例
   → mysqlbinlog --start-position 精确回放到误操作前一刻 (《03》Q7 的实操 rundown)
③ 闪回工具:  binlog2sql / MyFlash 解析 ROW binlog 生成反向 SQL
   ← 前提: binlog_format=ROW + binlog 完整保留
预防:  sql_safe_updates=ON / 审核平台拦截无 WHERE 的 UPDATE/DELETE;
       危险操作先 SELECT 确认再事务包裹执行; 核心库必配延迟从库
```

### 二、一页速查（现象 → 第一动作）

```text
应用报连接不上/1040  → SHOW PROCESSLIST 看 Sleep/Query 占比 → 杀会话止损
接口突然变慢         → Threads_running + 慢日志/digest TOP → EXPLAIN 问题 SQL
报锁等待超时         → sys.innodb_lock_waits 找 blocking_pid → KILL 阻塞源
DDL 卡住全表排队     → metadata lock → 杀长事务 (INNODB_TRX)
主从延迟大           → 主库查大事务/binlog 落盘 → 从库开并行复制 (《04》Q4)
磁盘告警             → 先查 binlog 总量 → PURGE / 设过期时间 (《07》Q4)
实例 OOM 重启        → dmesg 确认 → 四笔内存账: BP + 连接×单连接 + PS + 其他
误删数据             → 停止写库! 延迟从库 / 备份+PITR / 闪回工具
```

### 三、日常告警基线（对照一键体检脚本）

```text
硬告警 (正常恒 0, > 0 即告警):
  Innodb_data_pending_reads/writes/fsyncs   (磁盘排队, Q7)
  Innodb_buffer_pool_wait_free              (池满阻塞写入, Q7)
  os_log_pending_fsyncs                     (redo 落盘排队)
  Performance_schema_*_lost                 (PS 内存不足丢数据, 监控已不可信)

阈值告警:
  Buffer Pool 命中率 ≥ 99% | Threads_connected < max×80% | 事务回滚率 < 5%
  row_lock_time_avg < 10ms | checkpoint age 远小于 redo 容量

趋势告警 (突然增长 = 事故前兆):
  Bytes_sent 暴涨 (大结果集, Q9) | Select_full_join (无索引 JOIN)
  Created_tmp_disk_tables (临时表落盘) | Binlog_cache_disk_use (大事务 binlog 落盘)
```

**面试收束：** 这三块合起来就是 DBA 日常的骨架——**误删恢复按"延迟从库 > PITR > 闪回"的优先级依赖预防设施提前建好**（出事时才想起配延迟从库就晚了）；速查表的价值是**把"先止损再定位"的肌肉记忆固化成第一动作**；告警基线的分层心法：**恒 0 的是硬告警、有健康线的是阈值告警、平稳是常态的是趋势告警**——三层配齐，才是"监控"而不是"看图"。

---

## 速查卡

```text
问: SQL 优化流程?          → 定位→索引→改写→参数→架构五级阶梯, 逐级升级, 每级用 before/after 数据验证
问: 参数四件套怎么调?       → max_connections 连接池复用为本 | buffer_pool 给内存 60%~75% | io_capacity 对齐磁盘 | 脏页水位适当下调
问: 会话 buffer 能盲目调大吗? → sort/join buffer 是 per-session, 乘以并发数算总账; 保持默认, 复杂会话 SET SESSION 临时调
问: 监控指标优先级?         → 可用性 > 复制 > 缓存 > 资源; P0 告警必配 runbook, 持续时间条件吸收尖刺
问: 硬告警盯什么?          → pending_reads/writes/fsyncs 恒 0 | wait_free > 0 | 命中率 < 99% —— 持续非 0 即磁盘/池瓶颈
问: 磁盘怎么选型规划?       → 在线库 SSD/NVMe 底线; 瓶颈在随机写(脏页/undo), 顺序写(redo/binlog)是设计红利
问: 磁盘空间告警怎么办?     → 先 du 定位吃盘者 → binlog PURGE(护住从库订阅点) → undo 治长事务 → 归档治本
问: CPU 100% 排查树?       → 先止血(KILL/降级/限流) → processlist/digest 定位 TOP SQL → EXPLAIN 优化 → 复盘进发布卡点
问: Buffer Pool 两个公式?   → 命中率 = 1 − 物理读/逻辑读(≥99%) | 合并比倒数 = data_writes/fsyncs(>3 健康)
问: Traffic 统计边界?       → 不含复制/MGR/XProtocol 流量(故 ≠ 网卡流量); 出方向暴涨 = 大结果集事故最早信号(出入比常态 2~10 倍)
问: 三类锁故障共同根源?     → "该结束的事务没结束"; 第一动作 sys.innodb_lock_waits 找 blocking_pid
问: 误删数据恢复优先级?     → 停止写库! 延迟从库 > PITR > 闪回; 保险设施必须出事前建好
```

一句话：**优化走阶梯、参数对硬件、监控盯 pending 与命中率、磁盘先定位再 PURGE、故障先止损再定位——一切参数与架构手段的尽头，都是回到 SQL 本身**。
