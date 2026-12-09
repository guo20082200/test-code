# PostgreSQL UPDATE 语句执行全链路分析

> 以一条典型语句为例：`UPDATE t SET a = a + 1 WHERE id = 10;`
> 基于 PostgreSQL 15/16 源码流程梳理（版本间差异会单独标注）。

---

## 0. 全链路总览

```
客户端 (psql / JDBC)
   │  简单查询协议: Query 'UPDATE ...'
   │  扩展协议:    Parse / Bind / Describe / Execute
   ▼
postmaster ──fork──▶ backend 进程 (每个连接一个进程)
   │
   ▼
┌───────────────────────────── 后端处理流程 (exec_simple_query) ─────────────────────────────┐
│                                                                                            │
│  ① 解析 Parse     : 词法+语法分析  → 解析树 (RawStmt / ParseTree)         pg_parse_query    │
│  ② 分析 Analyze   : 语义分析+名字解析 → 查询树 (Query)                    parse_analyze     │
│  ③ 重写 Rewrite   : 视图展开/RULE 规则 → 改写后的 Query                  pg_rewrite_query  │
│  ④ 规划 Plan      : 生成执行计划 → PlannedStmt (PlanState)              pg_plan_queries   │
│  ⑤ 执行 Execute   : ExecutorRun → ModifyTable → ExecUpdate             ExecutorStart/Run │
│      │                                                                                     │
│      ▼                                                                                     │
│  ⑥ 存储层 Storage : heap_update —— 写新元组版本、置 xmax、行锁             heapam.c         │
│      │           └─ WAL: XLogInsert + WALInsertLock + WAL buffer           xlog.c          │
│      │           └─ 缓冲区: BufferAlloc / PinCount / shared buffer         bufmgr.c        │
│      │           └─ 索引: index_insert (非 HOT) / TOAST detoast             索引AM          │
│  ⑦ 提交 Commit    : CommitTransaction → WAL flush → CLOG 置位 → 通知        xact.c          │
└────────────────────────────────────────────────────────────────────────────────────────────┘
   │
   ▼
CommandComplete → ReadyForQuery → 客户端
```

核心思想一句话：**PostgreSQL 的 UPDATE 是“追加一个新版本”（MVCC），而不是原地覆盖**——旧元组被标记 xmax，新元组另写一份，旧版本由 VACUUM 回收。

---

## 0.5 PostgreSQL 整体架构图

