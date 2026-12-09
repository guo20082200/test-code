# PostgreSQL 事务与锁

> MVCC 的物理实现（元组头、HOT、TOAST）见《02-PostgreSQL存储引擎》；WAL 与提交落盘细节见《03-PostgreSQL的日志体系》；锁故障的监控与告警基线见《07-PostgreSQL性能优化和监控》。
> 本文以 PG 15/16 为准。

## 目录

1. Q1. ACID 的落地与事务边界
2. Q2. 长事务的危害与治理
3. Q3. 分布式事务简述
4. Q4. MVCC 完整原理
5. Q5. 快照读 vs 当前读
6. Q6. PG 锁类型全盘点
7. Q7. 行锁与"没有间隙锁"的推演
8. Q8. 死锁实战
9. Q9. 锁等待与阻塞排查
10. Q10. 热点行更新优化
11. Q11. 隔离级别矩阵与选型
12. Q12. 场景题：转账接口

## 问题索引

| 题号 | 问题 | 关键词 |
|---|---|---|
| [Q1](#q1-acid-的落地与事务边界) | ACID 分别靠什么组件实现？提交时 WAL 怎么落盘？ | CLOG、XLogFlush、synchronous_commit |
| [Q2](#q2-长事务的危害与治理) | 长事务为什么是 PG 的头号隐患？怎么发现和治理？ | xmin horizon、表膨胀、XID 年龄 |
| [Q3](#q3-分布式事务简述) | PG 的 PREPARE TRANSACTION 是什么？为什么默认关闭？ | 2PC、max_prepared_transactions、Citus |
| [Q4](#q4-mvcc-完整原理) | PG 的版本链和可见性判断规则，能现场推导吗？ | xmin/xmax、ctid、SnapshotData |
| [Q5](#q5-快照读-vs-当前读) | 快照读和当前读？PG 的 RR 真的没有幻读吗？ | FOR UPDATE、EPQ、40001 |
| [Q6](#q6-pg-锁类型全盘点) | PG 有哪些锁？为什么 PG 不需要意向锁？ | 8 种表锁、元组锁、MultiXact、advisory |
| [Q7](#q7-行锁与没有间隙锁的推演) | `WHERE id=10 FOR UPDATE` 到底锁了什么？为什么不锁间隙？ | 无 Gap Lock、SSI、SIReadLock |
| [Q8](#q8-死锁实战) | 死锁怎么推演、定位和处置？PG 能关死锁检测吗？ | deadlock_timeout、40P01、无开关 |
| [Q9](#q9-锁等待与阻塞排查) | 谁阻塞了谁怎么看？UPDATE 卡住怎么查？ | pg_blocking_pids、pg_locks、lock_timeout |
| [Q10](#q10-热点行更新优化) | 库存扣减这类热点行高并发更新怎么优化？ | 进程模型、SKIP LOCKED、分桶、死元组 |
| [Q11](#q11-隔离级别矩阵与选型) | 四种隔离级别现象矩阵？PG 为什么默认 RC？ | 快照隔离、SSI、40001 |
| [Q12](#q12-场景题转账接口) | 转账接口不引入分布式锁怎么保证正确且高并发？ | WHERE 条件、EPQ、CHECK 约束 |

## 考点导览（追问链 → 题目）

1. 事务与 ACID：组件映射、提交落盘与 synchronous_commit、长事务治理、PREPARE TRANSACTION → Q1~Q3。
2. MVCC：元组头与版本链（与 MySQL 方向相反）、快照结构与可见性判断、快照读 vs 当前读 → Q4~Q5。
3. 锁机制：8 种表锁与元组锁、无间隙锁的推演、死锁实战、阻塞排查、热点行 → Q6~Q10。
4. 隔离级别与一致性：现象矩阵、默认 RC 的理由、转账场景题 → Q11~Q12。

---

## Q1. ACID 的落地与事务边界

**问题：** ACID 四个特性分别靠什么组件实现？`COMMIT` 时 WAL 怎么落盘？

**答案：**

```text
A 原子性 → 不需要 undo！靠 CLOG(pg_xact) 里的事务状态位
          提交 = CLOG 置 COMMITTED；回滚 = 置 ABORTED
          旧元组原地不动，读端查 CLOG 发现 xmax 事务已中止 → 旧版本自动"复活"
          ★这是 PG 与 MySQL 最本质的差异（MySQL 靠 undo 物理还原）
C 一致性 → 约束 (NOT NULL/CHECK/UNIQUE/FK) + 触发器 + AID 三者共同保证
I 隔离性 → MVCC (读写不阻塞) + 元组锁 (写写互斥)                Q4/Q6
D 持久性 → WAL + fsync (pg_wal) + FPW 整页镜像 (防半页写坏)      《03》Q1
```

**提交时的落盘链路**（对应 MySQL 的"双 1"）：

```text
COMMIT
  → 写一条 COMMIT 的 WAL 记录 (XLOG_XACT_COMMIT)
  → XLogFlush(commitLSN)  ← ★唯一强制的 fsync 点
  → CLOG 置 COMMITTED、pg_commit_ts 记时间
  → 释放行锁/元组锁、广播失效消息
  → 返回客户端成功
  → （之后）bgwriter / checkpointer 异步把脏页刷盘   《03》Q5

PG 只有一个提交点：没有 binlog，也就不需要"内部两阶段提交"
（MySQL 的 redo prepare → binlog → redo commit 三段式在 PG 里不存在）
```

`synchronous_commit` 各取值与风险矩阵（对应 MySQL 的 `innodb_flush_log_at_trx_commit`）：

| 取值 | 行为 | 性能 | 崩溃风险 |
|---|---|---|---|
| `on`（默认） | 提交等本地 WAL fsync | 最慢 | 不丢 |
| `remote_apply` | 等备库**回放**完 | 最慢 | 不丢且备库可读最新 |
| `remote_flush` | 等备库 WAL 落盘 | 慢 | 不丢（备库可能还没回放） |
| `remote_write` | 等备库**收到**（写 OS） | 较快 | 备库 OS 崩则丢 |
| `local` | 只等本地 fsync，不等备库 | 快 | 主库不丢，备库可能落后 |
| `off` | 不等 fsync，交给 walwriter（≤200ms） | 最快 | **丢最后几百毫秒**（但不会损坏） |

补充两个 PG 特有参数：`fsync=on`（关掉等于自杀，仅用于初始化导入）、`wal_sync_method`（fdatasync / open_datasync）。

**面试收束：** 一句话——**"C 是目的，AID 是手段"**，但 PG 的手段与 MySQL 不同：**A 不靠 undo 而是靠 CLOG 的事务状态位（回滚零物理成本）**，I 靠 MVCC 快照 + 元组锁，D 靠 WAL fsync + FPW；`synchronous_commit` 六档必背，与 MySQL 的双 1 对应关系是：**`on` ≈ 双 1，`off` ≈ `innodb_flush_log_at_trx_commit=2`（但 PG 没有 binlog 那第二本账，所以永远不需要 2PC 对账）**。

---

## Q2. 长事务的危害与治理

**问题：** 长事务为什么是 PG 线上头号隐患？怎么发现和治理？

**答案：**

```text
PG 的长事务危害比 MySQL 更"结构性"，因为 MVCC 的旧版本就堆在表里:

① xmin horizon 被钉住 → VACUUM 无法回收任何比它更晚的死元组
   一个 2 小时的只读长事务，就能让整库两小时内的所有 UPDATE/DELETE 产生的
   dead tuple 全部无法清理 → 表与索引双重膨胀 → 磁盘暴涨 + 扫描变慢
   ★这是 PG 表膨胀最常见的根因（不是 autovacuum 配置问题）

② XID 年龄逼近回卷
   长事务/长 VACUUM 持有旧 xmin → 冻结(Freeze)无法推进 → age(datfrozenxid) 上涨
   到 20 亿时数据库拒绝新命令："database is not accepting commands to avoid
   wraparound data loss" → 这是 PG 独有的"停机级"事故（《07》Q11）

③ 锁持有 → 阻塞堆积、DDL 事故、连接池耗尽（尤其 idle in transaction）

④ 复制槽/WAL 堆积
   只读长事务 + 逻辑复制槽活跃 → 主库 WAL 无法回收 → pg_wal 撑爆磁盘（《04》）

⑤ 备库冲突
   备库上的长查询会阻塞 WAL 回放（recovery conflict），主库被迫杀查询或延迟回放
```

**发现与治理：**

```sql
-- 发现：所有事务年龄 > 60s 的会话（含只读）
SELECT pid, usename, datname, state,
       now() - xact_start  AS xact_age,
       now() - state_change AS state_age,
       backend_xmin,                     -- 它钉住的 xmin（最关键的诊断字段）
       left(query, 80) AS query
FROM pg_stat_activity
WHERE xact_start IS NOT NULL
  AND now() - xact_start > interval '60 seconds'
ORDER BY xact_age DESC;

-- 只有 idle in transaction 才是"僵尸事务"（开着事务不干活）
SELECT pid, now()-state_change AS idle_age, left(query,60)
FROM pg_stat_activity
WHERE state LIKE 'idle in transaction%';
```

```text
治理（按顺序）:
  ① 代码层: 事务内禁止 RPC/HTTP/人工交互；框架层设置事务模板超时
  ② 配置层: idle_in_transaction_session_timeout = '60s'   ← 自动杀僵尸事务（PG9.6+）
            statement_timeout = '30s'
            lock_timeout = '3s'（只针对等锁，不影响正常长查询）
  ③ 运维层: pg_terminate_backend(pid) + 复盘
  ④ 报表/导出类长查询: 挪到备库，但要用 hot_standby_feedback 权衡
     （开了会拖住主库 vacuum，不开则会因 recovery conflict 被杀）
```

**面试收束：** 长事务是**唯一一个同时踩中膨胀（dead tuple）、XID 回卷、锁、复制槽 WAL、备库冲突五大故障域的问题**——所以 `pg_stat_activity` 里 `xact_start` 超时告警是所有 PG 监控的第一对象；与 MySQL 的最大差异要讲清：**MySQL 长事务撑爆的是 undo 表空间，PG 长事务撑爆的是表本身（因为旧版本就在表里）**，所以 PG 里"transaction age"比"事务大小"更致命；加分点：`backend_xmin` 字段——它直接告诉你"这个事务把 VACUUM 的清理水位钉在了哪里"。

---

## Q3. 分布式事务简述

**问题：** PG 的 `PREPARE TRANSACTION` 是什么？为什么默认关闭？与柔性事务什么关系？

**答案：**

```text
PG 的两阶段提交 (2PC) 与 MySQL XA 一一对应:
  阶段1: PREPARE TRANSACTION 'gid'   → 事务进入 prepared 状态
          写 WAL 并 fsync、状态记入 pg_prepared_xacts、锁继续持有
  阶段2: COMMIT PREPARED 'gid' / ROLLBACK PREPARED 'gid'
          由外部协调者（应用/TM）决定

开关: max_prepared_transactions 默认 0 → 等于【禁用 2PC】
      必须显式设为 N 并重启才可用（很多人不知道这一点）
查看: SELECT gid, prepared, owner, database FROM pg_prepared_xacts;

PG 的现实使用场景:
  ① 跨库/跨实例强一致（同机多库也要 2PC，因为 PG 不能跨库事务）
  ② Citus 分布式事务（coordinator 对多 worker 用 2PC 保证原子提交）
  ③ JTA/XA 场景（Java 生态的 XADataSource）

为什么默认关闭（设计态度很明确）:
  prepared 事务会【一直持有行锁 + 一直占着一个 xid】
  → 阻塞 vacuum（xid 在 pg_prepared_xacts 里，算"最老事务"）
  → 协调者挂了 = 锁永不释放 + vacuum 永久受阻 + 表持续膨胀
  → 本质上是"用可用性换强一致"，PG 选择默认不给你这个把手

柔性事务 (最终一致，互联网主流) —— 与 MySQL 完全同构:
  本地消息表: 业务与消息同一本地事务落库，定时投递 + 幂等消费（最常用）
  TCC: Try-Confirm-Cancel，业务层两阶段，开发成本高
  Saga: 长流程拆本地事务 + 逆向补偿
```

**面试收束：** 一句话——**"PG 的 2PC 是 `PREPARE TRANSACTION`，与 MySQL XA 同构，但它默认被 `max_prepared_transactions=0` 关掉，因为 prepared 事务会钉住 xid 让 VACUUM 瘫痪"**；面试要点不是背语法，而是说清三件事：**PG 不能跨库事务所以做分库必须 2PC 或柔性事务、Citus 内部就是用 2PC、互联网主流是本地消息表**；加分点：说出"2PC 挂掉后要人工 `SELECT * FROM pg_prepared_xacts` 清理，这是真实运维事故"。

---

## Q4. MVCC 完整原理

**问题：** PG 的版本链每个版本记录什么？快照结构与可见性判断规则，能现场推导吗？

**答案：**

### 一、版本链：与 MySQL **方向相反**

```text
MySQL:  行内 DB_ROLL_PTR 指向 undo log 里的【旧版本】→ 版本链向过去延伸
PG:     旧元组的 t_ctid 指向【新版本】→ 版本链向未来延伸，
        而"旧版本"本身就留在表页里（没有 undo）

HeapTupleHeader（每个行版本 23 字节 + 空位图）:
  t_xmin    插入这个版本的事务 ID
  t_xmax    删除/更新这个版本的事务 ID（0 = 未被删）
  t_cid     命令号（同事务内多条语句的先后）
  t_ctid    指向【下一个版本】的 (块号, 偏移)
            → 被更新过的旧元组，t_ctid 指向新版本；最新版本的 t_ctid 指向自己
  t_infomask 标志位: HEAP_XMIN_COMMITTED / HEAP_XMAX_INVALID /
            HEAP_XMAX_LOCK_ONLY / HEAP_HOT_UPDATED / HEAP_UPDATED ...
            → hint bits，缓存"这个 xid 是否已提交"，避免每次查 CLOG

一次 UPDATE 后页内状态:
  T1: [xmin=100, xmax=105, a=5, ctid→T2]   ← 旧版本，数据不动，只改头部
  T2: [xmin=105, xmax=0,   a=6, ctid→T2]   ← 新版本
  读 T1 时发现 xmax=105：查 CLOG 或 hint bit 判断 105 是否提交
```

### 二、快照结构（SnapshotData）

```text
SnapshotData 不是数据副本，只是一组事务 ID 边界（几十字节）:
  xmin    所有活跃事务中最小的事务 ID（小于它的都已完成 → 要么提交要么中止）
  xmax    下一个将分配的事务 ID（大于等于它的都还没开始 → 一定不可见）
  xip[]   生成快照时【仍活跃】的事务 ID 列表
  subxip[] 子事务列表（子事务提交不独立，要归到父事务）
  curcid  当前命令号（同事务内语句级可见性，用于 cursor 场景）

与 MySQL ReadView 的对应:
  MySQL min_trx_id  ≈ PG xmin
  MySQL max_trx_id  ≈ PG xmax
  MySQL m_ids       ≈ PG xip[]
  MySQL creator_trx_id ≈ PG 的"当前事务 xid + curcid"（PG 不放在快照里，直接比较）
```

### 三、可见性判断规则（`HeapTupleSatisfiesMVCC` 的逻辑）

```text
对版本 V（xmin=xs, xmax=xe），依次判断:

【第一步：这个版本是否"出生可见"】
  ① xs == 本事务 且提交?           → 看 cid：cmin < curcid 则可见（自己改的）
  ② xs 未提交（xs == 本事务且未提交）→ 不可见
  ③ xs 在快照时仍活跃（xs ∈ xip）  → 不可见（我拍快照时它还没完）
  ④ xs >= snapshot->xmax           → 不可见（快照之后才开始的"未来事务"）
  ⑤ xs < snapshot->xmin            → 可见（拍快照前就结束了）
  ⑥ 其余 (xmin <= xs < xmax 且不在 xip) → 可见（拍快照时已提交）
  若不可见 → 这个版本对我"不存在"，看下一个版本（通过 ctid 找，或直接跳过）

【第二步：通过出生判断后，再看"是否已死"】
  ⑦ xe == 0 或 HEAP_XMAX_INVALID  → 可见（没人删它）
  ⑧ xe == 本事务 且 xe 是 LOCK_ONLY → 可见（只是被本事务加了锁，没删）
  ⑨ xe 未提交                     → 可见（删除者还没提交 → 我还看得见）
  ⑩ xe 已提交 且 xe < snapshot->xmax 且 xe 不在 xip → 不可见（已被删）
  ⑪ xe 已中止                     → 可见（删除失败，数据还在）
```

对照 MySQL 的四问，PG 的规则可以压缩成**"两个方向各问三句"**：

```text
出生方向: 是我吗（自己 → 看 cid） / 在我之前完成吗（< xmin → 可见）
          / 在我之后开始吗（>= xmax 或 ∈ xip → 不可见）
死亡方向: 没人删吗（xmax 无效 → 可见） / 删我的人完成了吗（提交 → 不可见）
          / 删我的人中止了吗（中止 → 可见）
```

### 四、RC 与 RR 的实现差异

```text
READ COMMITTED（默认）:  每条语句开始时取新快照
  → 同一事务内两次 SELECT 能看到别人新提交的数据（不可重复读）
  → 但 UPDATE/DELETE 有 EvalPlanQual 机制重新评估 WHERE（Q5）

REPEATABLE READ:  事务内第一条语句取快照，之后全程复用
  → 整个世界冻结在第一次读，天然可重复读、天然无幻读
  → 代价：如果我要更新的行被别人改过并提交 → 报
     "could not serialize access due to concurrent update" (40001) → 必须重试

SERIALIZABLE:  在 RR 基础上加 SSI（可串行化快照隔离）
  → 在索引项/堆页上加 SIReadLock（谓词锁），检测"危险结构"（读写依赖环）
  → 检测到则回滚 → 40001，应用重试
```

**面试收束：** 必考推导题的标准答法是**把规则念成"出生三问 + 死亡三问"**，并且必须点出与 MySQL 的根本差异：**MySQL 的版本链指向过去（undo），PG 的版本链指向未来（ctid），因为 PG 的旧版本就活在表里**；一句话收束——**"PG 没有 undo，可见性判断全靠 xmin/xmax 加一份几十字节的快照；RC 和 RR 的区别不是规则不同，而是多久换一次快照"**。

---

## Q5. 快照读 vs 当前读

**问题：** 快照读和当前读在实现上有什么区别？PG 的 RR 下幻读真的解决了吗？

**答案：**

```text
快照读（snapshot read）:
  普通 SELECT → 用当前快照判断可见性，【不加任何锁】
  → 读到的是"快照时刻的世界"

当前读（current read）:
  SELECT ... FOR UPDATE / FOR NO KEY UPDATE / FOR SHARE / FOR KEY SHARE
  UPDATE / DELETE
  → 读【最新已提交版本】并在元组头上加锁（不是加在锁表里，见 Q6）
  → 并发场景下触发 EvalPlanQual（EPQ）重新评估条件
```

### PG 的 RR 里没有"幻读有缝"问题（与 MySQL 的关键差异）

```text
MySQL RR: 快照读靠 MVCC 挡幻行，当前读能看见幻行 → 所以需要间隙锁补，
          且"读不到但改得到"是经典演示

PG RR (= 快照隔离): 整个事务固定一个快照，任何语句都看同一个世界
  → SELECT 看不到新插入的行（幻读：无）
  → SELECT FOR UPDATE 也只在【本快照可见的行】上加锁，看不到新行
  → 甚至 UPDATE 一张表也只会命中快照里可见的行 → 幻行根本碰不到
  ★PG 的 RR 是真正"看不到幻行"，因为它把"快照"贯彻到了写路径

代价（必须说清）:
  快照隔离下，若我要更新的行被并发事务改过并提交 → PG 无法"基于旧快照更新"，
  只能报 40001 "could not serialize access due to concurrent update" → 应用重试
  → 这就是 PG 的 RR 用得少的原因：比 MySQL 的 RR 更严格，写冲突会报错而不是等待
```

### 两个推导场景题

```text
场景①（PG 版"读不到也改不到"）:
  A(RR): 开事务, SELECT count(*) → 10 行
  B:     INSERT 1 行并提交
  A:     SELECT count(*) → 仍 10 行（快照固定）
  A:     UPDATE t SET ... (无条件) → 仍然只改 10 行，新插入的行【完全不可见】
  结论: PG 的 RR 连"改得到幻行"都做不到 → 幻读被彻底消除，代价是写冲突报错

场景②（更新丢失为什么被避免）:
  A: SELECT balance → 100（快照读到）
  B: UPDATE balance = 90 提交
  A(RC): UPDATE balance = balance - 10
     → UPDATE 是当前读：拿到最新版本（90），发现被并发改过 → EPQ 重新评估 WHERE
     → 计算 90-10=80，加锁写入 ← 不会基于 100 算成 90（丢失更新被避免）
  A(RR): 同样操作 → 报 40001，必须重试整个事务
  结论: RC 靠"EPQ 重评 + 当前读"避免丢失更新；RR 靠"报错让应用重试"保证正确
```

### EPQ（EvalPlanQual）：PG 当前读的核心机制

```text
触发: UPDATE/DELETE/FOR UPDATE 发现目标行已被并发事务更新（xmax 是活跃事务）
流程:
  ① 等待该事务结束（获取元组锁）
  ② 如果对方【回滚】→ 直接在原版本上操作
  ③ 如果对方【提交】→ 取到最新版本，用【本语句的 WHERE 条件重新评估】
       - 仍满足 → 在新版本上执行更新
       - 不满足 → 跳过这一行（比如 status 已经从 'N' 变成 'Y'）
意义: 这就是 PG 在 READ COMMITTED 下"永远基于最新已提交数据做判断"的实现，
     也是"UPDATE ... WHERE balance >= 100"能天然防超扣的根本原因（Q12）
```

**面试收束：** 一句话——**"MVCC 管'看见什么'，锁管'改什么'；MySQL 的 RR 留下一道缝，PG 的 RR 用快照把缝焊死了，代价是写冲突要重试"**；比 MySQL 更深的一个点：**UPDATE 永远是当前读 + EPQ 重评**，这一条同时解释了"为什么不会丢失更新"和"为什么 RC 下并发 UPDATE 看到的是最新值而不是快照值"——能讲清 EPQ，就是 PG 事务机制的真懂了。

---

## Q6. PG 锁类型全盘点

**问题：** PostgreSQL 有哪些锁？为什么 PG 不需要意向锁？

**答案：**

### 一、表级锁：8 种模式（`pg_locks` 的 `mode` 列）

| 锁模式 | 谁会自动获取 | 说明 |
|---|---|---|
| `AccessShareLock` | SELECT | 最弱，只与 AccessExclusive 冲突 |
| `RowShareLock` | SELECT FOR UPDATE/SHARE | 行级共享意向 |
| `RowExclusiveLock` | INSERT/UPDATE/DELETE | DML 的默认表锁 |
| `ShareUpdateExclusiveLock` | VACUUM / ANALYZE / CREATE INDEX CONCURRENTLY | 与自己互斥（防并发 vacuum） |
| `ShareLock` | CREATE INDEX（非 CONCURRENTLY） | 阻塞写不阻塞读 |
| `ShareRowExclusiveLock` | CREATE TRIGGER 等 | 阻塞写 |
| `ExclusiveLock` | REFRESH MATERIALIZED VIEW CONCURRENTLY | 只允许 AccessShare |
| `AccessExclusiveLock` | DDL（ALTER/DROP/TRUNCATE）/ LOCK TABLE | **最强，与所有锁冲突**（Q9 的 DDL 雪崩根源） |

```text
冲突矩阵（只列关键结论）:
  AccessShare   ↔  只有 AccessExclusive 能挡它
  RowExclusive  ↔  彼此兼容（两个 UPDATE 不同行不互相阻塞表锁）★关键
  AccessExclusive ↔ 与一切冲突 → 所以 DDL 会排在整个表的锁队列前面
```

### 二、行级锁：**不在锁表里，在元组头上**

```text
这是 PG 与 MySQL 最大的实现差异:
  MySQL: 行锁是锁表里的一条记录（lock struct）→ 所以需要 IS/IX 意向锁做表级快速判断
  PG:    行锁 = 在元组头写 xmax + 打 HEAP_XMAX_LOCK_ONLY 标志
         → 不占锁表内存、不受 max_locks_per_transaction 限制、天然 O(1)
         → 所以【PG 不需要意向锁】—— 表锁由命令直接按模式获取，
           行锁根本不在锁表里，也就没有"表级要不要逐行检查"的问题

四种行锁强度（FOR 子句）:
  FOR KEY SHARE     最弱，只防"删/改主键"（外键检查用）
  FOR SHARE         共享，防更新与删除
  FOR NO KEY UPDATE 排他但不阻止外键引用（UPDATE 非主键列时使用）
  FOR UPDATE        最强，等同于 UPDATE 会加的锁

元组锁的冲突靠 MultiXact:
  多个事务同时对同一行加锁时，xmax 里存 MultiXactId，指向 pg_multixact 里的成员表
  → 这就是为什么"高并发同行锁"在 PG 里会同时消耗 pg_multixact 空间（Q10 的副作用）
```

### 三、其他锁类型

| 锁 | 粒度 | 作用 |
|---|---|---|
| 页锁（Buffer Pin / LWLock） | 页 | 内存中修改页时的短时互斥，不是事务锁 |
| 谓词锁（SIReadLock） | 索引项/堆页 | **SSI 专用**，Serializable 下检测危险结构（Q7/Q11） |
| 咨询锁（Advisory Lock） | 自定义整数键 | `pg_advisory_lock` / `pg_try_advisory_lock` / `_xact_` 版本 |
| 虚拟事务锁（virtualxid） | 只读事务 | 只读事务没有真实 xid，等锁时用虚拟 ID |
| 对象锁（object） | 非表对象 | 扩展、大对象等 |

```text
PG 里【不存在】的三类 MySQL 锁（必须能对比出来）:
  ① 意向锁 IS/IX    → 行锁不在锁表里，不需要
  ② 间隙锁 / 临键锁 → PG 没有 gap lock，防幻读靠 SSI 而不是锁区间（Q7）
  ③ 自增锁          → PG 用 Sequence，nextval 非事务性（回滚不回退，会有空洞）
                     Sequence 有 cache 参数，并发下不保证连续但保证唯一
```

**面试收束：** 一句话——**"PG 的锁分三层：8 种表锁（AccessExclusive 最凶）、元组头上的行锁（不在锁表里，所以不需要意向锁）、以及 SSI 的谓词锁"**；最加分的一段对比：**MySQL 的行锁占了锁表所以要意向锁兜底，PG 把行锁写进元组头，代价是会产生 MultiXact 和死元组，收益是行锁零额外内存**；再加一句"PG 没有间隙锁也没有自增锁（用 Sequence）"，就完整了。

---

## Q7. 行锁与"没有间隙锁"的推演

**问题：** `SELECT * FROM t WHERE id = 10 FOR UPDATE` 到底锁了什么范围？为什么 PG 不锁间隙？幻读靠什么防？

**答案：**

### 一、加锁范围推演（表里最近的值是 5 和 15）

```text
索引序:  ... 5 | （10 不存在） | 15 ...

PG 的实际行为:
  ① 对表加 RowShareLock（表级，仅防 DDL）
  ② 沿索引找到"10 应该所在的位置"，但【没有匹配行】
  ③ 结果: 一行都不锁，也没有任何间隙被锁
     → 其他事务 INSERT id=10 完全不受阻塞，立刻成功
     → 其他事务 INSERT id=7 也一样成功

★这与 MySQL RR 的 Gap Lock (5,15) 是根本性差异:
  MySQL: 锁住间隙 → 期间任何 id∈(5,15) 的 INSERT 都阻塞 → 用"锁"防幻读
  PG:    什么都不锁 → 不阻塞任何插入 → 幻读由【快照 + SSI】防，不由锁防
```

### 二、命中行时的锁

```text
WHERE id = 10 FOR UPDATE 且 id=10 存在:
  ① 表级 RowShareLock
  ② 该行的元组头: xmax 写入当前事务 ID + HEAP_XMAX_LOCK_ONLY
  ③ 若有其他事务也在锁这行 → 形成 MultiXact，双方排队
  ④ 没有"锁范围"的概念 —— 只锁"这一行"，前后相邻的行完全不受影响

对比 MySQL 唯一索引命中 → Record Lock（形态类似）
但 MySQL 普通索引命中 → Next-Key + Gap 两个锁（PG 没有这个概念）
```

### 三、那 PG 的幻读怎么防？

```text
READ COMMITTED（默认）:  【不防幻读】—— 这是标准允许的
  → 每条语句新快照，新插入的行下一次查询就能看见（幻读成立）
  → 业务要防超卖/防重复，靠 WHERE 条件 + 唯一索引 + 约束（Q12）

REPEATABLE READ:  【靠快照防，不靠锁】
  → 事务固定快照，新插入的行也看不见 → 幻读在语义上不存在
  → 但如果要 UPDATE 快照里看不见的行，永远改不到

SERIALIZABLE:  【靠 SSI 谓词锁防】
  PG 在"读过的索引范围"上打 SIReadLock（不是阻塞，只是记录读集）
  提交时检查所有并发事务之间是否形成"读写依赖环"：
     T1 读 A 写 B，T2 读 B 写 A  → 危险结构 → 回滚其中一个 → 40001
  ★这是"乐观检测"而不是"悲观阻塞"：正常情况零阻塞，冲突时才回滚
```

### 四、没有间隙锁的收益与代价

```text
收益（这是 PG 高并发写入的底气）:
  ① 不会因为"范围条件 UPDATE"锁住大片无关区间
     UPDATE t SET ... WHERE status='N'  → 只锁命中的行，不会锁 (N, 下一个) 的间隙
  ② 死锁显著少于 MySQL RR（因为没有间隙锁交叉）
  ③ 插入并发高：热点区间插入不会被阻塞

代价:
  ① RC 下幻读不被阻止（要靠业务约束/唯一索引）
  ② Serializable 下需要重试（40001），而 MySQL 的 RR+间隙锁是"等待"
  ③ 大范围 UPDATE 产生的行锁总数可能非常大（虽然不锁间隙，但每行都要锁）
     → 到 max_locks_per_transaction 上限会报 "out of shared memory"
```

**面试收束：** 一句话——**"PG 没有间隙锁：`WHERE id=10 FOR UPDATE` 在 10 不存在时一行都不锁，插入完全不受阻；幻读在 RC 不防、RR 靠快照、Serializable 靠 SSI 谓词锁检测而不是阻塞"**；推演题按"表锁 → 索引定位 → 命中就锁元组 / 未命中就什么都不锁 → 幻读交给隔离级别"四步走；最加分的一句：**"MySQL 用锁换幻读安全，PG 用快照和 SSI 乐观检测换并发，代价是 Serializable 下要处理 40001 重试"**。

---

## Q8. 死锁实战

**问题：** 死锁四条件在 PG 怎么体现？怎么定位处置？热点行场景为什么反而想关死锁检测？PG 能关吗？

**答案：**

```text
四条件 ↔ PG 体现:
  互斥:     元组头上的 xmax 排他标志
  持有并等待: 事务 T1 已锁行 a，等行 b
  不可剥夺:   锁只能随事务提交/回滚释放
  环路等待:   T1 等 T2 的锁，T2 等 T1 的锁

经典推演:
  T1: UPDATE a (锁 a) → UPDATE b (等 b)
  T2: UPDATE b (锁 b) → UPDATE a (等 a)   → 成环

PG 的检测机制:
  任何进程等待超过 deadlock_timeout（默认 1s）→ 触发 wait-for graph 检查
  → 发现自己成环 → 报错: ERROR: deadlock detected (SQLSTATE 40P01)
  → PG 回滚【当前请求的这个事务】（不是"代价小的一方"，没有代价评估）
  → 其他事务继续

定位:
  ① 错误日志里的 "deadlock detected" 段，含两个进程的
     "Process X waits for ShareLock on transaction Y" 链
  ② log_lock_waits = on → 记录所有超过 deadlock_timeout 的等锁（辅助分析）
  ③ pg_locks + pg_blocking_pids() 抓现场（见 Q9）
```

### PG 能关死锁检测吗？—— 不能，这是与 MySQL 的本质差异

```text
MySQL:  innodb_deadlock_detect = OFF 可关闭检测，热点行场景能省 CPU
PG:     ★没有等价开关★
  deadlock_timeout 只能"调大"（比如 5s），让检测更少触发，
  但没有"完全关闭"的选项 —— 因为 PG 的死锁检测就挂在等待路径上，
  等待 superuser 到点必然检查一次图

所以在 PG 里热点行优化的方向不同:
  MySQL 可以"关检测 + 超时兜底"；PG 只能:
  ① 调大 deadlock_timeout（热点行本身不成环时，减少无谓构图开销）
  ② 从根本上减少等待：分桶 / SKIP LOCKED / 异步化（Q10）
  ③ lock_timeout 兜底（避免无限等）
```

### 真实案例模板

```text
案例 A: 无索引 UPDATE 导致锁放大 → 死锁
  UPDATE t SET ... WHERE no_index_col = 'x'  → Seq Scan 扫过的所有行都加锁
  两个事务从不同方向扫同一张表 → 加锁顺序相反 → 成环
  解决: 补索引（让等值查询走索引，只锁命中行）★这是 PG 最常见的死锁根因

案例 B: 批量更新顺序不一致
  T1: UPDATE ... WHERE id IN (1,2,3)      （按 1→2→3 加锁）
  T2: UPDATE ... WHERE id IN (3,2,1)      （按 3→2→1 加锁）
  → 解决: 业务层 ORDER BY id 或按主键区间分批（Q10）

案例 C: 外键 + 触发器
  子表插入要对父表行加 FOR KEY SHARE；若父表行正被 FOR UPDATE 更新 → 互相等
  → 解决: 统一先父后子的操作顺序；或评估外键是否必要

案例 D: 并发 INSERT 相同唯一键
  T1/T2 同时插入同一唯一键 → 都等对方的"唯一性检查"锁
  → PG 报 deadlock detected（而 MySQL 常表现为等待后其中一个报 1062）
```

**面试收束：** 一句话——**"死锁处置的最高境界不是处理现场，而是让成环模式不再出现"**；PG 与 MySQL 的关键差异必须说清：**PG 没有 `innodb_deadlock_detect` 开关，检测不可关闭，只能调大 `deadlock_timeout`**，所以热点行优化必须走"减少等待"而不是"关检测"；加分点：**PG 最常见的死锁根因是"WHERE 条件没走索引，Seq Scan 把扫过的行全加锁"**——补索引比任何锁调参都有效。

---

## Q9. 锁等待与阻塞排查

**问题：** 当前谁阻塞了谁怎么看？一条 UPDATE 卡住不返回的排查路径是什么？

**答案：**

```text
三个入口（PG 的便利是 pg_blocking_pids 是内置函数）:
  pg_stat_activity        谁在跑、在等什么（wait_event_type='Lock'）
  pg_locks                锁对象、锁模式、granted 状态
  pg_blocking_pids(pid)   ← 首选入口，直接返回阻塞者的 PID 数组（PG9.6+）
```

```sql
-- ① 一步找到阻塞链
SELECT pid,
       pg_blocking_pids(pid) AS blocked_by,
       now() - xact_start AS xact_age,
       state, wait_event_type, wait_event,
       left(query, 80) AS query
FROM pg_stat_activity
WHERE cardinality(pg_blocking_pids(pid)) > 0;

-- ② 看锁的具体对象与模式（表锁 vs 元组锁）
SELECT l.pid, l.locktype, l.mode, l.granted,
       l.relation::regclass AS rel,
       l.transactionid, l.virtualtransaction,
       a.state, left(a.query, 60) AS query
FROM pg_locks l LEFT JOIN pg_stat_activity a USING (pid)
WHERE NOT l.granted          -- 只看在等的
   OR l.locktype IN ('relation','tuple','transactionid')
ORDER BY l.pid;

-- ③ 加锁顺序还原（谁先拿的锁）
SELECT pid, mode, granted, relation::regclass
FROM pg_locks WHERE relation = 'your_table'::regclass
ORDER BY granted DESC, pid;
```

```text
"UPDATE 卡住不返回"的排查路径（PG 版）:
  ① pg_stat_activity 看 state='active' + wait_event_type='Lock'
     → 确认是在等锁（而不是在算，Q7《07》）
  ② pg_blocking_pids(pid) 找出阻塞源 PID
  ③ 看阻塞源在干嘛:
     - state='idle in transaction' → ★最常见：僵尸事务持锁不提交
     - 是长查询 → 报表/导出类 SQL 跑太久
     - 是 DDL → AccessExclusive 排在前面（连锁雪崩）
  ④ 看锁模式:
     - mode='ShareLock' on transactionid → 行锁等待（等对方事务结束）
     - mode='AccessExclusiveLock' on relation → DDL 排队
  ⑤ 处置: pg_cancel_backend(pid) 优先（只取消语句）→ 不行再 pg_terminate_backend

★关键差异（必对比）:
  MySQL 默认 innodb_lock_wait_timeout=50s → 到点报 1205 "卡 50 秒"
  PG   默认 lock_timeout=0 → ★无限等，永不超时★
  → 所以 PG 里"应用挂住不返回、日志里又没有错误"十有八九是在等锁
  → 生产必须显式配 lock_timeout（如 3s）+ 应用侧超时
```

```text
监控项（《07》Q12 基线）:
  wait_event_type='Lock' 的会话数持续 > 0
  存在 xact_start > 60s 的事务
  pg_stat_database.deadlocks 增长速率
  pg_locks 中 granted=false 的条目数（等待队列长度）
```

**面试收束：** 一句话——**"入口是 `pg_blocking_pids()`，第一嫌疑永远是 `idle in transaction` 的未提交事务，第二嫌疑是 DDL 的 AccessExclusive 排队"**；把"UPDATE 卡 50 秒"这个 MySQL 冷知识换成 PG 版：**"PG 默认 `lock_timeout=0`，等锁永不超时——所以应用卡死且无报错，第一反应就该查 `pg_locks` 而不是查网络"**，这一条能让面试官立刻区分出你操作过 PG 还是只操作过 MySQL。

---

## Q10. 热点行更新优化

**问题：** 库存、计数器这类单行热点高并发更新，PG 的瓶颈在哪？各优化方案怎么权衡？

**答案：**

```text
瓶颈（PG 比 MySQL 多两层代价）:
  ① 行锁排队 → 所有请求对同一行串行化
  ② 每个等待者 = 一个 backend 进程 + 一个连接
     ★PG 是进程模型，1000 个并发等锁 = 1000 个进程 × 数 MB 内存
     → 排队本身就把内存和进程表吃光（MySQL 是线程，代价小得多）
     → 所以 PG 的热点行必须先上 pgbouncer（transaction 模式）
  ③ 死元组疯狂产生
     每次 UPDATE 都留一个 dead tuple 并写 WAL
     → 热点行 = 极短时间内同一页产生海量死元组 → autovacuum 追不上 → 页内膨胀
     → 这一条是 PG 独有：MySQL 靠 undo，PG 靠 vacuum 清理
     （HOT update 能缓解：只要更新的列不在索引里且新版本能放同页）
  ④ MultiXact 消耗
     大量并发对同一行加锁 → pg_multixact 空间增长（Q6）

方案对比:
  ① 异步队列:  请求进 MQ, 单消费者顺序扣减
     一致性最强/天然削峰; 代价: 延迟、架构复杂度
     ★PG 里可以用 FOR UPDATE SKIP LOCKED 做"数据库内队列"（PG9.5+）:
       SELECT id FROM task WHERE state='new' LIMIT 10 FOR UPDATE SKIP LOCKED;
       → 多个消费者并发取任务且不互相阻塞，是 PG 的招牌能力
  ② Redis 前置预扣:  DECR 先扣, 异步落 PG
     性能最好; 代价: 一致性要对账补偿，超卖边界靠 Lua 原子化
  ③ 分桶:  库存 10000 拆 10 行 × 1000, 请求哈希到某桶扣
     锁热点裂解 N 倍; 代价: 跨桶余量不均（需再平衡）、总量要聚合
  ④ 业务键哈希路由:  按 user_id 分片（《06》分区/分片思想）
  ⑤ 批量合并写入:  把 N 次 +1 合并成一次 +N（计数器场景最有效）
选型心法: 一致性要求越高越靠 ①, 吞吐要求越高越靠 ②③;
         计数器类首选 ⑤（把"写次数"直接降下来，成本最低）
```

```text
PG 特有的三条额外建议:
  ◆ 热点表把 fillfactor 调小（如 70）→ 给新版本留页内空间 → 提高 HOT 命中率
  ◆ 热点表单独设置 autovacuum 参数:
    ALTER TABLE hot_t SET (autovacuum_vacuum_scale_factor=0.01,
                           autovacuum_vacuum_cost_delay=0);
  ◆ 不要用 advisory lock 保护热点行（它不比行锁便宜，还会引入跨会话锁泄漏风险）
```

**面试收束：** 一句话——**"热点行的本质是把并发压成一个队列，优化的全部思路就是把'一个队列'裂解成'多个队列'（分桶）或把队列挪走（异步/前置）"**；PG 版必须多讲两条：**进程模型让"排队"本身变得昂贵（必须先上连接池）、每次 UPDATE 都产生死元组让 autovacuum 成为瓶颈**；加分点：**`FOR UPDATE SKIP LOCKED` 是 PG 做队列的招牌能力**，以及"fillfactor + 单表 autovacuum 参数"这两个只有真调过 PG 热点表才知道的细节。

---

## Q11. 隔离级别矩阵与选型

**问题：** 四种隔离级别的现象矩阵？PG 生产为什么默认 RC 而不是 RR？什么场景主动用 RR/Serializable？

**答案：**

| 隔离级别 | 脏读 | 不可重复读 | 幻读 | 丢失更新 | PG 的说明 |
|---|---|---|---|---|---|
| READ UNCOMMITTED | **不会**（等同 RC） | ✗ 会 | ✗ 会 | ✗ 会 | PG 内部映射为 RC，**永远不存在脏读** |
| READ COMMITTED（**默认**） | ✓ | ✗ 会 | ✗ 会 | ✓ 防住（当前读 + EPQ，Q5） | 每语句新快照 |
| REPEATABLE READ | ✓ | ✓ 防住 | **✓ 防住**（快照贯彻到写路径） | ✓（写冲突报 40001 重试） | 快照隔离（SI） |
| SERIALIZABLE | ✓ | ✓ | ✓ | ✓ | SI + SSI 危险结构检测 |

```text
PG 与 MySQL 的两个"反直觉"差异（高频考点）:

① PG 永远没有脏读
   因为 MVCC 的读只读"已提交"的版本（未提交的 xmin 直接不可见），
   物理上无法读到脏数据 → Read Uncommitted 这个级别在 PG 里是摆设

② PG 默认 RC，MySQL 默认 RR —— 方向正好相反
   MySQL 默认 RR 的历史原因: binlog STATEMENT 格式下 RC 会乱序
   PG 默认 RC 的理由:
     - MVCC 实现让 RC 的开销极低（每语句取快照很便宜）
     - RC 不会因为并发更新报 40001，应用不需要重试逻辑 ← 最大的工程理由
     - 绝大多数业务要的就是"看到最新已提交数据"
   PG 的 RR 反而"很少用": 因为它会把并发写冲突变成 40001 报错，
   业务代码必须写重试，很多团队不愿意承担
```

```text
选型建议:
  READ COMMITTED（默认）: 99% 的 OLTP 业务，配合 WHERE 条件 + 唯一索引 + 约束
  REPEATABLE READ:        需要事务内一致性视图（报表、多次读同一批数据做校验）
                          ★注意: 写好 40001 重试逻辑
  SERIALIZABLE:           跨多行的业务不变式（如"账户总额守恒"的强校验、
                          排班/库存调拨的复杂约束），
                          用"乐观检测 + 重试"换正确性
  RU:                     不要用（等同 RC）

一致性备份/导出（对应 mysqldump --single-transaction）:
  PG 的 pg_dump 默认就是一致性快照导出，不需要显式开事务
  （pg_dump 内部 START TRANSACTION ISOLATION LEVEL REPEATABLE READ + 导出快照）

备库长事务（对应 MySQL 的从库长事务影响）:
  备库上的长查询会与 WAL 回放冲突 → recovery conflict → 主库杀查询或延迟回放
  → 用 hot_standby_feedback 权衡: 开了保护备库查询，但会拖住主库 vacuum（Q2）
```

**面试收束：** 矩阵必背两行——**PG 的 RC 防脏读防丢更新但允许不可重复读和幻读；PG 的 RR 连幻读都防住（快照贯彻写路径），代价是写冲突报 40001**；选型一句话——**"PG 默认 RC 是因为 MVCC 让 RC 足够便宜且不需要重试；MySQL 默认 RR 是 binlog 历史的遗留"**；能带出"PR 的 RU 是摆设（永无脏读）"和"pg_dump 自带一致性快照"两个工程落点，说明你是从 MySQL 真正迁过来而不是背文档。

---

## Q12. 场景题：转账接口

**问题：** 转账接口（扣 A 加 B，金额不可为负），不引入分布式锁，怎么保证正确且高并发？

**答案：**

```text
核心 SQL（一条语句完成判断+扣减，原子性由行锁保证）:
  UPDATE account SET balance = balance - 100
   WHERE id = 'A' AND balance >= 100;
  → WHERE balance >= 100 把"检查"压进 UPDATE：条件不满足就不改
  → 影响行数 = 0 即余额不足，无需先 SELECT 再 UPDATE（那会引入竞态窗口）
  → 行锁 + EPQ 让并发扣同一账户天然串行（Q5）

★PG 的关键语义（面试必须说清，这是与 MySQL 的差异点）:
  在 READ COMMITTED 下，如果并发事务已经改过这一行并提交，
  PG 会【等待】→ 然后取最新版本【用 WHERE 重新评估一遍】（EvalPlanQual）
  → 所以"balance >= 100"是对【最新余额】的判断，不会超扣
  → 而在 REPEATABLE READ 下同样场景会直接报 40001，应用必须重试整个事务

完整事务（同一本地事务，不需要分布式锁）:
  BEGIN;
  -- 建议按固定顺序更新（如按 id 升序），避免 A/B 互换导致死锁（Q8）
  UPDATE account SET balance = balance - 100 WHERE id='A' AND balance >= 100;
  -- 影响行数 = 0 → ROLLBACK，返回"余额不足"
  UPDATE account SET balance = balance + 100 WHERE id='B';
  COMMIT;
  (跨库/跨实例才需要 PREPARE TRANSACTION 或柔性事务，见 Q3)

再加固一层（推荐，把不变式交给数据库）:
  ALTER TABLE account ADD CONSTRAINT chk_balance_nonneg CHECK (balance >= 0);
  → 即使应用逻辑写错，数据库也会拒绝负余额

对账与幂等:
  流水表记录转账单号，唯一索引防重复提交（接口幂等）
  定时对账任务核对 A+B 总额不变（不变式校验）

高并发升级路径:
  同一账户成为热点 → Q10（分桶/Redis 前置/异步队列）
  扣减后余额展示走备库/缓存
  注意: 热点账户的 UPDATE 会快速产生死元组 → 单表调紧 autovacuum（Q10）

乐观锁替代（version 方案，适合冲突率低的场景）:
  UPDATE account SET balance=?, version=version+1
   WHERE id='A' AND version=?;   → 影响 0 行则重试
  对比: WHERE balance>=? 是"数据库层乐观"，不需要 version 列；
       version 方案适合"更新条件不是简单数值比较"的复杂业务
```

**面试收束：** 一句话——**"把业务规则翻译进 WHERE 条件，让行锁和 EPQ 替你做检查"**——`balance >= ?` 这一个谓词同时消灭了竞态窗口、分布式锁和额外 SELECT；PG 版必须补一句**"RC 下靠 EPQ 重评最新值，RR 下靠 40001 重试"**，这是 MySQL 面试里不存在的追问；面试官接着问"并发更高怎么办"时，顺势接到热点行（Q10，尤其"进程模型 + 死元组"两个 PG 特有的代价）和幂等设计，就是完整的答题闭环。

---

## 附：评估要点

| 维度 | 权重 | 观察点 |
|---|---|---|
| MVCC | 35% | 能说清"版本链方向与 MySQL 相反"、可见性规则能现场推导、RC/RR 快照创建时机 |
| 锁机制 | 40% | 8 种表锁、元组锁不在锁表（故无意向锁）、**能讲清 PG 没有间隙锁**、死锁案例真实 |
| 事务与隔离 | 25% | ACID 落到 CLOG/WAL、**知道 PG 默认 RC**、40001 重试意识 |

**判定要点**：背得出"MVCC 多版本"算入门；能现场推导可见性判断、说清"PG 无间隙锁靠 SSI 防幻读"算中级；有死锁/锁等待实战案例、能解释 EPQ 与 40001、主导过热行优化算高级。

---

## 速查卡

```text
问: ACID 怎么落地?                 → A=CLOG 状态位(无 undo) / I=MVCC+元组锁 / D=WAL fsync+FPW; C 是目的
问: 提交怎么保证不丢?              → COMMIT WAL → XLogFlush fsync → CLOG 置提交; synchronous_commit=on 等价双1
问: 长事务为什么危险?              → 钉住 xmin horizon → 表膨胀 + XID 回卷 + 锁 + 复制槽 WAL + 备库冲突
问: 怎么发现长事务?                → pg_stat_activity 的 xact_start 与 backend_xmin; idle in transaction 头号嫌疑
问: 2PC 是什么?                    → PREPARE TRANSACTION/COMMIT PREPARED; 默认 max_prepared_transactions=0 关闭
问: PG 版本链方向?                 → 旧元组 t_ctid 指向新版本(向未来), 旧版本留在表里(无 undo, 与 MySQL 相反)
问: 可见性怎么判?                  → 出生三问(xmin): 是我吗/之前完成吗/之后开始吗 + 死亡三问(xmax): 没人删/删者提交/删者中止
问: RC 与 RR 差异?                 → RC 每语句新快照; RR 事务内固定快照 → 无幻读但写冲突报 40001
问: 快照读 vs 当前读?              → 普通 SELECT 走快照不加锁; UPDATE/FOR UPDATE 读最新版本+EPQ 重评
问: PG 有哪些锁?                   → 8 种表锁 + 元组头行锁(不在锁表→无需意向锁) + SSI 谓词锁 + advisory
问: WHERE id=10 FOR UPDATE 锁什么? → 10 不存在→一行都不锁(无间隙锁!); 存在→只锁该行; 幻读靠快照/SSI
问: PG 能关死锁检测吗?             → 不能! 无 innodb_deadlock_detect 等价开关, 只能调大 deadlock_timeout
问: UPDATE 卡住查什么?             → pg_blocking_pids → 看 idle in transaction; PG 默认 lock_timeout=0 永不超时
问: 热点行怎么优化?                → 分桶/Redis 前置/异步/SKIP LOCKED 队列; 注意进程模型与死元组双重代价
问: 生产用 RC 还是 RR?             → PG 默认 RC(开销低、无需重试); RR 用于一致性视图但要写 40001 重试
```

一句话：**"MVCC 管'看见什么'，锁管'改什么'——PG 的版本链指向未来、行锁写在元组头、没有间隙锁也没有意向锁，幻读靠快照与 SSI 而非锁区间防；能讲清'与 MySQL 为什么相反'，事务与锁就通关了"**。
