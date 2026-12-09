# PostgreSQL 日志体系

> 存储引擎与 MVCC 全景见《02-PostgreSQL存储引擎.md》。本文以 PG 15/16 为准。

## 目录

1. Q1. WAL 记录的格式
2. Q2. LSN 与 pd_lsn 铁律
3. Q3. 有了 WAL 为什么不需要 binlog
4. Q4. 提交持久化参数与组提交
5. Q5. checkpoint 机制
6. Q6. CLOG 等配套小日志
7. Q7. 崩溃恢复与两阶段提交之辨
8. Q8. 归档与 PITR：误删恢复
9. Q9. 逻辑解码：PG 的 Canal 通道
10. Q10. 服务器日志与慢查询

## 问题索引

| 编号 | 问题 | 关键词 |
|---|---|---|
| [Q1](#q1-wal-记录的格式) | WAL 记录长什么样？XLogRecord 24B 头、资源管理器、FPW 整页镜像分别是什么？ | physiological、rmgr、FPW、wal_level |
| [Q2](#q2-lsn-与-pd_lsn-铁律) | LSN 是什么？pd_lsn 的"WAL 先行"铁律怎么落地？ | X/Y、pg_wal_lsn_diff、刷页闸门 |
| [Q3](#q3-有了-wal-为什么不需要-binlog) | MySQL 需要 redo+binlog 两套，PG 一套 WAL 怎么包办全部？ | 单一权威日志、归档、逻辑解码 |
| [Q4](#q4-提交持久化参数与组提交) | 提交有多可靠？synchronous_commit 六档、双 1 对应物、组提交？ | fsync、wal_sync_method、commit_delay |
| [Q5](#q5-checkpoint-机制) | checkpoint 何时触发？参数怎么调？毛刺与告警怎么排查？ | max_wal_size、completion_target、pg_stat_bgwriter |
| [Q6](#q6-clog-等配套小日志) | CLOG/subtrans/multixact/commit_ts 这些 MySQL 没有的小日志是干嘛的？ | pg_xact、SLRU、行锁、提交时间戳 |
| [Q7](#q7-崩溃恢复与两阶段提交之辨) | 崩溃后怎么恢复？为什么 PG 不需要 redo/binlog 两阶段提交对账？ | startup 进程、redo 点、FPW 修半页 |
| [Q8](#q8-归档与-pitr误删恢复) | 归档怎么配？误删表怎么恢复到误操作前一秒？ | archive_command、recovery.signal、pgBackRest |
| [Q9](#q9-逻辑解码pg-的-canal-通道) | 怎么把变更流喂给下游？PG 的 Canal 等价物是什么？ | 逻辑槽、pgoutput、wal2json、Debezium |
| [Q10](#q10-服务器日志与慢查询) | 慢 SQL 日志怎么配？WAL 怎么离线分析？ | logging_collector、auto_explain、pgBadger、pg_waldump |

## 考点导览（追问链 → 题目）

1. WAL 格式追问链：为什么需要 WAL（先写日志后写数据，崩溃重放）→ Q3；XLogRecord 24B 头逐字段（xl_tot_len/xl_xid/xl_prev/xl_info/xl_rmid/xl_crc）→ Q1；资源管理器分诊（RM_HEAP/RM_BTREE/RM_XACT...）与 physiological"定位物理、操作逻辑"格式 → Q1；FPW 整页镜像 = PG 版"防 torn page"（对比 InnoDB doublewrite）→ Q1；wal_level 三档（minimal/replica/logical）是"要多逻辑有多逻辑"的开关 → Q1 + Q3。
2. LSN 追问链：LSN = WAL 的 64 位字节偏移，X/Y 十六进制展示 → Q2；三个函数（insert/flush/current）与 pg_wal_lsn_diff 量距离 → Q2；pd_lsn 铁律 = 页级"WAL 先行"闸门，后台刷盘者靠它排序 → Q2。
3. 持久化追问链：fsync/synchronous_commit/wal_sync_method 三层参数模型 → Q4；synchronous_commit 六档 = "提交返回前等到哪一层"（对应 MySQL 双 1 的单参数化）→ Q4；commit_delay+commit_siblings 组提交与 9.6 的自动组刷 → Q4；wal_buffers 定值 → Q4。
4. checkpoint 追问链：谁做（checkpointer 专职进程）、何时触发（timeout / max_wal_size / 手动）→ Q5；completion_target 把刷盘摊平成"坡"不是"墙" → Q5；"checkpoints are occurring too frequently" 告警 = 调 max_wal_size 的信号 → Q5；pg_stat_bgwriter / PG16 pg_stat_checkpointer 监控 → Q5。
5. 配套小日志追问链：CLOG(pg_xact) 每事务 2 bit 决定可见性 → Q6 + 《02篇》Q5；subtrans 管保存点、multixact 管共享行锁（各有回卷问题）→ Q6；commit_ts 给逻辑复制冲突裁决用 → Q6；SLRU 缓冲独立于 shared_buffers，PG16 起可配 → Q6。
6. 恢复追问链：startup 进程从 pg_control 的 redo 点重放 → Q7；FPW 修复半页、pd_lsn 保证幂等 → Q7；为什么不需要 MySQL 式 2PC 对账（只有一份权威日志）+ undo 为什么也不需要 → Q7；PREPARE TRANSACTION 是 XA 事务级 2PC，与日志对账无关 → Q7。
7. PITR 追问链：archive_mode/archive_command 把 WAL 段抄走 = "追加保存历史" → Q8；recovery.signal + restore_command + recovery_target_time/lsn/name 三种恢复终点 → Q8；pgBackRest/Barman/WAL-G 工具选型与误删恢复 rundown → Q8；延迟从库 recovery_min_apply_delay 防误删 → Q8。
8. CDC 追问链：wal_level=logical 在 WAL 里多记 old/new 镜像 → Q1 + Q9；逻辑槽（slot）钉住消费位点，pgoutput/test_decoding/wal2json 三插件分工 → Q9；槽不消费 = pg_wal 爆盘，max_slot_wal_keep_size 兜底 → Q9；Debezium = PG 版 Canal → Q9。
9. 可观测性追问链：logging_collector + csvlog/jsonlog 落盘 → Q10；log_min_duration_statement 慢日志与 auto_explain 抓计划 → Q10；pgBadger 聚合分析（对应 pt-query-digest）、pg_stat_statements 库内自省 → Q10；pg_waldump 离线解剖 WAL → Q10 + Q1。

---

## Q1. WAL 记录的格式

**问题：** WAL（Write-Ahead Log）记录长什么样？XLogRecord 头、资源管理器、FPW 整页镜像分别是什么？wal_level 三档差在哪？

**答案：**

### 一、文件组织：pg_wal 目录、段与页

```text
pg_wal/000000010000000000000001  段文件名 24 位十六进制:
                                 时间线(8位) + 高32位(8位) + 低32位(8位)
段大小 wal_segment_size: 默认 16MB (initdb --wal-segsize 可定 1MB~1GB, 建后不可改)
段内按 8KB 分页, 每页有页头 XLogPageHeaderData(20B):
  magic(2B, 0xD062) | info(2B) | timeline(4B) | 页起始地址 pageaddr(8B) | rem_len(4B)
段首页升级为长页头(再 +16B: 系统标识符 + 段大小 + 页大小)
写满循环复用 → 哪些段可覆盖由 checkpoint/归档/复制槽共同决定(→Q5/Q8/Q9)
```

### 二、单条记录的解剖：XLogRecord 24B 头

```text
┌─────────────────── XLogRecord 24B ───────────────────┐
│ xl_tot_len(4B)  整条记录总长                           │
│ xl_xid(4B)      产生记录的事务 XID                     │
│ xl_prev(8B)     前一条记录的 LSN → WAL 是双向链        │
│ xl_info(1B)     高位标志 + 低 4 位操作码(按 rmgr 解释)  │
│ xl_rmid(1B)     资源管理器 ID(谁能重放这条记录)         │
│ (2B 对齐)        xl_crc(4B) CRC32C 整条校验            │
└──────────────────┬───────────────────────────────────┘
                   ▼
┌ block reference 0: XLogRecordBlockHeader ────────────┐
│ block_id(1B) fork_flags(1B) data_len(2B) [+blkno 4B] │
│ 带整页镜像时: BkpBlock 头(块号+空洞位置) + 8KB 页镜像   │
├ block reference 1 ... / rmgr 自有数据(如新元组内容) ───┤
└──────────────────────────────────────────────────────┘
```

字段解读的三个追问点：

1. **xl_prev 链**：恢复时从 redo 点顺序向后扫，xl_prev 提供反向回溯能力（备份/校验场景）。
2. **xl_crc（CRC32C，硬件指令加速）**：崩溃时"写了一半的记录"校验不过 → 视为 WAL 尾部，直接丢弃——日志本身先保证自己不烂。
3. **xl_rmid → 资源管理器（rmgr）注册表**：每种对象类型一个"重放例程"，恢复就是按 rmid 分诊再调 redo 函数：

```text
XLOG         系统级: CHECKPOINT/参数变更/切换
Transaction  COMMIT / ABORT / PREPARE  ← 提交落盘的最后一笔(类比 InnoDB redo commit 标记)
Heap / Heap2 行级 DML: INSERT/UPDATE/DELETE/HOT_UPDATE/可见性置位/页修剪
Btree/Hash/Gin/GiST/SPGist  各类索引页变更
SMGR         文件级: 建文件/截断
MultiXact / Subtrans  行锁组/保存点(→Q6)
Standby      running-xacts 快照(备库构建快照/快照导出用)
LogicalMessage  逻辑复制消息(→Q9)
pg_waldump --rmgr=Heap 可按类过滤; --stats 统计各 rmgr 记录数(→Q10)
```

### 三、physiological 格式与 FPW 整页镜像

```text
physiological(物理逻辑混合): 定位是物理的(哪一页), 操作是逻辑的
  ("在块 N 上执行 INSERT off 5, 元组内容是...") —— 与 InnoDB 的
  MLOG_REC_INSERT 同族: 比纯物理省空间, 比纯逻辑重放快

FPW(full_page_writes, 默认 on): checkpoint 之后, 每个页的第一次修改
  不写增量, 而是把整页镜像(去掉空洞)写进 WAL 作为 backup block;
  同页后续修改才恢复普通增量记录
作用 = PG 版"防 torn page": OS/磁盘单次原子写往往只有 4KB,
  8KB 数据页写一半掉电就烂; 恢复时遇到 backup block → 整页覆盖
  (半页被治愈) → 再应用后续增量 → PG 因此不需要 InnoDB 的 doublewrite
代价: 批量加载产生海量 FPI → WAL 暴涨; 缓解: wal_compression
  (off/pglz/lz4(PG14+)/zstd(PG15+)), 对镜像压缩后再落盘
关联: wal_log_hints=on 或开启数据校验和时, 连 hint bit 更新也产生 FPI
```

### 四、wal_level 三档：记录多少由消费者决定

| 档位 | 额外记什么 | 支撑能力 | 限制 |
|---|---|---|---|
| minimal | 只保本机崩溃恢复；CTAS/建索引等可跳过 WAL | 仅恢复 | 须 max_wal_senders=0、archive_mode=off；不支持复制/归档/PITR |
| replica（默认） | + 备库回放所需信息 | 流复制、归档、PITR、hot standby | — |
| logical | + 逻辑解码所需（old/new 行镜像、关系标识） | 逻辑复制、Debezium 级 CDC | WAL 量更大；大事务内存压力 |

**面试收束：** WAL = 段（16MB）→ 页（8KB 带 20B 页头）→ 记录（XLogRecord 24B 头 + block reference + rmgr 数据）；rmgr 注册表按对象分诊重放，physiological 格式"定位物理、操作逻辑"兼顾重放速度与日志体积；FPW 用"checkpoint 后首改记整页"解决 torn page——这是 PG 不需要 doublewrite 的原因，也是"批量导入 WAL 暴涨"的元凶（wal_compression 对症）；wal_level 三档是同一个日志流面向三类消费者（自己/备库/逻辑下游）的裁剪开关。

---

## Q2. LSN 与 pd_lsn 铁律

**问题：** LSN 是什么？三个 lsn 函数怎么用？数据页头里的 pd_lsn 怎么保证"WAL 先行"？

**答案：**

**一、LSN：WAL 流的字节偏移坐标**

```text
LSN(Log Sequence Number) = 64 位无符号数, 字节偏移; 展示为 X/Y 十六进制
  0/16B3748: X = 高 32 位, Y = 低 32 位(跨 4GB 回绕进位)
  Y 落在哪个段: (Y / 段大小) 取整; 1 段 16MB → 一段内 LSN 跨度 0x1000000

三个常用坐标(差值 = 处理中的 WAL 量):
  pg_current_wal_insert_lsn()  已写入缓冲、未刷
  pg_current_wal_flush_lsn()   已 fsync 到磁盘
  pg_current_wal_lsn()         最后写入位置(≈insert)

实操三连:
  SELECT pg_current_wal_lsn();                          -- 0/1A000060
  SELECT pg_size_pretty(pg_wal_lsn_diff('0/2000000','0/1000000'));  -- 16 MB
  SELECT pg_walfile_name(pg_current_wal_lsn());         -- 000000010000000000000001
  -- 复制延迟监控: pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn))
```

**二、pd_lsn 铁律：页级"WAL 先行"闸门**

```text
每个 8KB 数据页的页头 pd_lsn(8B) = 最近一次修改本页的 WAL 记录的终点 LSN
规则: 任何进程要把脏页写出到磁盘前, 必须先 XLogFlush(pd_lsn)
      —— 保证"描述这次修改的日志"已先落盘, 页才可以落盘
违反会怎样: 页先落、日志没落 → 崩溃后重放从旧 redo 点开始,
      这次修改丢失且无日志可补 → 数据页与日志流脱钩(不可自愈)

执行者: backend 刷自己的、bgwriter 平滑刷、checkpointer 批量刷
        —— 全部过同一道 pd_lsn 闸门; WAL 未跟上时刷盘者被拖着走
        (checkpoints 卡顿排查时先看 WAL flush 速率, →Q5)
```

这就是 WAL 的字面含义落地的最小实现单位：**不是全局口号，而是每一页头部的一个坐标 + 一条刷盘前置检查**。

**面试收束：** LSN 是 WAL 的字节坐标（X/Y 十六进制），insert/flush/current 三个函数量"处理中的日志积压"，pg_wal_lsn_diff 算距离（复制延迟/归档滞后的标尺）；pd_lsn 是页头里记录的"改我需要哪条日志"，刷任何脏页前必须先把对应 LSN 前的 WAL 落盘——WAL 先行由这个页级闸门逐页强制执行，而不是靠约定。


---

## Q3. 有了 WAL 为什么不需要 binlog

**问题：** MySQL 需要 redo + binlog 两套日志分工，PG 只有一套 WAL，凭什么包办崩溃恢复、复制、PITR、CDC 全部职责？

**答案：**

**一、MySQL 需要 binlog 的三个理由，PG 一个都不占**

1. **引擎可插拔 → 需要跨引擎的统一日志**：binlog 是 Server 层日志，MyISAM 没有 redo 也能被复制。PG 单引擎，WAL 就是唯一权威日志，不存在"引擎私有日志覆盖不到的对象"的问题——DDL、GRANT、索引变更全部进 WAL（以物理页修改的形式）。
2. **redo 循环写 → 历史保不住**：binlog 追加写、保留全量历史的职能，PG 由"WAL 循环 + 归档钉住"实现——archive_command 把每个段抄走留存，复制槽/归档未确认的段不允许复用（→Q8/Q9）。**循环的是 pg_wal，不循环的是归档**。
3. **redo 太物理 → 跨机不通用**：binlog 记行镜像可跨库重放。PG 的解法不是再造一份逻辑日志，而是 wal_level=logical 让同一份 WAL 多记 old/new 行镜像，再用逻辑解码（→Q9）从物理流里"解读"出逻辑变更流——**物理存储、逻辑出口，一份日志两个读法**。

**二、职责对照表**

| 职责 | MySQL | PostgreSQL |
|---|---|---|
| 本机崩溃恢复 | redo（重放）+ undo（回滚未提交） | WAL 单独包办（未提交事务靠 CLOG 判定不可见，无 undo） |
| 主从复制 | binlog 逻辑复制 | WAL 物理流复制（备库逐字节重放，同一份日志） |
| 时间点恢复 PITR | 全备 + binlog 重放 | 全备 + 归档 WAL 重放（recovery.target_*，→Q8） |
| CDC/数据同步 | Canal 解析 binlog | 逻辑解码解析 WAL（wal_level=logical，→Q9） |
| 闪回 | ROW 镜像调换生成反 SQL | 无原生闪回；靠 PITR/延迟从库（备份恢复哲学不同） |

**三、追问：那 PG 亏了什么**

- **跨版本/跨库灵活复制弱**：物理流复制要求主备同大版本同架构；异构/跨版本同步只能走逻辑解码（而逻辑解码能力 < binlog：DDL 不在逻辑流里，只有行变更）。
- **没有原生闪回**：binlog ROW 的 before image 造反 SQL 是 MySQL 生态福利；PG 误操作恢复默认路径是 PITR（→Q8 rundown），重一些但更普适。

**面试收束：** PG 不需要 binlog 的本质是**用一份物理日志 + 两个旁路（归档钉历史、逻辑解码出逻辑流）覆盖了 MySQL 两套日志的全部职责**——wal_level 三档就是同一份日志面向"自己/备库/逻辑下游"的记录裁剪开关。追问"PG 亏了什么"要能答出：异构复制与闪回弱于 binlog 生态，PITR 是误操作的默认恢复路径。

---

## Q4. 提交持久化参数与组提交

**问题：** 一次提交到底有多可靠？fsync/synchronous_commit/wal_sync_method 各管什么？MySQL"双 1"在 PG 的对应物是什么？组提交怎么救性能？

**答案：**

**一、三层参数模型（每层各管一件事）**

```text
fsync(on, 默认):              要不要用 fsync 保证落盘 —— 关掉 = 数据损坏风险, 只配测试用
wal_sync_method(fdatasync):   用哪个系统调用落盘(Linux 默认 fdatasync;
                              可选 fsync/open_sync/open_datasync, 一般不动)
synchronous_commit(on, 默认): 提交返回前 "等到哪一层" —— 真正的可靠性旋钮
```

**二、synchronous_commit 六档（PG 把 MySQL 双 1 单参数化）**

| 取值 | 本地 WAL | 同步备库 | 崩溃后果（风险窗口） |
|---|---|---|---|
| off | 不等（wal_writer 后台补刷） | 不等 | 主机崩溃可能丢最近已确认事务；**不会损坏**（对应 trx_commit=2 的丢失面） |
| local | fsync | 不等 | 本地不丢（对应"只保双 1 的前一半"） |
| remote_write | fsync | 收到并写入 OS 缓存 | 主不丢；备掉电丢尾巴 |
| on（默认） | fsync | fsync | 主备都不丢 ≈ **双 1 + 半同步** |
| remote_apply | fsync | 回放完成 | 备库读立即可见（读写分离的强一致档） |

```sql
-- 粒度是"事务级"的(对比 MySQL 只能全局/会话调):
SET LOCAL synchronous_commit = off;   -- 批量导入/日志表事务内放宽
-- 高频小事务业务想整体提速: 应用侧分组提交时用, 权衡 RPO
```

**三、组提交（group commit）**

```text
单事务: 每次 COMMIT 都要等 WAL fsync —— 低并发下 TPS 被 fsync 延迟锁死
组提交: 并发提交的事务共享同一次 WAL 刷盘
  ① 显式参数: commit_delay(默认 0 µs) + commit_siblings(默认 5)
     —— 活跃事务 ≥ commit_siblings 时, leader 睡 commit_delay 攒批再统一刷
  ② 隐式机制(9.6+): 排队等 WALWriteLock 的事务自动搭 leader 刷盘的便车,
     不设 delay 也有效果
调优口径: SSD/NVMe 默认 0 即可; 极高并发小事务 + 慢盘才试 commit_delay=1000 量级;
  先看 pg_stat_bgwriter/pg_stat_wal(PG14+) 的 wal_sync 次数与 sync_time
```

**四、wal_buffers**

```text
默认 -1 → shared_buffers/32, 下限 64KB, 上限一个 WAL 段(默认 16MB)
大事务/高并发写入下适当调大(如 16MB), 减少事务执行中途的落盘次数
```

**面试收束：** PG 的提交可靠性 = 三层参数各司其职：fsync 管"要不要真落盘"（永远别关）、wal_sync_method 管"怎么落"、synchronous_commit 管"等到哪一层"——六档从 off（可能丢确认但不损坏）到 remote_apply（备库可见），默认 on 就等价于 MySQL 双 1 + 半同步；组提交靠 commit_delay/commit_siblings + 9.6 起的自动搭车把 fsync 成本摊到一批事务上；wal_buffers 给大事务缓冲余量。对比口径：**MySQL 用两个参数拼出的可靠性矩阵，PG 用 synchronous_commit 一个参数的六档表达**。

---

## Q5. checkpoint 机制

**问题：** checkpoint 什么时候触发？checkpoint_timeout/max_wal_size/checkpoint_completion_target 怎么定？"写毛刺"和告警怎么排查？

**答案：**

**一、谁做、何时触发**

```text
谁做: checkpointer 专职后台进程(独立于 backend 和 bgwriter)
何时:
  ① 定时: checkpoint_timeout(默认 5min) 到点
  ② 量触发: 自上次 checkpoint 以来写入的 WAL 接近 max_wal_size(默认 1GB, 软上限)
  ③ 强制: 手动 CHECKPOINT / pg_ctl 停库 / pg_backup_stop(备份收尾)
完成动作: 让所有脏页落盘(过 pd_lsn 闸门) → fsync 数据文件
  → 写一条 checkpoint 记录(含 REDO 点) → 更新 pg_control
  → REDO 点之前的 WAL 段可循环复用(min_wal_size=80MB 保底段数)
备库对应物: restartpoint(回放中顺路推进, →Q7)
```

**二、三个核心参数怎么定**

| 参数 | 默认 | 定值心法 |
|---|---|---|
| checkpoint_timeout | 5min | 高写入库拉长到 15~30min：checkpoint 越稀，单次代价摊得越平 |
| max_wal_size | 1GB | **买"刷脏的时间余量"**（对应 innodb_redo_log_capacity）：太小 → 频繁强制 checkpoint → 周期性 IO 毛刺；高写入经验 8~32GB；是软上限，不够时会超 |
| checkpoint_completion_target | 0.9（PG14+；旧版 0.5） | 把刷盘摊在下个 checkpoint 前的 90% 时间里——0.5 时代是"墙"（短时强 IO），0.9 是"坡"（平滑后台写） |

```text
毛刺排查链(对应 MySQL "redo 逼近水位 → 全力刷脏"的因果链):
  业务曲线正常但每 N 分钟一次 IO 尖峰
  → 日志 log_checkpoints(PG15+ 默认 on) 看 checkpoint 完成行:
     "checkpoint complete: wrote X buffers (Y%), write=..s, sync=..s, total=..s"
  → write/sync 时间长 + 间隔 ≈ max_wal_size 触发 → 调大 max_wal_size + completion_target=0.9
  → buffers_backend 高(backend 自己刷) → shared_buffers 偏小或 bgwriter 没跑赢
```

**三、监控入口**

```text
pg_stat_bgwriter(经典视图):
  checkpoints_timed      定时触发次数(应占大头)
  checkpoints_req        强制触发次数(手动/量触发/备份; 高 = max_wal_size 太小)
  checkpoint_write_time / checkpoint_sync_time   刷盘耗时(慢 = 磁盘瓶颈)
  buffers_checkpoint / buffers_clean / buffers_backend / buffers_backend_fsync
  maxwritten_clean       bgwriter 达到 bgwriter_lru_maxpages 上限次数(高 = 跑不赢写入)
PG16: 拆分为 pg_stat_checkpointer(checkpoints_*/restartpoints_*/耗时)
      + pg_stat_bgwriter(buffers_clean/maxwritten_clean/buffers_alloc)
告警日志: "checkpoints are occurring too frequently (N seconds apart)"
  HINT: Consider increasing the configuration parameter "max_wal_size"
  —— 见到就是 max_wal_size 太小的实锤, 直接调
```

**面试收束：** PG checkpoint = checkpointer 专职执行，timeout/max_wal_size 双触发、completion_target 把整批刷盘摊成坡而不是墙；max_wal_size 是 PG 版"redo 容量"，买的是刷脏时间余量，太小则 checkpoints_req 占比升高 + "occurring too frequently" 告警 + 周期性 IO 毛刺；监控用 pg_stat_bgwriter（PG16 拆出 pg_stat_checkpointer）+ log_checkpoints 完成日志，write/sync 耗时定位磁盘瓶颈——与 MySQL 的"75%/90% 水位 → 同步刷脏"是同一场戏，PG 把水位换成了"距离 + 时间"双触发。


---

## Q6. CLOG 等配套小日志

**问题：** pg_xact(CLOG)、pg_subtrans、pg_multixact、pg_commit_ts 这几个 MySQL 没有的"配套小日志"分别是干嘛的？谁在缓存它们？

**答案：**

**一、四件套一览**

| 目录 | 记什么 | 消费者 | 不开会怎样 |
|---|---|---|---|
| pg_xact（CLOG，PG10 前叫 pg_clog） | 每事务 2 bit 提交状态 | 可见性判断（→02篇Q5） | PG 自身不可用 |
| pg_subtrans | 子事务 → 父事务映射 | 保存点（SAVEPOINT）的可见性回溯 | 保存点机制失效 |
| pg_multixact | 多事务共享行锁的组合 ID（members + offsets 两个子目录） | FOR SHARE/FOR KEY SHARE 并发行锁 | 共享行锁失效 |
| pg_commit_ts | XID → 提交时间戳 | track_commit_timestamp（默认 off，重启生效） | 逻辑复制冲突裁决/审计降级 |

**二、逐个拆解**

1. **CLOG（提交日志）——MVCC 的裁判员**
   每事务只有 2 bit：IN_PROGRESS / COMMITTED / ABORTED / SUB_COMMITTED。一个 8KB SLRU 页装 32768 个事务的状态。行头 hint bits 只是 CLOG 查询结果的**缓存**，事实源永远是 CLOG——这就是"崩溃丢 hint bits 无所谓"的原因。checkpoint 后可截断老页。**它就是 PG 版"提交位图"**：InnoDB 里"事务提交了吗"由 undo/redo 状态隐式表达，PG 把它显式持久化，因为堆内旧版本要靠它长期判定可见性。
2. **subtrans（子事务日志）**
   SAVEPOINT 每个都是真子事务（独立 XID）；可见性判断遇到子事务 XID 时沿 pg_subtrans 上溯到父事务再查 CLOG。长事务内滥用保存点（如框架每 1000 行一个 savepoint）会打爆 subtrans SLRU——"子事务开销"是 PG 迁移应用的经典性能坑。
3. **multixact（多事务 ID）**
   同一行被多个事务持有共享锁（FOR SHARE / FOR KEY SHARE / NO KEY UPDATE 组合）时，行头 xmax 放不下多个 XID → 存一个 MultiXactId，成员映射进 pg_multixact。**它也有自己的回卷问题**（multixact freeze），监控 age(multixactid) 同样必要。
4. **commit_ts（提交时间戳日志）**
   track_commit_timestamp=on 才写；用途：逻辑复制"last update wins"冲突裁决、pg_last_committed_xact() 审计、增量同步工具定位"某时刻后提交的事务"。

**三、共同的缓存机制：SLRU**

```text
四件套都走 SLRU(简单 LRU 环形缓冲), 独立于 shared_buffers
  PG16 起可独立配置: transaction_buffers(1024)/subtransaction_buffers/
  commit_timestamp_buffers/multixact_offset_buffers/multixact_member_buffers
观测: pg_stat_slru 视图(blks_hit/blks_read) —— 命中率低 = SLRU 太小, 大事务场景先调它
```

**面试收束：** PG 的"日志体系"不止 WAL：CLOG 是每事务 2 bit 的提交位图（MVCC 可见性的事实源，hint bits 只是缓存）、subtrans 管保存点父链、multixact 管多事务共享行锁（同样有回卷问题）、commit_ts 管提交时间戳（逻辑复制冲突裁决用）——它们是"多版本留在堆里"这个设计的必然配套：InnoDB 把提交状态揉进 undo/redo，PG 把它们拆成独立的小日志并各自配 SLRU 缓冲（PG16 起大小可调，pg_stat_slru 看命中）。答出"这些是 MySQL 架构里不存在的组件"即可体现 PG 内功。

---

## Q7. 崩溃恢复与两阶段提交之辨

**问题：** 崩溃后 PG 怎么恢复？为什么 PG 不需要 MySQL 那套 redo/binlog 两阶段提交对账？

**答案：**

**一、恢复全流程（startup 进程）**

```text
postmaster 启动 → 拉起唯一的 startup 进程执行恢复(单进程串行重放):
  ① 读 global/pg_control: 上次 checkpoint 的位置与 REDO 点
  ② 从备份恢复的实例: 以 backup_label 里的检查点为起点
     (所以备份期间的 WAL 一段都不能少, →Q8)
  ③ 从 REDO 点顺序扫描 WAL, 按每条记录:
     - xl_crc 校验失败 → 视为残尾, 停止(日志自己保证完整性)
     - 目标页 pd_lsn ≥ 记录 LSN → 跳过(重放幂等性)
     - 记录带 FPW 整页镜像 → 先整页覆盖(半页/烂页被治愈) → 再应用增量
     - 按 xl_rmid 分诊 → 调对应 rmgr 的 redo 例程
  ④ 期间按 checkpoint_timeout 推进 restartpoint
  ⑤ 回放完 → 允许连接(hot_standby=on 时回放期间就能只读查询)
可观测: pg_is_in_recovery() / pg_last_wal_replay_lsn()
        日志: "redo starts at 0/10000020" → "database system is ready to accept connections"
```

**二、为什么不需要 2PC 对账（必考对比）**

```text
MySQL: redo(引擎私有) 与 binlog(Server 层) 是两份独立落盘的日志,
       提交中途崩溃会出现"一份有一份没有" → 必须 2PC + 崩溃后拿 XID 对账
PG:    只有一份权威日志。事务提交 = WAL 里写一条 COMMIT 记录并落盘
       —— "提交"这个事实本身就记录在 WAL 里, 不存在第二份日志要协调
undo 也不需要: 未提交事务在 CLOG 里不是 COMMITTED → 它写的新版本
       天然对所有快照不可见, 崩溃后根本不用回滚, 死元组等 vacuum 清
       (对应 InnoDB "崩溃后后台线程慢慢回滚" 的 PG 版 = 什么都不用做)
```

边界澄清（防追问）：PG 也支持 XA 事务级两阶段提交——`PREPARE TRANSACTION` / `COMMIT PREPARED`（max_prepared_transactions 默认 0）。那是**应用层的分布式事务协议**，与"MySQL redo/binlog 日志对账"是两码事，别混答。

**三、时间线（timeline）一问一答**

每次恢复结束提升（promote）都会切到新时间线（TLI+1），段文件名前 8 位就是 TLI；`recovery_target_timeline='latest'` 让备库/恢复自动跟随正确分叉——PITR 反复演练后"恢复到哪个分叉"的答案就在这里（→Q8）。

**面试收束：** PG 崩溃恢复 = startup 进程从 pg_control 的 REDO 点串行重放：CRC 挡残尾、pd_lsn 保幂等、FPW 治半页、rmgr 分诊重放，CLOG 让未提交事务"自动不可见"所以无 undo 回滚；**不需要 2PC 对账的根本原因是只有一份权威日志**——MySQL 的两阶段提交是为"redo 与 binlog 两份独立日志"设计的协调协议，PG 把 binlog 的职能合并进 WAL 后，协调对象消失了；PREPARE TRANSACTION 是 XA 层面的另一件事，注意区分。

---

## Q8. 归档与 PITR：误删恢复

**问题：** 归档怎么配？误删表/误改数据后，怎么把库恢复到误操作前一秒？主流备份工具怎么选？

**答案：**

**一、归档配置三件套**

```text
archive_mode = on          # off/on/always(always: 备库也归档)
archive_command = 'test ! -f /archive/%f && cp %p /archive/%f'
                           # %p=源路径 %f=段文件名; 返回非 0 会无限重试!
archive_timeout = 60       # 默认 0: 写不满一段永不归档 → 低流量库强制 60s 切段
# 陷阱: 归档目标不可写时 WAL 无限重试 → pg_wal 撑爆磁盘
# 监控: pg_stat_archiver(archived_count/failed_count/last_archived_wal)
```

**二、PITR（时间点恢复）的核心动作**

```text
基础备份(物理): pg_basebackup / pgBackRest / WAL-G 拉全量
  (API: pg_backup_start(15+, 旧名 pg_start_backup) → 拷贝 → pg_backup_stop 生成 backup_label)
恢复: 基础备份解到新实例 data 目录 → 清空 pg_wal → 配置:
  restore_command = 'cp /archive/%f %p'     # 回放时从归档拉 WAL
  recovery_target_time = '2026-12-08 12:59:59+08'   # 三选一: 时间点
  recovery_target_lsn = '0/1B000000'                 # 或 LSN
  recovery_target_name = 'before-migration'          # 或还原点(误操作前用
                                                     #  pg_create_restore_point() 打标)
  recovery_target_action = promote                   # pause/promote/shutdown
  recovery_target_inclusive = true                   # 目标点本身是否包含
touch $PGDATA/recovery.signal                 # PG12+ 的恢复开关(recovery.conf 已废)
启动 → startup 重放到目标 → promote 成新主(时间线 +1)
```

**三、误删恢复 rundown（场景题标准动作）**

```text
误操作: DROP TABLE / DELETE 忘带 WHERE
① 保护现场: 立即 pg_switch_wal() 把当前段踢去归档; 停止一切会删归档的清理任务
   —— 归档 WAL 被清掉 = MySQL 的 binlog 被覆盖, 神仙难救
② 找最近基础备份 + 备份工具记录的 WAL 位点
③ 基础备份恢复到新实例(绝不动线上库)
④ recovery.signal + recovery_target_time 设为误删前一秒(宁可多丢一秒, 别跳进坑里)
⑤ 回放 → promote → 从新实例导回误删的表 → 校验 → 灰度回切
防复发: 延迟从库(recovery_min_apply_delay = '1h', 主库误删时备库还没执行到,
        直接从备库导)、recovery_target_name 还原点、权限最小化、定期恢复演练
```

**四、工具选型**

| 工具 | 特点 |
|---|---|
| pgBackRest | 并行备份/压缩/增量/校验，自带仓库协议，生产主流首选 |
| Barman | EDB 系，备份编排 + 监控友好，拉流式 |
| WAL-G | Go 实现，S3 系对象存储亲和，云上常用 |

**面试收束：** PG 的"binlog 追加历史"由归档实现——archive_mode + archive_command 把段抄走留存（archive_timeout 解决低流量库切段，失败重试会撑爆 pg_wal 是第一运维坑）；PITR = 基础备份 + restore_command + recovery.signal + recovery_target_time/lsn/name 三种终点（还原点用 pg_create_restore_point 主动打标）；误删恢复纪律与 MySQL 同款：**先保护 WAL 现场 → 全备恢复新实例 → 回放到误删前一秒 → 校验回切**，升级防备是延迟从库。工具三强：pgBackRest/Barman/WAL-G。


---

## Q9. 逻辑解码：PG 的 Canal 通道

**问题：** 怎么把 PG 的变更流实时喂给下游（缓存/ES/数仓）？逻辑槽是什么？Canal 的等价物是什么？

**答案：**

**一、原理：从物理 WAL 里"解读"出逻辑变更流**

```text
前提: wal_level = logical  → WAL 里多记 old/new 行镜像 + 关系标识(→Q1)
逻辑解码(logical decoding)按提交顺序重排事务, 交给输出插件渲染成下游格式
  → 消费位点由"复制槽(replication slot)"持久化钉住

复制槽:
  SELECT pg_create_logical_replication_slot('cdc_slot', 'pgoutput');
  pg_replication_slots 视图: active/restart_lsn/confirmed_flush_lsn/wal_status
  消费方式:
    SQL: pg_logical_slot_peek_changes / get_changes(peek 不推进, get 推进位点)
    流式: pg_recvlogical 或 walsender 协议 START_REPLICATION SLOT ... LOGICAL
```

**二、三个输出插件分工**

| 插件 | 来源 | 输出 | 场景 |
|---|---|---|---|
| pgoutput | 内置 | 二进制协议 | 原生逻辑复制（CREATE PUBLICATION/SUBSCRIPTION）专用 |
| test_decoding | contrib | 人读文本 | 调试/学习 |
| wal2json | 第三方 | JSON 事件 | 自研消费端 |

```text
test_decoding 输出长相:
  table public.t: INSERT: id[integer]:1 name[text]:'x'
  table public.t: UPDATE: name[text]:'x' -> 'y'   (带 old key)
  table public.t: DELETE: id[integer]:1
```

**三、Canal 的等价物：Debezium（+ Kafka Connect）**

```text
MySQL 生态: Canal 伪装从库拉 binlog 解析 ROW 事件 → 投递 Kafka/下游
PG 生态:    Debezium 连 PG 的逻辑槽(wal2json/pgoutput) 拉 WAL 解码 → Kafka
对应关系:   binlog ←→ WAL(logical); dump 线程 ←→ 复制槽消费; ROW 镜像 ←→ old/new 镜像
原生逻辑复制(PUBLICATION/SUBSCRIPTION)只解决 PG→PG;
跨库 CDC 一律走 逻辑解码 + Debezium/自研(wal2json)
局限(必答): 逻辑流里只有 DML 行变更(TRUNCATE PG11+ 可传),
  DDL 不在逻辑流 —— 加字段要靠下游 schema 演进策略配合
```

**四、槽的第一运维陷阱**

```text
消费端宕机/卡死 → 槽钉住 WAL: 从 restart_lsn 起的段全部不许复用/删除
  → pg_wal 持续膨胀 → 磁盘写满(归档坏了的放大版)
兜底: PG13+ max_slot_wal_keep_size 限流, 超限槽标记 invalid 丢弃保护主库
  (代价: 下游必须全量重新初始化)
物理备库对应物: hot_standby_feedback 让备库向主库回报 xmin, 防主库 vacuum
  清掉备库还在用的行版本 —— 代价同样是主库膨胀
```

**面试收束：** PG 的 CDC = wal_level=logical（WAL 多记行镜像）+ 复制槽（钉消费位点）+ 输出插件（pgoutput 服务原生逻辑复制、test_decoding 调试、wal2json 喂 JSON）+ Debezium 做 PG 版 Canal；两大追问点必答——槽不消费会让 pg_wal 爆盘（PG13 max_slot_wal_keep_size 兜底、代价是下游全量重建），DDL 不进逻辑流（schema 演进要下游配合）。这与 binlog 生态的分工完全对位：**binlog 是"天生的逻辑日志"，逻辑解码是"从物理日志派生的逻辑视图"——派生品更克制，但主库物理层（复制/PITR）天然统一**。

---

## Q10. 服务器日志与慢查询

**问题：** 慢 SQL 日志怎么配？执行计划怎么自动抓？日志怎么聚合分析？WAL 怎么离线解剖？

**答案：**

**一、服务器日志：统一入口 postgresql.log**

```text
PG 没有独立 error log/slow log/general log 分文件 —— 一切进统一日志流,
  按消息级别(log_min_messages)与类别区分
logging_collector = on        # 抓 stderr 落盘(改后需重启)
log_destination = 'csvlog'    # csvlog 字段固定(会话id/时长/语句...); PG15+ 支持 jsonlog
log_directory = 'log'  log_filename = 'postgresql-%a.log'
log_rotation_age = 1d  log_rotation_size = 100MB  log_truncate_on_rotation = on
常用开关:
  log_min_duration_statement = 500   # 慢日志阈值 ms, -1 关闭; 生产 200~1000
  log_statement = none               # none/ddl/mod/all, 全量记录代价大别常开
  log_lock_waits = on                # 锁等待超 deadlock_timeout(1s) 记录
  log_temp_files = 0                 # 记录所有落盘临时文件(内存不够的证据)
  log_min_error_statement = ERROR    # 错误语句连带记录
```

**二、慢日志 + 自动执行计划（对应 slow log + EXPLAIN 工作流）**

```text
auto_explain: 超阈值自动把执行计划写进日志 —— 慢在"哪一步"的直接证据
  shared_preload_libraries = 'auto_explain'   # 会话级也可 LOAD 'auto_explain'
  auto_explain.log_min_duration = 500
  auto_explain.log_analyze = on               # 带真实行数(有开销, 排查期开)
  auto_explain.log_buffers = on               # 带命中/读页数
分析链路(对应 pt-query-digest): 日志(csvlog) → pgBadger 生成 HTML 报告
  (TOP 慢查询/时段分布/锁等待/检查点) → 逐条 EXPLAIN (ANALYZE, BUFFERS)
库内自省(常常更好): pg_stat_statements 扩展 —— TOP SQL 按总耗时/调用数/平均耗时,
  不依赖日志, shared_preload_libraries 一开即用
```

**三、pg_waldump：WAL 的离线解剖台**

```bash
pg_waldump -p $PGDATA/pg_wal -s 0/15000020 -e 0/16000000          # 区间
pg_waldump -p $PGDATA/pg_wal --rmgr=Heap -t 1                     # 只看堆记录
pg_waldump -p $PGDATA/pg_wal --stats                              # 按 rmgr 统计

# 输出长相(与 Q1 记录结构对上):
# rmgr: Heap        len (rec/tot):     54/  179, tx: 742, prev 0/015EFC8,
#       desc: INSERT off 2 flags 0x00, blkref #0: rel 1663/16384/16385 blk 0 FPW
# rmgr: Transaction len (rec/tot):     34/   34, tx: 742, prev 0/01600A8,
#       desc: COMMIT 2026-12-08 10:00:00.123 CST
# rel 1663/16384/16385 = 表空间/数据库/relfilenode; FPW = 该块带整页镜像
用途: 定位"谁在写爆 WAL"(FPI 大户 → 查是否刚做完 checkpoint + 批量改)
      / 恢复演练前核对区间 / 精确 LSN 恢复点的考古
```

**四、广义日志清单（对照 MySQL Q8）**

```text
写给机器重放的:  WAL(物理, →Q1~Q5) + 归档副本(→Q8) + 逻辑解码流(→Q9)
写给人看的:      postgresql.log(错误/慢查询/锁等待/检查点, →本问)
配套小日志:      CLOG/subtrans/multixact/commit_ts(→Q6, PG 特有)
监控补充:        pg_stat_statements(库内 TOP SQL) / pg_stat_wal(PG14+, WAL 产出统计)
```

**面试收束：** PG 的"人读日志"是统一单流（logging_collector + csvlog/jsonlog），慢日志 = log_min_duration_statement，再加 auto_explain 把执行计划自动钉在慢语句旁边——这是比 MySQL slow log 多出的一环；聚合用 pgBadger（pt-query-digest 对位），库内自省用 pg_stat_statements；WAL 侧 pg_waldump 按 rmgr/区间解剖，FPI 统计直接回答"谁写爆了 WAL"。一句话分层：**WAL 管一致性，归档/逻辑流管历史与同步，服务器日志管可观测性——三线并行，各答一个问题。**

---

## 速查卡

```text
问: WAL 记录结构?          → 段(16MB)→页(8KB+20B页头)→记录: XLogRecord 24B(xl_tot_len/xl_xid/xl_prev/xl_info/xl_rmid/xl_crc) + block ref + rmgr 数据
问: 什么是 physiological?  → 定位物理(哪一页)操作逻辑(INSERT/UPDATE...), rmgr 分诊重放; 与 InnoDB MLOG_REC_INSERT 同族
问: FPW 是什么?            → checkpoint 后每页首改记整页镜像, 治 torn page(PG 不需要 doublewrite 的原因); 代价 FPI 洪峰, wal_compression 减肥
问: wal_level 三档?        → minimal(仅恢复)/replica(默认, 复制+PITR)/logical(+行镜像, 逻辑解码 CDC)
问: LSN 怎么用?            → 64 位字节偏移 X/Y; pg_wal_lsn_diff 量距离; pd_lsn 铁律: 刷页前先 XLogFlush 到页头 LSN —— WAL 先行的页级闸门
问: PG 为什么不要 binlog?  → 单引擎+单一权威日志; 循环的 pg_wal + 不循环的归档; 逻辑出口靠逻辑解码; 代价: 闪回/异构复制弱
问: 提交可靠性参数?        → fsync(永开) + wal_sync_method + synchronous_commit 六档(off/local/remote_write/on/remote_apply); 默认 on ≈ 双1+半同步
问: 组提交?                → commit_delay+commit_siblings 显式攒批, 9.6+ 排队事务自动共享刷盘; SSD 默认 0
问: checkpoint 何时触发?   → checkpoint_timeout(5min) / WAL 增量近 max_wal_size(1GB) / 手动; completion_target 0.9 摊成坡; 告警 too frequently = 调大 max_wal_size
问: CLOG 是什么?           → pg_xact 每事务 2bit(IN_PROGRESS/COMMITTED/ABORTED/SUB_COMMITTED), 可见性事实源, hint bits 只是缓存
问: subtrans/multixact?    → 保存点父链 / 多事务共享行锁(multixact 也回卷); SLRU 缓冲独立, PG16 可配, pg_stat_slru 看命中
问: 崩溃恢复流程?          → startup 从 pg_control redo 点重放: CRC 挡残尾, pd_lsn 幂等, FPW 治半页; 未提交事务 CLOG 判不可见 → 无 undo 无需回滚
问: 为什么不要 2PC 对账?   → 只有一份权威日志, 提交=WAL 里一条 COMMIT; MySQL 2PC 是为协调 redo+binlog 两份日志而生; PREPARE TRANSACTION 是 XA, 别混
问: 误删怎么恢复?          → 先 pg_switch_wal 保护归档现场 → 基础备份恢复新实例 → recovery.signal + recovery_target_time 回放到误删前一秒 → 导回; 防复发: 延迟从库
问: 逻辑解码?              → wal_level=logical + 复制槽(钉位点) + 插件(pgoutput/test_decoding/wal2json) + Debezium=PG 版 Canal; 槽不消费=pg_wal 爆盘(max_slot_wal_keep_size 兜底); DDL 不进逻辑流
问: 慢查询怎么抓?          → logging_collector + log_min_duration_statement + auto_explain(自动带计划); pgBadger 聚合 / pg_stat_statements 库内 TOP; pg_waldump 解剖 WAL
```

一句话：**PG 用一份 WAL 走天下——physiological 格式 + rmgr 分诊让它重放得快，FPW 让它治得了半页，pd_lsn 让它守得住"WAL 先行"，归档让历史不丢，逻辑解码让下游能读；MySQL 的 redo/binlog/undo 三件套在 PG 被"WAL + CLOG + 归档"重新分工，面试的全部考点都藏在"同一职责，两个架构分别由谁承担"。**