```mermaid
flowchart TB
    subgraph CLIENT["客户端 Clients"]
        C1["psql / JDBC / ODBC / SQLAlchemy 等应用"]
    end

    subgraph PM["postmaster 主守护进程"]
        PM1["监听端口 :5432<br/>认证 pg_hba.conf<br/>fork 每连接一个 backend 进程<br/>子进程监控与崩溃恢复"]

        subgraph BGPROC["后台辅助进程 Background Processes"]
            direction LR
            CK["checkpointer<br/>定期 CHECKPOINT<br/>刷脏页"]
            BGW["background writer<br/>平滑刷<br/>shared buffer 脏页"]
            WW["walwriter<br/>异步刷 WAL buffer"]
            AV["autovacuum launcher<br/>→ worker<br/>回收 dead tuple"]
            WALS["WAL sender<br/>流复制发送"]
            LR["logical replication<br/>launcher/worker"]
            SC["stats collector<br/>（PG15 起并入共享内存 pgstat）"]
        end

        subgraph BACKEND["连接进程（每连接一个进程）"]
            direction LR
            B1["backend #1<br/>（处理 UPDATE…）"]
            B2["backend #2 …"]
            B3["私有内存：<br/>work_mem / maintenance_work_mem / temp_buffers"]
        end

        subgraph SHMEM["共享内存 Shared Memory"]
            direction LR
            SB["Shared Buffers<br/>数据页缓存<br/>（shared_buffers）"]
            WB["WAL Buffers<br/>WAL 写缓冲"]
            CL["CLOG (pg_xact)<br/>事务提交状态"]
            LK["锁表 / Snapshot /<br/>MultiXact / 失效消息 /<br/>pgstat"]
        end
    end

    subgraph DISK["磁盘 PGDATA（data 目录）"]
        direction LR
        BASE["base/&lt;oid&gt;/<br/>表和索引数据文件<br/>（8KB 块，1GB 分段）"]
        GLB["global/<br/>集群级系统表<br/>pg_control 等"]
        PWAL["pg_wal/<br/>WAL 预写日志<br/>16MB 段"]
        XACT["pg_xact/<br/>CLOG 位图"]
        OTHER["pg_multixact/ pg_subtrans/<br/>pg_commit_ts/ pg_stat/ …"]
        CONF["postgresql.conf<br/>pg_hba.conf"]
    end

    STANDBY["Standby 备库（热备/只读）<br/>walreceiver 持续回放 WAL"]

    C1 -->|"libpq 协议"| PM1
    PM1 --> BACKEND
    B1 --- SHMEM
    B2 --- SHMEM
    BACKEND --- BGPROC
    SHMEM -->|"read / write / fsync"| DISK
    PWAL -->|"pg_wal 流式发送（物理流复制）"| STANDBY

    %% ===== 高对比度配色 =====
    classDef client fill:#bfdbfe,stroke:#1e40af,stroke-width:2px,color:#111827,font-weight:bold
    classDef master fill:#fef3c7,stroke:#b45309,stroke-width:2px,color:#111827,font-weight:bold
    classDef bgproc fill:#fecaca,stroke:#b91c1c,stroke-width:2px,color:#111827
    classDef backend fill:#ddd6fe,stroke:#6d28d9,stroke-width:2px,color:#111827
    classDef shmem fill:#a7f3d0,stroke:#047857,stroke-width:2px,color:#111827,font-weight:bold
    classDef disk fill:#f9a8d4,stroke:#9d174d,stroke-width:2px,color:#111827
    classDef standby fill:#fed7aa,stroke:#c2410c,stroke-width:2px,color:#111827,font-weight:bold

    class C1 client
    class PM1 master
    class CK,BGW,WW,AV,WALS,LR,SC bgproc
    class B1,B2,B3 backend
    class SB,WB,CL,LK shmem
    class BASE,GLB,PWAL,XACT,OTHER,CONF disk
    class STANDBY standby

    style CLIENT fill:#dbeafe,stroke:#1e40af,stroke-width:3px,color:#1e40af
    style BGPROC fill:#fee2e2,stroke:#b91c1c,stroke-width:2px,color:#991b1b
    style BACKEND fill:#ede9fe,stroke:#6d28d9,stroke-width:2px,color:#5b21b6
    style SHMEM fill:#d1fae5,stroke:#047857,stroke-width:3px,color:#065f46
    style DISK fill:#fce7f3,stroke:#9d174d,stroke-width:3px,color:#831843
    style PM fill:#fffbeb,stroke:#b45309,stroke-width:3px,color:#92400e

    linkStyle default stroke:#374151,stroke-width:2px
```

要点：
- **一个连接 = 一个进程**（backend），无共享线程，隔离性强、单连接开销大 → 需要连接池（PgBouncer）。
- **一切经 shared buffers**：backend 不直接写数据文件，先改内存页 + 写 WAL，由 checkpointer/bgwriter 异步落盘。
- **WAL 是中心**：主备复制、崩溃恢复、逻辑解码都从 pg_wal 出发。
- 与 UPDATE 全链路的对应：执行器改的页在 Shared Buffers，WAL 记录先进 WAL Buffers，提交时 fsync 到 pg_wal/，dead tuple 由 autovacuum worker 回收。

## 1. 连接层：请求如何到达后端

