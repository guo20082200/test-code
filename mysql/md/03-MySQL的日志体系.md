# MySQL 日志体系

> 执行链路与崩溃恢复的全景深挖见《00-SQL执行全链路.md》。

## 目录

1. 三大日志的格式
2. 有了 binlog 为什么还要 redo log
3. redo log 写满了会怎样？参数怎么定？
4. 双 1 参数与组提交
5. 两阶段提交与崩溃恢复对账
6. undo 表空间膨胀与回收
7. binlog 的用途盘点与误删恢复
8. 广义日志清单

## 问题索引

| 编号 | 问题 | 关键词 |
|---|---|---|
| [Q1](#q1-三大日志的格式) | undo / redo / binlog 三大日志的格式分别是什么？ | 物理逻辑光谱、physiological、ROW 行镜像 |
| [Q2](#q2-有了-binlog-为什么还要-redo-log) | 有了 binlog 为什么还要 redo log？反过来呢？ | WAL、粒度错位、循环 vs 追加 |
| [Q3](#q3-redo-log-写满了会怎样参数怎么定) | redo log 写满了会怎样？容量与 buffer 怎么定？ | 75%/90% 水位、innodb_redo_log_capacity、刷脏毛刺 |
| [Q4](#q4-双-1-参数与组提交) | 双 1 参数各取值的含义与风险窗口？组提交怎么救性能？ | flush_at_trx_commit、sync_binlog、fsync 摊薄 |
| [Q5](#q5-两阶段提交与崩溃恢复对账) | redo 与 binlog 为什么必须两阶段提交？崩溃后怎么对账？ | prepare、XID、binlog 当裁决证人 |
| [Q6](#q6-undo-表空间膨胀与回收) | undo 什么时候能回收？长事务为什么撑爆 undo 表空间？ | purge、最老 Read View、长事务治理 |
| [Q7](#q7-binlog-的用途盘点与误删恢复) | binlog 有哪些用途？误删数据怎么恢复？ | Canal、闪回、PITR、延迟从库 |
| [Q8](#q8-广义日志清单) | 除了三大日志还有哪些日志？慢查询日志怎么配？ | error/slow/general、pt-query-digest |

## 考点导览（追问链 → 题目）

1. redo log 追问链：为什么需要 redo（WAL 预写日志思想：先写日志后改数据，崩溃后重放）→ Q2；物理 vs 逻辑的本质（记录页的物理变更 vs 记录 SQL 语义）→ Q1；LSN、checkpoint 机制、`innodb_redo_log_capacity`（8.0.30 前 `innodb_log_file_size`）与 `innodb_log_buffer_size` 定值 → Q3。
2. binlog 追问链：statement / row / mixed 选型 → Q1；写入时机与 `sync_binlog`、双 1 与组提交 → Q4；两阶段提交与崩溃恢复对账（redo 有 prepare + binlog 完整才提交）→ Q5；用途盘点（主从复制、Canal、闪回、误删恢复）→ Q7。
3. undo log 追问链：与 MVCC/回滚的关系 → Q1 + Q6（MVCC 全解见《02-mysql存储引擎》）；表空间膨胀与回收（`innodb_max_undo_log_size`、purge 线程）→ Q6。
4. 杂项：error / slow / general log → Q8。

---

## Q1. 三大日志的格式

**问题：** undo log / redo log / binlog 三大日志的格式分别是什么？

**答案：**

三种日志是"物理-逻辑光谱"上的三个点——redo 是**物理日志**、undo 是**逻辑日志**、binlog 是**逻辑日志**，格式设计完全由各自的使命决定。

### 一、redo log：物理日志（physiological 物理逻辑混合格式）

**设计目标**：崩溃后**快速重放**，必须精确到"哪一页哪个偏移改了什么"。

**记录结构：**

```text
┌──────────┬──────────┬──────────┬──────────┬──────────┐
│ type(1B) │ space id │ page no  │ 偏移量    │ 改动数据  │
└──────────┴──────────┴──────────┴──────────┴──────────┘
```

```text
type 的常见分类 —— "物理逻辑混合"的关键:
  MLOG_1BYTE / MLOG_2BYTE / MLOG_4BYTE / MLOG_8BYTE
      纯物理: "某页某偏移的 N 字节改成 X" (如改页头字段)
  MLOG_REC_INSERT / MLOG_REC_UPDATE_IN_PLACE / MLOG_REC_DELETE_MARK
      物理定位 + 逻辑操作: "在 space N page M 上执行'插入记录', 内容是..."
      → 重放不需要解析 B+ 树, 但操作本身是逻辑语义
```

这就是 **physiological logging** 的含义：**定位是物理的（精确到页），操作是逻辑的（插入/更新/删除标记）**——比纯物理格式省空间，比纯逻辑格式重放快。

**文件组织：**

```text
老版本: ib_logfile0 / ib_logfile1 两个固定大小文件循环写
8.0.30+: #innodb_redo/ 目录下 32 个固定文件轮转
基础单位: 512 字节一个 block (对齐老式磁盘扇区的原子写)
  block = 12B 头(block no, 校验和...) + 496B 日志体 + 4B 尾(校验和)
写满循环 → checkpoint 推进决定哪些可覆盖 (呼应 Q3 的水位机制)
```

### 二、undo log：逻辑日志（"反向操作"格式）

**设计目标**：回滚 + MVCC 版本链，记录**修改前的旧值**，回滚时执行**逆操作**。

**三种记录类型（对应三种 DML）：**

```text
TRX_UNDO_INSERT_REC    INSERT 的 undo
TRX_UNDO_UPD_EXIST_REC UPDATE 的 undo (非主键更新)
TRX_UNDO_DEL_MARK_REC  UPDATE 主键 / DELETE 的 undo
```

**记录结构（以 UPDATE 的 undo 为例）：**

```text
┌─────────┬─────────┬─────────┬──────────┬─────────────────┐
│ 长度/类型│ table_id│ trx_id  │ roll_ptr │ 旧值(整行/被改列)│
└─────────┴─────────┴─────────┴──────────┴─────────────────┘
```

```text
字段解读:
  type + table_id: 逆操作作用到哪张表
  trx_id:          哪个事务写的 → MVCC 可见性判断用
  roll_ptr:        指向更老版本 → 版本链的"next"指针(链式串联)
  旧值:            回滚的原料
     INSERT undo 只存主键(回滚=删掉它; 提交即 purge, 见 Q6)
     UPDATE/DELETE undo 存完整旧值(供快照读, purge 必须延迟, 见 Q6)
```

**文件组织：**

```text
undo tablespace (undo_001/undo_002) → rollback segment(回滚段)
  → undo slot → undo log page (16KB)
链式追加写; purge 线程按"还有没有快照需要"判断后回收
```

### 三、binlog：逻辑日志（三种 statement 格式）

**设计目标**：复制与恢复，**跨引擎、跨库可重放**——记录"做了什么"而非"哪一页改了什么"。

**格式一：STATEMENT —— 记 SQL 原文**

```text
binlog 里就是 UPDATE t SET name='X' WHERE id=100 这条语句本身
优点: 日志量小
致命缺陷: 不安全语句重放结果可能不同:
  NOW()/UUID()/LIMIT 无 ORDER BY/触发器/自增并发交错...
  → 主从可能不一致
```

**格式二：ROW —— 记行数据变更（8.0 默认，生产标准）**

```text
一个事务的事件序列:
  GTID_LOG_EVENT   (事务标识)
  QUERY_LOG_EVENT  (BEGIN)
  TABLE_MAP_EVENT  ("要改的表 t, 列结构定义是这个")
  UPDATE_ROWS_EVENT (行变更: before image + after image 成对)
  XID_LOG_EVENT    (提交)

三种行事件:
  WRITE_ROWS_EVENT  = INSERT  (只有 after image)
  UPDATE_ROWS_EVENT = UPDATE  (before + after 两份)
  DELETE_ROWS_EVENT = DELETE  (只有 before image)
```

```text
行镜像详细程度由 binlog_row_image 控制:
  FULL(默认)  完整整行   → 最安全, 日志最大
  MINIMAL     只含必要列  → 日志小, 从库靠 PK 定位
  NOBLOB      非必要不动 BLOB
(这也是无主键表复制慢的根源: MINIMAL 下从库无索引可定位 → 全表扫)
```

**格式三：MIXED** —— 默认 STATEMENT，遇到不安全语句自动切 ROW（折中，不如直接 ROW 确定性高）。

**event 物理结构：**

```text
binlog.000001, binlog.000002, ... 顺序追加 + binlog.index 清单
每个 event:
┌─────────── 通用头 19B ───────────┬──── body ────┐
│ timestamp │ type │ server_id │ 长度│ 事件的载荷    │
│           │      │ (复制防环) │     │ (按type解释) │
└───────────┴──────┴───────────┴─────┴──────────────┘
```

### 四、三日志格式对比总表

| | redo log | undo log | binlog |
|---|---|---|---|
| 层级 | InnoDB | InnoDB | Server 层 |
| 日志性质 | 物理（physiological） | 逻辑（反向操作） | 逻辑（3 种格式） |
| 记什么 | 页级改动（space+page+offset+值） | 修改前的旧值 | 语句原文 / 行变更镜像 |
| 格式颗粒 | 512B block 循环写 | 页内链式记录 | event 流顺序追加 |
| 主要用途 | 崩溃恢复重放（WAL） | 回滚 + MVCC 版本链 | 主从复制 + 时间点恢复 |
| 生命周期 | 循环覆盖（checkpoint 推进） | 事务结束不即删，purge 延迟回收 | 保留到过期/手动清理 |
| 为什么是这个格式 | 重放要快 → 越物理越快 | 回滚要逆操作 → 存旧值 | 跨引擎跨库 → 越逻辑越通用 |

**面试收束：** 三者是"物理-逻辑光谱"上的三个点——redo 最物理（页+offset），重放最快，为崩溃恢复而生；binlog 最逻辑（SQL 或行镜像），最通用，为复制而生（不能太物理：不同库的页布局可能不同）；undo 介于其中，存"逆操作所需的旧值"，为回滚和 MVCC 而生。记住一句话：**格式的形状由使命决定——恢复要快所以物理，复制要通用所以逻辑，回滚要逆操作所以存旧值。**

---

## Q2. 有了 binlog 为什么还要 redo log

**问题：** binlog 已经能记下所有变更，为什么 InnoDB 还要再造一套 redo log？反过来，有了 redo 为什么还要 binlog？

**答案：**

总纲一句话：**binlog 是 Server 层的"记账先生"（记发生了什么），redo 是引擎层的"施工日志"（记每一页怎么改的）——一个为跨机通用而生，一个为本机崩溃恢复而生，互不可替代。**

### 一、为什么有了 binlog 还要 redo log

1. **粒度错位：binlog 做不了页级崩溃恢复。**
   binlog 只记逻辑操作（SQL 原文或行镜像），不知道"哪一页哪个偏移改了什么"。崩溃后拿 binlog 重放 = 把 SQL 重新执行一遍：需要完整执行器路径（找页、走 B+ 树），更无法处理"数据页写了一半"的中间态。redo 记物理位置，重放是机械的"按位置写字节"，不需要执行器参与——**"先写日志、后写数据"这个 WAL 顺序承诺，只有页粒度的物理日志给得起。**
2. **时机错位：binlog 提交时才写，撑不住执行中途的崩溃。**
   一个跑了 10 分钟的大事务，期间内存脏页可能已部分刷盘，而 binlog 要等 commit 才落盘。此时崩溃，binlog 里没有这个事务，那些"改了一半"的页靠谁恢复/回滚？靠 redo 重放 + undo 回滚——而 **undo 页本身的修改也要靠 redo 保护**（三层嵌套：redo 保护 undo，undo 负责回滚）。
3. **层级错位：binlog 是 Server 层、全引擎共享的。**
   MyISAM 也有 binlog，但崩溃后照样表损坏——Server 层日志救不了页一致性。redo 是 InnoDB 私有，才是引擎自愈的根基。

### 二、反向：有了 redo 为什么还要 binlog

1. **redo 循环写，历史保不住。** checkpoint 推过就被覆盖，天然是滑动窗口；复制和按时间点恢复（PITR）需要从任意位点起完整、永不丢失的变更历史——只有追加写的 binlog 做得到。
2. **redo 太物理，跨实例不通用。** "space N page M offset X 改成 Y" 依赖两台机器页布局完全一致，主从的页号推进根本无法保证同步。ROW 格式的行镜像放之四海皆准（呼应 Q1：格式的形状由使命决定）。
3. **redo 管不了 Server 层事件。** DDL、`GRANT` 等复制需要走 binlog；审计、闪回、Canal 监听也都建立在 binlog 上（→ Q7）。

**面试收束：** 两者不是冗余而是分工——**redo 保"本机崩溃不丢不烂"，binlog 保"跨机可复制可回放"**；问"谁能替代谁"都是伪命题，MySQL 用两阶段提交（Q5）把这两份互不可替代的日志绑成一个原子提交。

---

## Q3. redo log 写满了会怎样？参数怎么定？

**问题：** redo log 写满了会发生什么？容量（`innodb_redo_log_capacity` / 8.0.30 前 `innodb_log_file_size`）与 `innodb_log_buffer_size` 怎么定？

**答案：**

### 一、写满的时序——毛刺从哪来

```text
redo 空间使用水位 (checkpoint age 占容量的比例):
  < 75%    正常巡航: 后台线程悠闲刷脏, checkpoint 慢慢推进
  ≥ 75%    异步加速刷脏 (后台线程被迫提速)
  ≥ 90%    同步刷脏: 用户写入线程被阻塞, 亲自下场帮刷脏
  100%     彻底写不动: 所有更新挂起, 等刷脏推进 checkpoint 腾出空间
```

redo 是固定大小的环形空间，新日志一旦追上 checkpoint：**所有更新事务挂起 → 全力刷脏推进 checkpoint → 业务写入毛刺/QPS 掉底**。这就是"redo 太小 → 频繁逼近水位 → 周期性写抖动"的完整因果链（刷脏与 checkpoint 的互动详见《02-mysql存储引擎》UPDATE 全链路）。

### 二、参数定值

```text
容量 —— 决定"多久被覆盖一圈":
  8.0.30 前: innodb_log_file_size × innodb_log_files_in_group(默认2), 改需重启
  8.0.30+:  innodb_redo_log_capacity (总容量, 动态参数免重启; 默认 100MB 偏小)
  经验值: 容纳"峰值写入 0.5~1 小时"的量
    太小 → 频繁触发 75%/90% 水位 → 刷脏毛刺
    太大 → 崩溃恢复要重放的段变长 → 重启变慢

log buffer —— 事务运行期的暂存区 (innodb_log_buffer_size, 默认 16MB):
  写盘时机: 事务提交 / 每秒后台线程 / buffer 接近写满
  常规业务默认够用; 只有"大事务"(单事务改百万行) 才需要调大,
  避免事务执行中途反复刷盘
```

### 三、监控入口

`SHOW ENGINE INNODB STATUS` 的 LOG 段：`Log sequence number` 与 `Last checkpoint at` 的差值即 checkpoint age——持续大于容量 75% 就是"马上要写满"的预警。

**面试收束：** redo 容量调优一句话——**容量买的是"刷脏的时间余量"**：够大，后台刷脏永远跑得赢写入；太小，用户线程就要亲自下场刷脏，毛刺必然周期性出现。8.0.30 后 `innodb_redo_log_capacity` 动态可调，这个曾经的"改参数必须重启"的运维难题已消失。

---

## Q4. 双 1 参数与组提交

**问题：** `innodb_flush_log_at_trx_commit` 与 `sync_binlog` 各取值的含义与风险窗口？"双 1"的代价是什么？组提交怎么救？

**答案：**

### 一、两参数速查表

| 取值 | innodb_flush_log_at_trx_commit（redo） | sync_binlog（binlog） |
|---|---|---|
| 1 | 每次提交都真正 fsync | 每次提交都真正 fsync |
| 0 | 提交不等；每秒由后台线程写盘+刷盘 | 不主动 fsync，交由 OS 决定 |
| 2 | 提交时只 write 到 OS 缓存，不 fsync | （N 语义）攒满 N 个事务才 fsync 一次 |

### 二、风险窗口（丢失边界）

- redo=0：**mysqld 宕机就丢最近 1 秒**的已提交事务；
- redo=2：mysqld 崩溃不丢（数据还在 OS 缓存），**OS/主机宕机丢 1 秒**；
- sync_binlog=0/N：**主机掉电丢 binlog 尾巴**——注意丢的不是主库数据（redo=1 时主库完整），丢的是从库——**主从从此分叉**，比丢数据更隐蔽；
- **双 1 = RPO 0**：任何已提交事务机器掉电也不丢，金融级标配。

### 三、组提交（group commit）救性能

```text
单事务: 每次 commit 都要 fsync(redo) + fsync(binlog) —— 低并发下 TPS 被 fsync 主导
组提交: 并发提交的事务排进队列, 一整批合并成 1 次 fsync
  binlog 组提交三阶段队列: flush(写 OS 缓存) → sync(统一 fsync) → commit(引擎提交)
  8.0 中 redo 的落盘也并入统一调度(binlog 为协调者)
效果: 并发越高, 平均每事务的 fsync 成本越接近 0, 双 1 的吞吐损失被摊薄
```

生产普遍敢开双 1 的底气：一是组提交摊薄 fsync，二是再配合半同步做到主从均不丢（→《04-主从复制》）。

**面试收束：** 双 1 定的是**"提交边界 = 日志真正落盘"**，组提交定的是**"把 fsync 的固定成本摊到一批事务上"**——前者是可靠性选择，后者是让这个选择付得起代价的工程手段。只有业务明确容忍秒级丢失（日志类、统计类库）才敢降档到 0/2 + sync_binlog=100 一类组合。

---

## Q5. 两阶段提交与崩溃恢复对账

**问题：** redo 与 binlog 为什么必须两阶段提交？崩溃恢复时怎么"对账"？不搞 2PC 会出什么事故？

**答案：**（速答版；逐步深挖见《02-mysql存储引擎》UPDATE 全链路与《00-SQL执行全链路》）

### 一、为什么必须：两份独立日志要一个共同裁决点

redo（引擎层）与 binlog（Server 层）是两个独立文件、独立落盘节奏，各写各的必然出现"一份落盘、另一份没落"的中间态。推演两种灾难：

```text
先 redo 后 binlog: 主库恢复时 redo 完整 → 提交; binlog 没写 → 从库永远缺这条
                   → 主从不一致且极难察觉
先 binlog 后 redo: 主库恢复时 redo 不完整 → 回滚; binlog 已写 → 从库多执行了
                   → 从库多出脏数据
```

2PC 把两份日志的完整绑定成原子动作：**redo 先落盘但只标 prepare（亮底牌不表态）→ binlog 写入并 fsync（裁决依据先固定）→ redo 补 commit 标记（表态）**。

### 二、崩溃恢复的对账规则

```text
重启后扫描 redo, 对每个 prepare 状态的事务拿 XID 去 binlog 里找:
  redo=prepare + binlog 完整  → 补提交 (从库有这条, 主库必须有)
  redo=prepare + binlog 缺失  → 回滚     (从库没有, 主库也不能有)
  redo=commit                → 无事发生
```

裁决标准是"以 binlog 为准"——因为 **binlog 完整与否决定了从库有没有这条**：本机一致性与主从一致性被同时保住。

**面试收束：** 2PC 的本质不是性能机制，而是**让 binlog 成为 redo 的"裁决证人"**——两份日志谁都不能单独决定事务命运，必须互相对账。追问"为什么顺序不能反"，答：反了之后崩溃窗口里承诺（redo commit）先于裁决依据（binlog）落盘，对账就失去了唯一的仲裁物。

---

## Q6. undo 表空间膨胀与回收

**问题：** undo 什么时候能被回收？长事务为什么能撑爆 undo 表空间？怎么监控治理？

**答案：**

### 一、前置知识：Read View 与版本链速解

**多版本存在哪：** 最新版本永远在聚簇索引行上，旧版本被搬到 undo log，靠隐藏列 `roll_ptr` 串成链——读时从最新值出发沿链回爬，直到找到"我能看见"的版本：

```text
聚簇索引行:  [ v5 最新值 | roll_ptr ] ──→ undo: v4 ──→ undo: v3 ──→ undo: v2 ...
```

**读哪个版本——由 Read View 决定，且分隔离级别：** 事务读到的不是"某一时刻的版本"，而是"Read View 允许它看见的最新已提交版本"。

```text
RR:  Read View 在第一次快照读时创建, 整个事务复用
     → 无论后面改了多少次, 读到的都是第一次读那一刻的版本
RC:  每条 SELECT 都新建 Read View
     → 别人提交了, 下一条 SELECT 就能看见
```

### 二、回收条件——双条件缺一不可

1. 事务已提交；
2. **没有任何活跃 Read View 还需要它的旧版本**（全库"最老快照"决定回收下限）。

purge 线程按此推进（INSERT 的 undo 提交即可删；UPDATE/DELETE 的 undo 必须等快照——因为要供 MVCC 快照读）。

**条件 ② 的机制拆解——purge 水位线：**

```text
undo 历史轴:   [ u1 ] [ u2 ] [ u3 ] [ u4 ] [ u5 ] → 新
                                 ↑
              purge 水位线: 之前的可删, 之后的一个都不能动
```

三个关键性质：

1. **只进不退**：历史只能被消费不能凭空消失，水位单调前移；
2. **移动是"果"不是"因"**：确认"没人需要"才前移（与 checkpoint 的因果方向相同——刷脏是因，checkpoint 前移是果；这里"快照死光"是因，水位前移是果）；
3. **高度由最老的消费者决定**：最老 Read View 不死，水位被钉死，后面堆再多也不动。

这个模式在 InnoDB 出现了两次——**redo 的 checkpoint 与 undo 的 purge 水位是同一个哲学**：

| | redo log | undo log |
|---|---|---|
| 回收指针 | checkpoint 位点 | purge 水位 |
| 压住指针的 | 脏页还没刷回 .ibd | 还有活跃 Read View 需要旧版本 |
| 指针前移的条件 | 对应数据页已落盘 | 对应旧版本没人再读 |
| 指针不动的后果 | redo 空间耗尽 → 写入阻塞 | undo 膨胀 → 磁盘满、快照读变慢 |

**Read View 的释放时机（易错点）：** 不是"读完就释放"，而是**"事务结束（commit/rollback）才释放"——RR 下哪怕读完之后一个字都不再读，只要事务不提交，Read View 就一直活着**（这正是长事务事故最常见形态：SELECT 一次后去干别的逻辑，忘了提交，Read View 压全库 undo 几小时）。且释放是"准许回收"，purge 执行清理是异步的——完整因果链：

```text
事务提交 → Read View 释放 → 最老快照水位前移 → purge 线程获准清理 → undo 空间回收
```

任何一环卡住（事务不提交 / purge 跟不上），undo 表空间都会膨胀。

### 三、长事务的链式灾难

```text
长事务(跑数小时的报表 / 忘了提交的交互式会话)
  持有全库最老 Read View
  → 从它开启之后产生的所有 undo 版本一个都不能 purge
  → undo 表空间持续膨胀: 磁盘写满 + 快照读沿版本链越爬越深变慢
  → 它还持锁阻塞别人 → 别人的事务结束不了 → 别人的 undo 也清不掉 (连锁)
```

**易错辨析——战场在磁盘不在内存：** undo 表空间是磁盘文件（undo_001/undo_002），长事务的直接后果是**磁盘写满**，不是内存溢出。Read View 本身只是几百字节的内存结构，"不释放"几乎不占内存——真正的灾难是它钉住磁盘上的 undo 不让删。内存吃紧只有一个间接路径：被阻塞的事务堆积 → 连接数暴涨 → 会话内存开销累积。面试把"内存溢出"说成"磁盘写满"是关键区分点。

### 四、监控与治理

```text
监控:  information_schema.innodb_trx —— 最老事务的 trx_started 与耗时
       undo_001 / undo_002 文件大小趋势
参数(8.0): innodb_max_undo_log_size(默认 1G, 超过触发自动 truncate)
       innodb_purge_rseg_truncate_frequency —— purge 触发 truncate 的检查频率
       8.0 默认 2 个独立 undo 表空间, 支持在线 truncate 轮转(免重启)
根治:  杀长事务; 交互式客户端强制 autocommit; 报表类查询改走从库/数仓
```

**面试收束：** undo 的生命周期一句话——**提交不等于死亡，最后一个需要它旧版本的快照死亡才是死亡**。完整链条：事务提交 → Read View 释放 → purge 水位前移 → 空间回收，任何一环卡住都膨胀。所有 undo 膨胀事故的根都是同一个：一个迟迟不死的最老 Read View（它自己几乎不占内存，压住的是磁盘上的 undo）；治理方案永远指向"消灭长事务"。

---

## Q7. binlog 的用途盘点与误删恢复

**问题：** binlog 除了主从复制还有什么用途？误删表 / 误改数据后怎么恢复？

**答案：**

### 一、四大用途

1. **主从复制**（→《04-主从复制》）；
2. **实时数据同步（CDC）**：Canal 把自己伪装成从库的 dump 线程拉 binlog，解析 ROW 事件的 before/after image 投递下游（ES、缓存、数仓、消息队列）——数据同步的事实标准；
3. **闪回（flashback）**：ROW 格式的 UPDATE 自带 before image，把它和 after 调换即可生成"反向 SQL"抵销误操作——开源工具 binlog2sql / MyFlash（前提 binlog_format=ROW + binlog_row_image=FULL）；
4. **PITR（按时间点恢复）**：全量备份 + binlog 重放到指定时刻。

### 二、误删恢复实操 rundown（场景题标准动作）

```text
误操作: DROP TABLE / DELETE 忘带 WHERE
① 保护现场: 立即备份当前全部 binlog 文件(防过期自动删除/覆盖)
② 找最近全量备份 + 备份工具记录的 binlog 位点(或 GTID)
③ 全备恢复到新实例(不动线上库)
④ mysqlbinlog 从备份位点解析重放到误操作前一条为止(--stop-position)
   跳过误删语句后, 继续重放之后的合法事务
⑤ 数据校验 → 灰度回切
防复发: 延迟从库(CHANGE REPLICATION SOURCE TO SOURCE_DELAY=3600,
        主库误删时从库还没执行到, 直接从从库导回)、业务账号权限最小化、定期恢复演练
```

**面试收束：** binlog 的全部价值来自两条性质——**完整历史 + 逻辑通用**（可重放、可解析、可反演）：复制、CDC、闪回、PITR 全是这两个性质的变体。误删恢复的纪律第一条不是"怎么恢复"，而是"**先保护 binlog 现场**"——binlog 被覆盖或 expire 清掉之前没备份，神仙也救不了。

---

## Q8. 广义日志清单

**问题：** 除了 redo / undo / binlog，MySQL 还有哪些日志？慢查询日志怎么配置和分析？

**答案：**

```text
Server 层可观测性日志:
  error log    log_error + log_error_verbosity    启动/运行错误, 排障第一入口
  slow log     慢查询日志(核心):
               long_query_time(默认 10s, 生产常调到 0.1~1s)
               log_queries_not_using_indexes(记录未走索引的查询, 噪声多时配合
                 log_throttle_queries_not_using_indexes 限流)
               min_examined_row_limit(过滤小表噪声)   log_output(FILE|TABLE)
  general log  全量 SQL 记录, 开销大默认关, 只在抓现场时短暂开启
引擎/复制层:
  relay log    从库中继日志(→《04-主从复制》)
  ddl log      原子 DDL 期间使用, 对用户透明
```

分析链路：slow log → `mysqldumpslow` 或 `pt-query-digest` 聚合出 TOP SQL → `EXPLAIN` 逐个击破（衔接《07-MySQL性能优化和监控》）。

**面试收束：** 一句话分层——**三大日志管数据一致性（写给机器重放的），杂项日志管可观测性（写给人看的）**；后者面试真正会追问的只有 slow log 的参数与 pt-query-digest 工作流。

---

## 速查卡

```text
问: 三大日志的格式差异?            → redo 物理页级(重放快), undo 逻辑存旧值(回滚+MVCC), binlog 逻辑行镜像(跨库通用)
问: redo 与 binlog 为何互不可替代? → redo 循环写太物理只保本机崩溃恢复; binlog 追加写跨引擎, 保复制/PITR/CDC
问: redo 写满了会怎样?             → 75% 异步刷脏, 90% 同步刷脏阻塞用户线程, 100% 全停; 容量按峰值写入 0.5~1h 定
问: 双 1 是什么?                   → trx_commit=1 + sync_binlog=1 = RPO 0; 降档丢 1 秒, 丢 binlog 则主从分叉更隐蔽
问: 组提交解决什么?                → 并发事务攒批合并 1 次 fsync(flush→sync→commit 三阶段), 并发越高摊薄越狠
问: 两阶段提交与崩溃对账?          → redo prepare → binlog 落盘 → redo commit; 崩溃后拿 XID 查 binlog: 完整补提交, 缺失回滚
问: undo 什么时候能回收?           → 事务提交 + 无 Read View 需要旧版本; 最老快照不死 purge 水位不动, 灾难在磁盘写满不在内存
问: 误删数据怎么恢复?              → 先备份 binlog 现场 → 全备恢复新实例 → mysqlbinlog --stop-position 重放到误操作前
问: binlog 四大用途?               → 主从复制 / Canal CDC / 闪回(调换 before/after image) / PITR
问: 慢查询怎么排查?                → slow log → pt-query-digest 聚合 TOP SQL → EXPLAIN 逐个击破
```

一句话：**格式的形状由使命决定——redo 物理为恢复、binlog 逻辑为复制、undo 存旧值为回滚；两阶段提交以 binlog 为裁决证人把 redo 对账成一个原子提交，而一切回收都被最老消费者（checkpoint / purge 水位）钉住。**