1. **postmaster** 监听端口（默认 5432），收到新连接后 `fork()` 出一个 **backend 进程**（`BackendStartup` → `BackendRun` → `PostgresMain`）。
2. 后端进入 `PostgresMain` 消息循环，读取前端协议消息：
   - **简单查询协议**：`Q (Query)` → 进入 `exec_simple_query()`，整条 UPDATE 一次性走完解析→执行。
   - **扩展协议**：`Parse`/`Bind`/`Execute` → 进入 `exec_parse_message` / `exec_bind_message` / `exec_execute_message`，解析和执行分离，可走 prepared plan。
3. 每条语句执行前由 `start_xact_command()` 确保处于事务中（自动为单条 UPDATE 开启隐式事务）。
4. `pg_stat_activity`、超时检查、中断信号（SIGINT → `CALLBACK` cancel）也挂在这个循环上。

---

## 2. 解析阶段（Parser）→ 解析树

入口：`pg_parse_query(query_string)`（src/backend/parser/parser.c）

### 2.1 词法分析
- `scanner.l`（flex）：把文本切成 token：关键字 `UPDATE/SET/WHERE`、标识符 `t/a/id`、常量 `10`、操作符 `=`、`+`。
- 关键字通过 `ScanKeywords` 哈希表识别；标识符经 `downcase_truncate_identifier` 统一转小写并截断到 `NAMEDATALEN`（63 字节）。
- 处理引号标识符、字符串字面量、美元引用、注释。

### 2.2 语法分析
- `gram.y`（bison，LALR(1)）：按文法规则把 token 流归约成解析树。
- UPDATE 的产生式最终构造节点链：

```
RawStmt
 └─ UpdateStmt
      ├─ relation:   RangeVar (schemaname=NULL, relname="t", inh=true)
      ├─ targetList: List<UpdateTargetList>
      │    └─ ResTarget (name="a", val=A_Expr(a, '+', 1))
      ├─ whereClause: A_Expr(id, '=', 10)
      ├─ fromClause / returningClause / withClause (若有的话)
      └─ (PG15+) setFrom 函数更新、MERGE 不在此节点
```

- 此阶段**只看语法**，不查表是否存在、不做权限检查。
- 输出进入内存上下文 `MessageContext`（跨语句缓存解析树用）。

---

## 3. 分析阶段（Analyzer）→ 查询树 Query

入口：`parse_analyze_fixedparams` / `transformUpdateStmt()`（src/backend/parser/analyze.c）

主要工作（对应 `transformUpdateStmt` 内部步骤）：

1. **打开目标表**：`transformRangeTableSrc` → `parserOpenTable` → `relation_openrv`，得到 `Relation`，同时在此处做**权限检查**（`ExecAS`：`pg_class_aclcheck(ACL_UPDATE)`；若无 UPDATE 权限但属于 WHERE 用到的列则报权限错）。
2. **构建 Query 树**：填充 `queryTargetList`、`rtable`（Range Table Entry，RTE_RELATION 类型，含 `updatedCols` 位图）。
3. **转换 SET 子句**：`transformUpdateTargetList`
   - 每个 `ResTarget` 在目标表属性中查找列 → 记录列号到 `Query->targetList` 的 `resno`；
   - 校验表达式类型与列类型匹配（`coerce_to_target_type`，必要时插入隐式 cast）；
   - 同一列被 SET 两次报错 `multiple assignments to same column`；
   - 结果形成 `targetList`（类型 `TargetEntry`，其中 ressortgroupref 无用、resjunk=false）。
4. **转换 WHERE**：`transformWhereClause` → 表达式化为 `quals`（`a=10` 变成 `OpExpr`），内含 `Var(varno=1, varattno=列号)` 引用。
5. **FROM 子句**（`UPDATE t FROM ...`）：加为额外 RTE。
6. **解析后的关键结构**：

```c
Query {
  commandType = CMD_UPDATE,
  resultRelation = 1,           /* rtable 中目标表的下标 */
  rtable = [ {relid=t_oid, rtekind=RTE_RELATION, updatedCols={a}} ],
  targetList = [TargetEntry(a+1 → attr a)],
  jointree = {fromlist=[RTRangeTblRef(1)], quals=OpExpr(id=10)}
}
```

---

## 4. 重写阶段（Rewriter）

入口：`QueryRewrite()` → `rewriteRuleAction` 等（src/backend/rewrite/rewriteHandler.c）

- 一般 UPDATE 直接透传（规则系统无自定义规则时）。
- 若目标表是**自动可更新视图**：`rewriteTargetView` 把 UPDATE 改写到底层基表（视图 RTE 换成基表，SET 的列做映射）。
- 处理 RLS 行级安全策略（`pg_policy`）：把策略 quals 以 `WithCheckOption` / securityQuals 方式挂到 Query 上，执行时对每行强制校验。
- 带触发器/外键影响的表结构（`pg_trigger`、`pg_constraint`）在执行阶段读取，不在重写阶段。

---

## 5. 规划阶段（Planner）→ 计划树

入口：`pg_plan_queries` → `planner()` → `standard_planner()` → `update_target_list` / `inheritance_planner`（有继承表时）

### 5.1 生成路径与代价估算
1. **统计信息**：读取 `pg_statistic`（由 ANALYZE 维护）：`id` 的 MCV、直方图、distinct 数 → `eqsel` 估算 `id=10` 选择率。
2. **候选路径**：`make_one_rel` →
   - Seq Scan（`create_seqscan_path`）：代价 = 页面 IO + CPU 元组处理；
   - Index Scan on id（`create_index_path`）：`btcostestimate`，若 `id` 有 btree 索引且选择率低则胜出；
   - 位图扫描（多个可用索引时）。
3. **WHERE→索引匹配**：`match_clauses_to_index` 把 `OpExpr(id=10)` 映射为 IndexClause。
4. SELECT 估算行数 = reltuples × 选择率。

### 5.2 UPDATE 计划特有内容
- **并行规划受限**：UPDATE 的目标扫描在 PG 16 之前不能并行（PG 16+ 目标表可以并行扫描，但 `ModifyTable` 仍由 leader 汇聚，`parallel_mode` 大多数 UPDATE 场景依旧用不上并行写）。
- 生成顶层计划节点 `ModifyTable`：

```
PlannedStmt
 └─ ModifyTable (operation=CMD_UPDATE)
      ├─ plannedTargetRelation: 目标表 oid
      ├─ arbiterIndexes:         ON CONFLICT 用（UPDATE 无）
      ├─ targetAttrs:            被 SET 的列号列表
      ├─ withCheckOptionLists:   RLS 校验 (若有)
      ├─ returningLists:         RETURNING 投影 (若有)
      ├─ rowMarks / epqParam:    EvalPlanQual 参数
      └─ 计划子树:
           └─ Index Scan on t_pkey (id = 10)
                → 输出整行 (含 ctid/junk 列 "ctid")
```

- **Junk 过滤器**：计划会在 scan 输出里携带 `ctid`（物理行指针），UPDATE 需要它定位旧行——由 `make_targetlist` 中加入 `JunkFilter` 处理。
- **执行器初始化**：`CreatePlanState`（`ExecInitModifyTable`）时读出触发器描述符（`ExecBRUpdateTriggers` 前置行级 BEFORE 触发器等）。

---

## 6. 执行阶段（Executor）

入口：`ExecutorStart` → `ExecutorRun` → `standard_ExecutorRun` → 拉取计划（ Volcano 迭代器模型：`ExecProcNode` 逐条拉元组）

### 6.1 数据流

```
IndexScan(Next) ──每拉到一行──▶ ModifyTable ──▶ ExecUpdate()
      (满足 id=10 的行, 含 ctid)
```

### 6.2 ExecUpdate 的关键步骤（src/backend/executor/nodeModifyTable.c）

1. **权限/RLS 再校验**：`ExecWithCheckOptions(WCO_RLS_UPDATE_CHECK)`（策略下每行检查）。
2. **BEFORE ROW 触发器**：`ExecBRUpdateTriggers` —— 用户可以在此改 newtuple 甚至返回 NULL 取消更新。
3. **计算新元组**：把 `targetList` 计算出的新值套进旧元组的格式 → `newtuple`（HeapTuple，内存中，`heap_form_tuple`）。
4. **物理更新：heap_update()**（见第 7 节）。
5. **索引维护**：`ExecInsertIndexTuples` —— 为新元组在所有受影响索引上插入索引项（HOT 时可跳过，见 7.4）。
6. **AFTER ROW / AFTER STATEMENT 触发器**：进 `afterTriggers` 队列，语句末尾统一定位执行。
7. **RETURNING**：把新元组投影后返回给客户端。
8. 循环直到 scan 输出耗尽 → `ExecutorEnd`。

### 6.3 并发冲突：EvalPlanQual (EPQ)

若 `heap_update` 返回 `TM_Updated`（别人也在改这一行）且**该行的 xmax 事务还没提交**，执行器进入 `EvalPlanQual`：

- 拿到锁后**重新取该行的最新版本**，用**本语句的原快照**重新评估 WHERE；
- 仍满足 → 对新版本执行更新；不满足 → 跳过该行。
- 这就是 PostgreSQL “Read Committed 下 UPDATE 跟随最新已提交版本” 的实现机制。

---

## 7. 存储层核心：heap_update（MVCC 原地写新版本）

位置：src/backend/access/heap/heapam.c `heap_update()`

### 7.1 定位与加锁
1. 由 `ctid` 读到旧元组所在页 → `ReadBuffer`（可能触发 buffer miss → 读磁盘 → shared buffer）。
2. **对页加排他锁**（`LockBuffer` LW_EXCLUSIVE，`buffer_std`），对元组加**行级锁**（`tuple lock`：`HeapLockTuple`，UPDATE 是 `LockTupleExclusive`，多版本下用 multixact/lock bytes 记录）。
3. `HeapTupleSatisfiesUpdate`（可见性判断，基于快照和 hint bits）：
   - `TM_Ok` → 继续；
   - `TM_BeingModified` + 未提交 → 走 EPQ 或 `XactLockTableWait` 等待；
   - `TM_Updated`（已被已提交事务改） → 若 `cmax >= 本命令号` 报错（同一命令内两次改同一行）；否则 ExecUpdate 决定跳过或 EPQ。
   - `TM_Invisible` / `TM_SelfModified` 等错误分支。

### 7.2 写新版本（核心 MVCC 动作）
1. 检查页面空间；**新元组尽量放同一页**（利于 HOT）→ `RelationGetBufferForTuple` 找宿主页（可跨页，支持跨页 TOAST）。
2. **TOAST**：新值超长字段先 `toast_tuple` 外置到 pg_toast 表（每列压缩/外置策略）。
3. `RelationPutHeapTuple` 把新元组写入宿主页：
   - 新元组头部：`t_xmin = 当前事务 xid`（不变），`t_xmax = 0`，`t_ctid = 自身`。
4. **就地改旧元组头**（仅几十字节，不移动旧元组数据）：
   - `oldtuple.t_xmax = 当前 xid`
   - `oldtuple.t_ctid = 新元组的 ctid`  ← 形成 **版本链**
   - 设置 infomask 位：`HEAP_XMAX_INVALID` 清除、`HEAP_XMAX_COMMITTED/ABORTED` 视情况、`HEAP_HOT_UPDATED`（若是 HOT）
5. 若有并发的锁等待者（multixact），设置 `HEAP_XMAX_IS_MULTI` 或生成 MultiXactId。

### 7.3 写 WAL（先写日志，脏页后写）
1. `XLogInsert(RM_HEAP_ID, XLOG_HEAP_UPDATE, rdata)` 把“旧 xmax + 新元组位置 + 新数据”编成 redo 记录；
2. WAL buffer 加 `WALInsertLock`，记录写入 `wal_buffers`，拿到 **LSN**；
3. 把两个页的 `page->pd_lsn = LSN`，并 `MarkBufferDirty`；
4. **在 commit 前就释放页锁**（WAL 先落盘的规则保证崩溃可恢复）；WAL 本身要到事务提交时才 fsync（`synchronous_commit=on`）。
5. `clog`（pg_xact）在提交时才置位，崩溃恢复依赖 WAL 重放。

### 7.4 HOT Update 优化
满足条件（SET 未触及索引列 + 新版本能放进同一页）时：
- **不写任何索引项**（省大量 IO）、旧版本链通过 `HEAP_HOT_UPDATED` 标记 + 索引指向旧元组的 ctid 跳转即可找到新版本；
- 空间不足则退化为普通跨页 update（需更新所有索引）。
- 这就是为什么“不要把频繁更新的列放进索引”是常见优化。

### 7.5 死元组与 Vacuum
- 旧元组（被 xmax 标记）成为 **dead tuple**，对其他快照仍“可见”直到更新事务提交且所有早先快照消失；
- **VACUUM**（autovacuum）扫描死元组：截断版本链、回收页内空间、更新 FSM、必要时冻结 xmin；
- 长事务会阻止 vacuum 推进 `xmin horizon` → 表膨胀（常见性能问题）。

---

## 8. 索引更新细节

- 非 HOT 时对**每个索引**调用对应 AM 的 `aminsert`（btree: `_bt_doinsert`）：
  - 写入 `newtuple.tid` 作为索引项；
  - 唯一索引做唯一性检查（检查“同 key 且 xmax 未失效”的活元组，冲突则 `unique_violation`）。
- 旧索引项**不会立刻删除**（索引是 append-only + 指向死元组），由 vacuum 阶段 `btbulkdelete` 回收。
- TOAST 表自身无二级索引，主键即 chunk_id+seq。

---

## 9. 事务提交阶段（xact.c）

入口：`CommitTransaction()`（隐式事务在语句结束时由 `finish_xact_command` 触发）

1. **AFTER 触发器**执行（`AfterTriggerEndXact`，此前 deferred constraint 也在此验证）。
2. **写 COMMIT 的 WAL 记录**：`XLogInsert(RM_XACT_ID, XLOG_XACT_COMMIT)`（携带提交时间戳等）。
3. **WAL 刷盘**：`XLogFlush(commitLSN)`
   - `synchronous_commit = on`  → fsync WAL 文件（保证持久性，默认）；
   - `off` → 交给 walwriter 异步写（可能丢最近几百 ms，但不会不一致）；
   - `remote_apply` → 等待备库回放。
4. **置 CLOG（pg_xact）状态为 COMMITTED / IN_PROGRESS→COMMITTED**，设置 `pg_commit_ts`、提交时间戳。
5. **释放锁**：LockTable 的行锁、页锁在提交时统一释放（释放前需保证 WAL 已持久）。
6. **失效消息**：把本次 UPDATE 影响的 catalog/cache invalidation 广播给其他 backend（`ProcessInvalidationMessages`）。
7. **事务结束资源清理**：`ResourceOwnerRelease`（buffer pin、文件句柄、元组槽）。
8. 发送 `CommandComplete`，回到 `PostgresMain` 循环等下一条命令。

### 回滚路径（异常时）
- `AbortTransaction()`：WAL 写 ABORT 记录（或 lazily 由 hint bit 标记）、CLOG 置 ABORTED、释放锁、已写的脏页**不回滚**——MVCC 读端会把该 xmax 视为无效，旧版本自然恢复可见；VACUUM 清理。

---

## 10. 一次 UPDATE 的完整时序图

```mermaid
sequenceDiagram
    participant C as 客户端
    participant B as Backend进程
    participant P as Parser/Analyzer/Rewriter
    participant PL as Planner
    participant E as Executor
    participant H as Heap存储层
    participant W as WAL子系统

    C->>B: Query "UPDATE t SET a=a+1 WHERE id=10"
    B->>B: start_xact_command (隐式开启事务, 分配xid延迟)
    B->>P: pg_parse_query
    P-->>B: RawStmt(UpdateStmt)
    B->>P: parse_analyze (打开表, 权限检查, 类型推断)
    P-->>B: Query(CMD_UPDATE)
    B->>P: QueryRewrite (视图/RLS改写)
    P-->>B: Query'
    B->>PL: planner
    PL-->>B: PlannedStmt(ModifyTable←IndexScan, 带ctid junk列)
    B->>E: ExecutorStart/Run
    loop 每个满足WHERE的行
        E->>H: heap_update(old_ctid, newtuple)
        H->>H: 行锁+页排他锁, 可见性检查
        alt 并发冲突未提交
            H-->>E: TM_Updated → EvalPlanQual 重评最新版本
        end
        H->>H: 旧元组 xmax=xid, ctid→新版本<br/>新元组写入(尽量同页, HOT判定)
        H->>W: XLogInsert(XLOG_HEAP_UPDATE) → LSN
        H->>H: 两个buffer 标记dirty, pd_lsn=LSN
        H-->>E: TM_Ok
        E->>E: ExecInsertIndexTuples(非HOT)
        E->>E: BEFORE/AFTER触发器, RETURNING投影
    end
    E-->>B: 语句执行完毕
    B->>W: XLogInsert(XLOG_XACT_COMMIT) + XLogFlush(强制fsync)
    B->>B: CLOG置COMMITTED, 释放行锁/页锁, 失效消息广播
    B-->>C: CommandComplete + ReadyForQuery
```

---

## 11. 关键源码索引（PG 16, src/backend/）

| 阶段 | 入口函数 | 文件 |
|---|---|---|
| 主循环 | `PostgresMain` / `exec_simple_query` | tcop/postgres.c |
| 解析 | `pg_parse_query` (scanner.l / gram.y) | parser/ |
| 分析 | `transformStmt` → `transformUpdateStmt` | parser/analyze.c |
| 重写 | `QueryRewrite` | rewrite/rewriteHandler.c |
| 规划 | `standard_planner` / `inheritance_planner` | optimizer/plan/planner.c |
| 执行器 | `ExecutorRun` → `ModifyTable` → `ExecUpdate` | executor/nodeModifyTable.c |
| EPQ | `EvalPlanQual` | executor/execMain.c |
| 堆更新 | `heap_update` | access/heap/heapam.c |
| 可见性 | `HeapTupleSatisfiesUpdate` | access/heap/heapam_visibility.c |
| TOAST | `toast_tuple` 系列 | access/common/toast_internals.c |
| WAL | `XLogInsert` / `XLogFlush` | access/transam/xlog.c |
| 提交 | `CommitTransaction` | access/transam/xact.c |
| 锁 | `XactLockTableWait` / `LockTuple` | storage/lmgr/ |
| Vacuum | `vacuum_heap` / `heap_page_prune` | commands/vacuumlazy.c |

---

## 12. 性能视角小结（UPDATE 慢的常见原因）

| 现象 | 根因 | 对应机制 |
|---|---|---|
| 锁等待 | 另一事务长持行锁 | `XactLockTableWait` + EPQ |
| 写放大 | 每行写一份新版本 + WAL | MVCC 追加模型 |
| 表膨胀 | 长事务阻塞 vacuum 回收 dead tuple | 7.5 节 |
| 索引 IO 爆炸 | 频繁更新索引列 → 无法 HOT | 7.4 节 |
| checkpoint 风暴 | 大量脏页堆积 | bufmgr + bgwriter/checkpointer |
| 复制延迟 | WAL 量大 / `synchronous_commit=remote_apply` | 第 9 节 |

理解这条链路的核心收获：**UPDATE = “新版本追加 + 旧版本标记 + WAL 先行 + 事务提交点”**，所有可见性、并发、崩溃恢复行为都从这套 MVCC/WAL 设计推导出来。
