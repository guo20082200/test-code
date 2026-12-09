# SQL 执行全链路（PostgreSQL 版）

> 本文档整合 PostgreSQL 四类 SQL（UPDATE / INSERT / DELETE / SELECT）的执行全链路，以及 PG 的崩溃恢复机制。与 MySQL「Server 层 + InnoDB 引擎层」的双层结构不同，PostgreSQL 是**单体架构**：解析、重写、优化、执行、缓冲、WAL、提交全部在**同一个 backend 进程**内完成——没有跨引擎接口，也就没有 redo/binlog 之间的内部 2PC。四类写语句共享同一套底层机制（MVCC 堆内追加、WAL、CLOG、checkpoint、FPW），恢复机制则把这些碎片串成完整体系。
>
> 全文基于 PostgreSQL 15/16 源码，参数默认值均以 15/16 为准。

## 目录

1. 连接与协议：libpq、postmaster/backend 进程模型
2. SQL 编译层：词法语法解析 → 语义分析 → 查询重写
3. 优化器：统计信息、代价模型、GEQO、并行、JIT
4. 执行器：Volcano 迭代器模型
5. 写路径主线：UPDATE 的 MVCC 全链路（heap_update / EvalPlanQual / HOT / TOAST / 索引）
6. 缓冲区管理：shared_buffers 与两级缓存
7. WAL 与提交：XLogInsert、FPW、synchronous_commit、组提交
8. 提交与回滚：CommitTransaction、CLOG、失效消息
9. 数据落盘：bgwriter、checkpointer、checkpoint
10. 崩溃恢复：startup 进程、WAL 重放、pg_control
11. SELECT 快照读：MVCC 可见性
12. MySQL ↔ PostgreSQL 对照
13. 源码路径索引与速查卡

---

## 问题索引

| 编号 | 问题 | 锚点 | 关键词 |
|------|------|------|--------|
| Q1 | 一条 SQL 在 PostgreSQL 的全链路总览 | [Q1](#q1-全链路总览一图流) | 七阶段 / 进程模型 / 先日志后数据 |
| Q2 | 客户端协议：简单协议 vs 扩展协议 | [Q2](#q2-客户端协议简单协议-vs-扩展协议) | libpq / Parse/Bind/Execute / pipeline |
| Q3 | 连接进来后发生了什么：postmaster fork backend | [Q3](#q3-postmaster-与-backend) | fork / max_connections / InitPostgres |
| Q4 | 词法与语法分析怎么做 | [Q4](#q4-词法与语法分析) | scan.l / gram.y / pg_parse_query |
| Q5 | 语义分析：打开表、权限、类型推断 | [Q5](#q5-语义分析-parse_analyze) | parse_analyze / rtable / RowExclusiveLock |
| Q6 | 查询重写：视图与 RLS | [Q6](#q6-查询重写-queryrewrite) | 规则系统 / 视图展开 / 行级安全 |
| Q7 | 优化器（上）：统计信息与代价模型 | [Q7](#q7-优化器统计信息与代价模型) | pg_statistic / seq_page_cost / random_page_cost |
| Q8 | 优化器（下）：GEQO、并行、JIT、计划缓存 | [Q8](#q8-优化器-geqo并行jit计划缓存) | geqo_threshold / jit_above_cost / generic plan |
| Q9 | 执行器：Volcano 迭代器模型 | [Q9](#q9-执行器volcano-迭代器模型) | ExecProcNode / PlanState / ModifyTable |
| Q10 | UPDATE 全链路：heap_update 与 MVCC 版本链 | [Q10](#q10-update-全链路heap_update-与-mvcc-版本链) | xmax / t_ctid / 追加新元组 |
| Q11 | EvalPlanQual：并发更新冲突怎么处理 | [Q11](#q11-evalplanqual并发更新冲突) | TM_Updated / 丢失更新 / 隔离级别 |
| Q12 | HOT update：什么时候可以完全不碰索引 | [Q12](#q12-hot-update) | fillfactor / heap_page_prune / n_tup_hot_upd |
| Q13 | TOAST：大字段存哪里 | [Q13](#q13-toast大字段存储) | pg_toast / 压缩 / EXTENDED |
| Q14 | 索引维护：ExecInsertIndexTuples 的代价 | [Q14](#q14-索引维护execinsertindextuples) | 非HOT / 唯一性检查 / 索引膨胀 |
| Q15 | 缓冲区管理：shared_buffers 与两级缓存 | [Q15](#q15-缓冲区管理shared_buffers-与两级缓存) | ReadBuffer / clock-sweep / pin / LWLock |
| Q16 | WAL（上）：XLogInsert、LSN 与 FPW | [Q16](#q16-wal-上xloginsertlsn-与-fpw) | wal_buffers / 整页镜像 / 无 doublewrite |
| Q17 | WAL（下）：提交 fsync、synchronous_commit、组提交 | [Q17](#q17-wal-下提交fsyncsynchronous_commit组提交) | XLogFlush / commit_delay / PG 的"双1" |
| Q18 | 提交与回滚：CommitTransaction 与 CLOG | [Q18](#q18-提交与回滚committransaction-与-clog) | pg_xact / 失效消息 / 回滚零物理恢复 |
| Q19 | 数据落盘：bgwriter、checkpointer 与 pd_lsn 铁律 | [Q19](#q19-数据落盘bgwritercheckpointer-与-pd_lsn-铁律) | checkpoint_timeout / max_wal_size / spread checkpoint |
| Q20 | 崩溃恢复：startup 进程与 pg_control | [Q20](#q20-崩溃恢复startup-进程与-pg_control) | redo LSN / rmgr 重放 / 单日志无需对账 |
| Q21 | SELECT 快照读：MVCC 可见性判断 | [Q21](#q21-select-快照读mvcc-可见性判断) | Snapshot / HeapTupleSatisfiesMVCC / hint bits |
| Q22 | MySQL ↔ PostgreSQL 对照总表 | [Q22](#q22-mysql--postgresql-对照总表) | undo/CLOG / 2PC/单点提交 / purge/VACUUM |
| Q23 | 关键源码路径索引与速查卡 | [Q23](#q23-关键源码路径索引与速查卡) | 函数名 → 源码文件 |

---

## 考点导览（追问链）

```text
链路主线:
  协议(Q2) → 进程(Q3) → 解析(Q4) → 分析(Q5) → 重写(Q6) → 优化(Q7/Q8)
    → 执行(Q9) → 写堆(Q10) → 冲突(Q11) → HOT(Q12) → TOAST(Q13) → 索引(Q14)
    → 缓冲(Q15) → WAL(Q16) → 提交(Q17) → 事务收尾(Q18) → 落盘(Q19) → 恢复(Q20)

高频追问链 1「写并发」:
  UPDATE 撞行 → 等锁 → 对方提交后怎么办? (Q11 EvalPlanQual)
  → 为什么不报错/在哪个隔离级别报错? (Q11 隔离级别差异)
  → 不碰索引的更新能不能优化? (Q12 HOT)
  → 旧版本堆里越堆越多怎么办? (Q18 回滚 + VACUUM, Q22 purge 对照)

高频追问链 2「崩溃安全」:
  commit 返回时磁盘上是新是旧? (Q10 时间线: 旧数据 + 已持久安全)
  → 靠什么保证? (Q16/Q17 WAL + XLogFlush)
  → 页写一半掉电怎么办? (Q16 FPW 替代 doublewrite)
  → 重启后从哪开始重放? (Q19 checkpoint REDO 点 → Q20 startup 重放)
  → 未提交事务要不要回滚? (Q18: CLOG 仍是 IN_PROGRESS → 天然不可见, 不用物理回滚)

高频追问链 3「与 MySQL 对比」:
  undo/redo/binlog 对应 PG 的什么? (Q18/Q20/Q22)
  双1 对应 PG 的什么参数组合? (Q17)
  doublewrite 对应 PG 的什么? (Q16 FPW)
  purge 对应 PG 的什么? (Q22 autovacuum)
  内部 2PC 为什么 PG 不需要? (Q17/Q22 单引擎单日志)
```

---

## Q1 全链路总览（一图流）

**问题：** 一条 UPDATE 语句从客户端发出到数据真正落盘，在 PostgreSQL 内部完整经历了哪些阶段？涉及哪些进程和子系统？

**答案：** 先给主线 SQL（与 MySQL 版同一个业务例子，便于对照记忆）：

```sql
UPDATE td_company_profile SET name = 'X' WHERE id = 100;
```

### 一图流（整体流程图）

```mermaid
flowchart TD
    A["客户端: UPDATE td_company_profile SET name='X' WHERE id=100"] --> B
    B["阶段一 协议+进程<br/>libpq 简单/扩展协议送达<br/>postmaster fork 出的 backend 接手"]
    B --> C["阶段二 编译<br/>pg_parse_query 词法语法<br/>parse_analyze 打开表/查权限/类型推断<br/>QueryRewrite 视图展开/RLS"]
    C --> D["阶段三 优化<br/>planner 读 pg_statistic<br/>代价模型选路径 → PlannedStmt"]
    D --> E["阶段四 执行<br/>ExecProcNode 迭代取行<br/>ModifyTable → ExecUpdate"]
    E --> F["阶段五 MVCC 写堆<br/>heap_update: 旧元组打 xmax + ctid<br/>新元组追加进页(版本链)<br/>非HOT则 ExecInsertIndexTuples"]
    F --> G["阶段六 WAL<br/>XLogInsert 追加到 wal_buffers<br/>得到 LSN"]
    G --> H["阶段七 提交<br/>XLogFlush(fsync 落盘)<br/>CLOG 标 COMMITTED → 放锁<br/>发失效消息 → 返回 OK"]
    H --> I["异步落盘<br/>bgwriter/checkpointer 刷脏页<br/>刷前必须 XLogFlush(pd_lsn)<br/>checkpoint 推进"]
```

> 核心结论只有两句：**先日志，后数据（WAL）**；**提交的边界是「WAL 落盘」的边界，不是「数据页落盘」的边界**。PG 没有 undo——旧版本本身就留在堆里，回滚只是在 CLOG 上打个 ABORTED 标记。

### 总览（七个阶段）

```text
阶段一  协议+进程:   libpq 协议(Q 或 P/B/E 报文) → postmaster fork 的 backend
阶段二  编译:        pg_parse_query → parse_analyze(开表/权限/类型) → QueryRewrite(视图/RLS)
阶段三  优化:        planner: pg_statistic 统计 + 代价模型 → PlannedStmt(计划树)
阶段四  执行:        Volcano 迭代器 ExecProcNode 逐行拉取 → ModifyTable 分发 DML
阶段五  MVCC 写堆:   heap_update: 旧元组打 xmax + t_ctid 指向新元组; 新元组追加进页
阶段六  WAL:         XLogInsert 边改边追加 wal_buffers → LSN(先日志后数据)
阶段七  提交:        XLogFlush fsync → CLOG 标 COMMITTED → 释放锁 + 失效消息 → 返回 OK
异步:   落盘与提交解耦 — bgwriter/checkpointer 刷脏页, 刷前必须 XLogFlush(页的 pd_lsn)
```

### 与 MySQL 链路的第一个分岔

```text
MySQL:  连接器 → 分析器 → 优化器 → 执行器 --SQL接口--> InnoDB
        (Server 层与引擎层是两套代码, 权限 precheck 在执行器, 数据在引擎)

PG:     backend 进程内一条直线:
        解析 → 分析 → 重写 → 规划 → 执行, 全程同一进程同一地址空间
        (没有引擎边界, 也就没有 redo/binlog 双日志, 没有 2PC 握手)
```

### 数据在各位置的状态时间线（最容易懵的地方）

```text
时刻               堆页(shared_buffers内)     WAL buffer    WAL磁盘     堆文件(磁盘)
heap_update 后     旧元组(xmax已打)+新元组     已追加        未必        旧数据
commit 返回 OK     同上                       —            新值✓       旧数据  ← 但已"持久安全"
后台刷脏后         新旧版本都在(脏→干净)      —            新值✓       新旧版本都在
VACUUM 之后        只剩可见版本               —            新值✓       只剩新版本
```

> 注意与 MySQL 的本质差异：PG 刷盘落下去的不是"新值覆盖旧值"，而是**新旧两个版本**——真正的"值替换"发生在读路径（可见性判断选版本）和 VACUUM（回收死版本）。

---

## Q2 客户端协议：简单协议 vs 扩展协议

**问题：** libpq 与服务端之间有哪两种协议？Parse/Bind/Execute 三段式解决了什么问题？

**答案：** PostgreSQL 前后端走自定义的二进制协议（PG 3.0，基于 TCP 5432 或 Unix socket），消息都是 `类型字节(1B) + 长度(4B) + 载荷`。

```text
简单协议(Query 消息 'Q'):                 扩展协议(Parse/Bind/Execute):
C: 'Q' + SQL 文本                         C: 'P' Parse(语句名, SQL, 参数类型OID[])
S: 解析→分析→重写→优化→执行 一条龙          S: '1' ParseComplete  (只解析, 不执行)
S: 'T' RowDescription(结果列描述)          C: 'B' Bind(语句名→门户portal, 绑定参数值)
S: 'D' DataRow ×N                          S: '2' BindComplete
S: 'C' CommandComplete                     C: 'D' Describe('S'语句/'P'门户)
S: 'Z' ReadyForQuery                       C: 'E' Execute(门户, 取N行)
                                           S: 'D' DataRow ×N → 'C' CommandComplete
                                           C: 'S' Sync
                                           S: 'Z' ReadyForQuery
```

- **简单协议**：一条 Query 消息里可以塞多条 SQL（分号分隔），它们在**同一个隐式事务**里执行，任何一条失败整体回滚。解析/优化每条 SQL 都要重做一遍。
- **扩展协议**：把"解析 + 规划"与"执行"拆开。`Parse` 生成**预备语句**（prepared statement），`Bind` 把参数绑上去生成**门户**（portal），`Execute` 反复执行门户。**解析与规划只做一次，执行可做 N 次**——这正是 `PREPARE/EXECUTE` SQL、JDBC PreparedStatement、`PQexecParams` 的底层。
- **Bind 的参数**以文本或二进制格式传输，天然免掉 SQL 注入拼接；参数类型在 Parse 时可声明 OID 或留 0 让服务端推断。
- **流水线模式（pipeline mode）**：PG 14 的 libpq 支持，一次性把多组 Parse/Bind/Execute 排队发出，用 `PQpipelineSync` 统一收点——高延迟链路上大幅省往返（RTT）。
- 错误统一走 `ErrorResponse 'E'`，带 SQLSTATE 错误码（如 `23505` 唯一冲突）；取消查询走独立的取消连接（CancelRequest）。

```text
执行入口对应源码 [src/backend/tcop/postgres.c]:
  简单协议:    exec_simple_query()
  Parse:       exec_parse_message()
  Bind:        exec_bind_message()
  Execute:     exec_execute_message()
  总消息循环:  PostgresMain()
```

> MySQL 对照：MySQL 协议里对应 COM_QUERY 与 COM_STMT_PREPARE/EXECUTE；PG 扩展协议的粒度更细（Parse/Bind/Describe/Execute/Sync 各自独立报文），为连接池与流水线留了更大余地。

---

## Q3 postmaster 与 backend

**问题：** 一条连接进来，postmaster 做了什么？为什么 PG 用"每连接一个进程"模型？

**答案：**

```text
postgres(postmaster 主进程):
  监听 TCP:5432 + Unix socket
  accept() → BackendStartup() → fork() 出 backend 子进程
  backend: 认证(pg_hba.conf: scram-sha-256/trust/cert...) → InitPostgres()
           → 挂入共享内存 ProcArray(拿到 MyBackendId / PGPROC)
           → PostgresMain() 消息循环, 开始读协议报文

postmaster 自身不碰数据, 只做三件事: 接受连接 / 管理子进程 / 信号转发
辅助进程由 postmaster 启停:
  bgwriter(干净提前量) checkpointer(刷检查点) walwriter(WAL落OS)
  autovacuum launcher/workers  walsender(流复制)  archiver(WAL归档)
  startup(崩溃恢复期, 唯一干活的恢复进程)
```

- **每连接一个进程**：fork 成本与每进程若干 MB 内存，决定了 PG 不适合超高连接数（默认 `max_connections = 100`），生产上用 pgbouncer 等池化。
- **进程间靠共享内存协作**：shared buffers、WAL buffer、ProcArray、SI 消息队列、锁表、CLOG/SLRU 缓冲全在共享内存里；backend 之间没有共享的执行器状态。
- **隔离性**：一个 backend 崩溃（段错误），postmaster 会杀掉所有其他 backend，再由 startup 进程做崩溃恢复——单进程坏不连累别人，但要全库重启恢复（SIGQUIT 全员退出）。
- 每个连接的私有内存：TopMemoryContext / MessageContext / 每表达式的 ExprContext 等，全部 MemoryContext 体系管理，事务/语句结束成批释放。

> MySQL 对照：MySQL 是单进程多线程（每连接一线程，线程池插件可复用）；PG 是多进程，连接成本更高但故障隔离更强、代码无需考虑线程安全。

---

## Q4 词法与语法分析

**问题：** PG 的解析器是怎么把 SQL 文本变成语法树的？涉及哪些源码文件？

**答案：**

```text
exec_simple_query(query_string)                    [tcop/postgres.c]
  └─ pg_parse_query(query_string)                  [parser/parser.c]
       └─ raw_parser()                             [parser/parser.c]
            ├─ 词法: scan.l  (flex)  → base_yylex
            │    把文本切成 token: 关键字 / 标识符 / 常量 / 运算符 / 注释
            └─ 语法: gram.y  (bison) → base_yyparse
                 按 SQL 语法规则归约 → List<RawStmt> (原始语法树)
```

以主线 SQL 为例，产出的语法树大致是：

```text
RawStmt(UpdateStmt)
  ├─ relation:  RangeVar("td_company_profile")
  ├─ targetList: UpdateTarget("name" := Const('X'))
  └─ whereClause: A_Expr(=, ColumnRef(id), Const(100))
```

关键设计点：

- **解析器是"纯语法"的**：`gram.y` 归约过程中**不查系统目录**——表存不存在、列对不对、类型匹配与否，解析阶段一概不知。这让 PG 能解析出"引用了不存在对象"的语句结构（报错也要有树才能报），也让 plancache 能在对象定义变化后重新分析。
- 关键字表在 `kwlist.h`；标识符默认小写折叠（加双引号保留大小写）。
- 每条语句的解析成本微小（微秒级），但在高频点查场景，扩展协议/预编译可以把这点钱也省掉。
- 多语句简单查询解析成 **List**，随后逐条走"分析 → 重写 → 规划"，**共享一个隐式事务**。

> MySQL 对照：MySQL 8.0 有独立的分析器阶段（含预处理：确认表存在、列存在）；PG 把这些"确认"工作放到了下一步——语义分析（parse_analyze）。

---

## Q5 语义分析 parse_analyze

**问题：** 语法树如何变成可优化的 Query？表什么时候打开、权限什么时候查、类型什么时候定？

**答案：**

```text
parse_analyze(RawStmt, ...)                       [parser/analyze.c]
  ① transformStmt: UpdateStmt → transformUpdateStmt → Query
  ② 处理 FROM/WHERE/目标列:
     addRangeTableEntryForRelation()              [parser/parse_relation.c]
       - table_openrv(): 打开表并加锁
           SELECT → AccessShareLock
           UPDATE/DELETE/INSERT → RowExclusiveLock   (锁持有到事务结束)
       - 表不存在 → ERROR: relation "xxx" does not exist
       - 权限检查: pg_class_aclcheck(relacl)
           UPDATE 权限不足 → ERROR: permission denied for table xxx
           (名字解析受 search_path 影响, 也是在这里完成)
  ③ transformWhereClause(): 表达式树化 + 类型推断
       Const(100) 若是 '100' 文本(unknown 类型) → coerce_type 定型为 int4
       运算符 = 按两侧类型查 pg_operator 精确选定
  ④ SET name='X' → TargetEntry(resno/resorigtbl/attnum 绑定列号)
产出: Query 结构 { rtable 范围表, jointree, targetList, commandType=CMD_UPDATE }
```

- **Query 是优化器的输入**：它已经"语义完备"——表打开过、列号绑定过、表达式定型过，但还没决定"怎么取数"。
- **权限检查发生在分析期**（打开表时），执行器 `ExecutorStart` 还会用 `ExecCheckRTPerms` 统一复查一遍——双保险，与 MySQL"连接器只认证、执行器 precheck 查表权限"的安排不同。
- **锁的语义**：UPDATE 拿的是表级 `RowExclusiveLock`，与普通 SELECT 的 `AccessShareLock` **互不冲突**——读写不阻塞；只与 `AccessExclusiveLock`（ALTER/DROP）冲突。DML 之间的行级互斥不靠表锁，靠元组上的 xmin/xmax（见 Q10/Q11）。
- 隐式类型转换、`ON CONFLICT` 子句、`RETURNING` 子句都在这一步整理进 Query。

> MySQL 对照：PG 在分析期就打开表拿锁，MySQL 到优化器/执行器才打开引擎句柄；PG 的"表级意向锁 + 行级 xmin/xmax"让 DDL 之外几乎不存在锁冲突。

---

## Q6 查询重写 QueryRewrite

**问题：** 分析完为什么还要有一个重写（rewrite）阶段？视图和 RLS 是什么时候展开的？

**答案：**

```text
pg_analyze_and_rewrite → pg_rewrite_query()        [rewrite/rewriteHandler.c]
  └─ QueryRewrite(Query)
       ① 规则系统: 视图本质是 pg_class 里带 _RETURN 规则的假表
          → 把 rtable 里的视图条目替换成视图定义子查询(原位展开)
          (一层套一层视图就递归展开; INSTEAD OF 触发器/规则控制可写视图)
       ② 行级安全 RLS: get_row_security_policies()
          → 依据 pg_policy 把策略谓词作为 securityQuals 挂进计划
          → 同时登记 WithCheckOption(写操作提交前再校验)
       ③ 物化视图: 查询直接读物化表(不用展开), 刷新才依赖规则
```

- **视图 = 存储的查询**，每次引用都展开成子查询再交给优化器（优化器还会把它内联/拉平）。没有"视图查询慢一档"的固有税，代价与手写子查询一致。
- **RLS 的执行语义**：读路径上，策略谓词让不可见行直接消失；写路径上，新值必须通过 `WITH CHECK` 校验（执行器 `ExecWithCheckOptions` 强制复查，防止绕过）。表所有者默认豁免（`FORCE ROW LEVEL SECURITY` 可关掉豁免）。
- 重写后仍是 **Query**（逻辑计划）；真正的物理计划要到 planner 才生成。
- 这一层也是 Hook 的集散地（`planner_hook`、`ExecutorRun_hook` 等），很多扩展（Citus、TimescaleDB）就在重写/规划交界处改写 Query。

---

## Q7 优化器：统计信息与代价模型

**问题：** PG 优化器依据什么选索引？代价模型里的核心参数有哪些？统计信息长什么样？

**答案：** PG 是基于代价（cost-based）的优化器，入口 `planner()` / `standard_planner()` [optimizer/plan/planner.c]。

```text
数据字典: pg_statistic (ANALYZE 维护, 默认采样 300 × default_statistics_target(100) 行)
  每列最多 5 个统计槽(slot):
    slot1 MCV  最常见值 + 出现频率
    slot2 HISTOGRAM 等高直方图(去掉MCV后, 估范围选择率)
    slot3 CORRELATION 物理顺序与逻辑顺序的相关系数(估索引扫描随机页数)
    n_distinct: 唯一值数(全局估计或按组比例)
  给人看的视图: pg_stats
```

代价模型（[optimizer/path/costsize.c]）：

```text
顺序扫描:  cost = seq_page_cost(1.0) × 页数
                + cpu_tuple_cost(0.01) × 行数
                + cpu_operator_cost(0.0025) × WHERE 条目数
索引扫描:  cost = 索引页访问 + 堆页访问
                堆页 ≈ 预估行数 × (1 - correlation) 方向上更随机
                随机页单价 random_page_cost(4.0) — SSD 常调到 1.1
                + cpu_index_tuple_cost(0.005) × 索引条目
缓存暖度:  effective_cache_size(4GB) — 纯提示参数, 不分配内存,
           告诉优化器"二级缓存(含OS cache)大概多大", 影响随机页折价
```

- **选路**：同一个表访问会生成多个 Path（SeqScan / IndexScan / BitmapScan / TID Scan…），连接生成 NestLoop/HashJoin/MergeJoin 三类，`make_one_rel()` [optimizer/path/allpaths.c] 里穷举比较，最终选 cost 最小的转成 Plan。
- **点查 `WHERE id=100`**：id 上有索引时，选择率 1/n_distinct，索引扫完胜；`WHERE country='US'` 这种低选择性谓词，MCV 频率高达 80% 时全表扫反而便宜——**统计信息过期是"该走索引不走"的第一嫌疑**。
- 相关参数：

```text
default_statistics_target = 100     -- 直方图桶数, 复杂分布可调 200~500
random_page_cost          = 4.0     -- 机械盘合适; NVMe 建议 1.1
seq_page_cost             = 1.0     -- 基准单位, 一般不动
effective_cache_size      = 4GB     -- 建议 RAM 的 50~75%
work_mem                  = 4MB     -- 排序/哈希每节点内存, 超了落盘临时文件
hash_mem_multiplier       = 2.0     -- 哈希节点可用 work_mem × 该系数
```

- 统计由 `ANALYZE`（或 autovacuum 的 analyze 部分）刷新；大表变化 10%~20% 就该 analyze。

> MySQL 对照：InnoDB 用索引基数（cardinality 采样 B+ 树若干叶）+ 成本模型；PG 的统计信息更细（MCV + 直方图 + 相关系数），且完全显式可查（pg_stats）。

---

## Q8 优化器：GEQO、并行、JIT、计划缓存

**问题：** 表太多连接顺序怎么搜？JIT 什么时候生效？预编译语句的计划缓存怎么工作？

**答案：**

```text
① 连接顺序搜索:
   FROM 里关系数 < geqo_threshold(12) → 动态规划 standard_join_search
                                        [optimizer/plan/planmain.c]
   ≥ 12 → GEQO 遗传算法 [optimizer/geqo/geqo_main.c]
          geqo_effort=5(1~10), 由它推种群与代数; 边重组交叉
          特点: 不保证最优, 但避免 12+ 表 DP 的组合爆炸
② 并行: Gather/Gather Merge 下挂 partial 计划
   max_parallel_workers_per_gather = 2 (总闸 max_parallel_workers = 8)
   parallel_setup_cost=1000 / parallel_tuple_cost=0.1 决定"值不值得并行"
   seqscan/hashjoin/聚合 都可并行; 小表高频点查不会并行(不划算)
③ JIT: 表达式编译(LLVM) jit=on(默认)
   jit_above_cost = 100000      -- 计划总代价超过才启用
   jit_optimize_above_cost = 500000
   作用: 把逐行表达式解释器(函数指针链)编译成机器码; 大分析查询受益
   注意: 未编译 LLVM 的发行包 jit=on 也无效; 点查场景可全局 jit=off 避免编译开销
④ 计划缓存(plancache.c): 预备语句存"分析+重写"结果, 执行时按需规划
   plan_cache_mode = auto:
     前几次用 custom plan(参数代入后规划, 最优)
     之后若 generic plan(通用参数化计划)代价不劣 → 切 generic 免重复规划
   缓存依赖失效消息: 表结构/统计变化 → relcache 失效 → 下次执行重新规划(Q18)
```

> MySQL 对照：MySQL 的 join 顺序搜索是贪心+穷举混合，没有遗传算法；没有服务端 JIT；预处理语句的计划缓存语义与 PG generic/custom 类似但更简单。

---

## Q9 执行器：Volcano 迭代器模型

**问题：** PG 执行器是什么模型？一条计划的执行是怎么驱动的？DML 从哪里出口？

**答案：**

```text
生命周期 [executor/execMain.c]:
  ExecutorStart → InitPlan: 计划树(Plan) → 状态树(PlanState), ExecInitNode 递归初始化
  ExecutorRun   → 顶层 ExecProcNode(planstate) 反复拉取
  ExecutorFinish → 触发 AFTER 触发器等收尾
  ExecutorEnd   → ExecEndNode 递归释放

Volcano 拉取模型:
  顶层节点要一行 → 向孩子 next() → 孩子再向孙子 next() → 逐行上浮
  每个节点实现自己的产出函数:
    ExecScan(顺序扫) / ExecIndexScan / ExecBitmapHeapScan
    ExecNestLoop / ExecHashJoin / ExecMergeJoin / ExecSort / ExecHashAgg ...
  表达式求值: ExprState 预编译成步骤数组(函数指针), 每行在 ExprContext 里求值
  内存纪律: 每行处理完 ResetExprContext — 短命内存(元组拷贝)随时回收
```

DML 的出口是计划树顶部的 **ModifyTable** 节点 [executor/nodeModifyTable.c]：

```text
ExecModifyTable:
  从孩子(扫描/连接子计划)拿一行"候选行"
  → 按 commandType 分发: ExecInsert / ExecUpdate / ExecDelete
  → ExecUpdate 内部: 前检查(BEFORE ROW触发器/WCO) → heap_update() ← 真正写堆
     → 返回码处理(见Q11) → 非HOT则 ExecInsertIndexTuples (见Q14)
  → 支持 ON CONFLICT、分区路由(ExecFindPartition)、RETURNING
```

- 并行查询下，每个 worker 独立跑同一份 partial 计划，Gather 汇总行——模型不变，只是"多个人拉同一棵树"。
- PG 至今是逐行 Volcano（没有向量化执行器），靠 JIT/表达式编译/批量元组插槽（TTS）弥补；对点查 OLTP 影响不大。

> MySQL 对照：MySQL Server 执行器同为 Volcano 模型，InnoDB 作"取行器"被拉取；PG 的执行器直接内建全部算子，ModifyTable 取代了 MySQL"执行器调引擎写接口"的分层。

---

## Q10 UPDATE 全链路：heap_update 与 MVCC 版本链

**问题：** PG 的 UPDATE 为什么不是"就地改值"？heap_update 到底做了什么？MVCC 版本链长什么样？

**答案：** 这是 PG 与 InnoDB 分歧最大的一问。**PG 的 UPDATE = 追加一个新元组 + 把旧元组标记为"被本事务更新"**，旧元组的旧值原样保留。

### heap_update 的动作分解 [access/heap/heapam.c]

```text
① 定位旧元组: 索引扫描(IndexScan → index_getnext) 拿到 TID → heap_fetch
   对页 pin + 共享锁, 可见性判断 HeapTupleSatisfiesUpdate:
     对本事务可见且未被锁 → 走更新
     被别人更新/删除中     → TM_Updated/TM_BeingModified → Q11 EvalPlanQual

② 准备新元组:
   t_xmin = 当前事务id (谁写的)
   t_cid  = 命令id (同事务第几条命令, 可能折成 ComboCID)
   t_ctid = 指向自己(新版本自身)

③ 选落点:
   判断是否可 HOT(改的列都不在索引里, 见Q12):
     可HOT → 优先放回同一个页(页满则退化为非HOT找新页)
     非HOT → RelationGetBufferForTuple 经 FSM(空闲空间图)找新页, 页可自动扩展

④ 写 WAL(先日志!): log_heap_update 构造 XLOG_HEAP_UPDATE 记录
   [旧页号+旧偏移 | 新页号+新偏移 | 新元组数据 | 两页若 checkpoint 后首改 → 整页镜像FPW]
   XLogInsert → 拿到 LSN

⑤ 改内存页(改完把 LSN 盖到两个页头 pd_lsn):
   旧元组: t_xmax = 当前事务id, 清 HEAP_XMAX_INVALID 位
           t_ctid → 指向新元组的 TID            ← 版本链的"前进指针"
   新元组: 填入页内空位, 页标脏
   (此刻磁盘上还是旧数据 — 脏页交给异步, 见Q19)

⑥ 非HOT → 对每个索引 ExecInsertIndexTuples 插入"新TID"条目 [executor/execIndexing.c]
   HOT   → 索引一个字节都不动(Q12)
```

### 元组头部（版本链的载体）

```text
HeapTupleHeaderData (23B + null bitmap):
  t_xmin  4B  写入者事务id
  t_xmax  4B  删除/更新者事务id(0=有效)
  t_cid   4B  命令id(cmin/cmax 复用, 多用 ComboCID)
  t_ctid  6B  ItemPointer: 自己的位置; 被更新后 → 指向新版本
  t_infomask2/t_infomask: 标志位(HEAP_XMAX_INVALID/HEAP_HOT_UPDATED/...)
  t_bits:     NULL 位图
```

### 版本链长什么样

```text
页内(同一页, HOT情形):
  lineptr1 ──(LP_REDIRECT 重定向)──┐
  lineptr2: [xmin=T1 xmax=T3 ctid→lp4 | name='旧值']   ← 旧版本
  lineptr3: [xmin=T2 ...]                              ← 其他事务的版本
  lineptr4: [xmin=T3 ctid→lp5 | name='X']              ← T3 第一次更新
  lineptr5: [xmin=T3 ...   | name='Y']                 ← T3 第二次更新

跨页(非HOT情形): 旧元组 t_ctid 直接指向新页里的新元组 TID
链的方向: 永远从旧版本指向新版本; 读的人按自己的快照沿链走到"对自己可见"的版本
```

| | InnoDB | PostgreSQL |
|---|---|---|
| 旧版本存哪 | undo log（回滚段） | 堆表本身（旧元组原地不动） |
| 版本链怎么串 | 行内 roll_ptr → undo 记录 | t_ctid → 下一个版本 TID |
| 回滚 | 用 undo 把页改回去 | CLOG 标 ABORTED，数据不动 |
| 谁回收旧版本 | purge 线程清 undo | VACUUM / heap_page_prune 清死元组 |

### 一句话复述

> **UPDATE = ExecUpdate → heap_update：旧元组打 xmax、t_ctid 指向新元组，新元组（xmin=自己）追加进页成脏页（边改边 XLogInsert），非 HOT 再向所有索引插新条目；提交时 XLogFlush + CLOG 标 COMMITTED。磁盘永远不是"被改写"，而是"又多了一个版本"。**

---

## Q11 EvalPlanQual：并发更新冲突

**问题：** 两个事务同时 UPDATE 同一行会怎样？PG 怎么避免丢失更新？

**答案：**

```text
T1: UPDATE t SET v=1 WHERE id=100;  (未提交)
T2: UPDATE t SET v=2 WHERE id=100;  ← 撞上 T1 改过的版本

heap_update 返回 TM_Updated / TM_BeingModified
  → T2 调 XactLockTableWait: 等在 T1 的事务 id 上(不是行锁队列, 是等事务)

T1 提交后, T2 醒来, 分两种隔离级别:

READ COMMITTED(默认):
  → 取该行的"最新已提交版本"
  → EvalPlanQual [executor/execMain.c]:
      用本计划"从那一行继续"的限定条件(Qual)重新评估最新版本
      ├─ 通过 → 在新版本上执行本 UPDATE (效果: 基于别人改完的行再改, 不丢更新)
      └─ 不通过(id=100 的条件已被对方改掉) → 跳过该行
  → 这套"换最新版本重跑一遍判断"的机制就是 EvalPlanQual(EPQ)

REPEATABLE READ / SERIALIZABLE:
  → 直接报错: could not serialize access due to concurrent update
     (RR 的快照语义不允许"基于别人的新版本"继续, 让应用重试)

T1 回滚后:
  → 旧版本"复活"(xmax 是回滚事务 → 无效), T2 直接改它, 无需 EPQ
```

- **为什么需要 EPQ**：READ COMMITTED 的语义是"每条语句看到最新已提交快照"。不加 EPQ 直接改旧版本 = 覆盖 T1 的修改（丢失更新）；直接改新版本而不重验 WHERE = 可能改了不该改的行。EPQ 的本质是**把"定位该行的那段计划"对新版本重放一遍**。
- 普通行锁（`SELECT FOR UPDATE`）同样走这条路径：LockRows 节点先锁行，被锁行更新后同样 EPQ 重评估。
- 高并发热点行场景，EPQ 重评估有成本（可能重复执行扫描子树），这就是"热点行更新吞吐低"的来源之一；MySQL 在类似场景走"锁等待 + 半一致读"。

> MySQL 对照：InnoDB RR 下 UPDATE 是"当前读 + 行锁等待"，被并发改过的行直接锁住排队，提交后无需重新评估；PG 的 READ COMMITTED 则是"等 → 拿最新版 → EPQ 重验"，语义更接近"基于最新状态重放谓词"。

---

## Q12 HOT update

**问题：** 什么是 HOT（Heap-Only Tuple）更新？为什么它能让 UPDATE 几乎不碰索引？

**答案：**

```text
HOT 两个必要条件:
  ① 本条 UPDATE 修改的列, 不属于任何索引(HeapDetermineColumnsInfo 判定)
  ② 新版本能放进旧版本所在的同一个页

满足时 heap_update 走 HOT 路径:
  ✗ 不调用 ExecInsertIndexTuples — 所有索引零改动, 免掉 N 个索引的插入+WAL
  ✓ 索引条目仍指向"链头"line pointer, 页内做 LP_REDIRECT 重定向:
      索引 → lineptr1(链头, 可重定向) → lp4 → lp5 (纯页内指针跳转)
  ✓ 链头旧条目被裁剪(prune)后, 索引甚至不用改就自动指到新链头
```

- **页内修剪（pruning）**：访问页面时顺手执行 `heap_page_prune` [access/heap/pruneheap.c]，把"本页内已死且无人再引用"的 HOT 版本就地摘除、整理重定向——不等 VACUUM 也能缓解页内碎片。
- **fillfactor**：默认 100（页填满）；预期 HOT 频繁的表设 70~90，给页内"原地更新"留空间。
- **观察指标**：`pg_stat_user_tables.n_tup_upd / n_tup_hot_upd`，比率越高索引压力越小。
- **失效场景**：改了任何索引列、或页真的满了 → 退化成普通非 HOT 更新（见 Q14 的索引代价）。
- 大量 UPDATE 的表配合 `fillfactor` + 避免索引覆盖被改列，是 PG UPDATE 调优的第一板斧。

> MySQL 对照：InnoDB 修改非索引列时二级索引天然不用动（二级索引用主键做指针）；PG 要靠 HOT 机制达成同样效果，且条件更苛刻（还要求同页）。

---

## Q13 TOAST：大字段存储

**问题：** 一行超过 8KB 页装不下怎么办？PG 怎么存 text/jsonb 大字段？

**答案：**

```text
触发: 行总大小逼近 ~2KB(TOAST_TUPLE_THRESHOLD ≈ 页大小/4) 开始尝试压缩
策略(逐级): 压缩(pglz / lz4) → 仍超则行外存储 → 压缩+行外
行外: 专门隐藏表 pg_toast.pg_toast_<主表reloid>
      大值切成 ~2000B(1996B) 的 chunk, 每行一个 chunk, 带 (chunk_id, seq) 索引
      主表该列只剩 18B 指针(varattrib, 含长度/类型/压缩标志)

四种列存储策略(attstorage):
  PLAIN     不压不外置 (如 int, bool)
  MAIN      先压, 实在不行才外置 (text 默认)
  EXTERNAL  不压, 但可外置
  EXTENDED  先压后外置 — 默认(可压就压, 压完还大就外置)
```

- **对全链路的影响**：TOAST 表自身的修改**同样走 WAL**（它就是普通堆表）；UPDATE 只改小列、大列没动时，TOAST 数据整体不重写（指针原样拷贝）——这是 PG 大字段更新的优势。
- 读路径：解 TOAST 是透明的（`detoast_attr`），但代价真实存在——行外字段访问是**按 chunk 的索引扫描**，`SELECT 大字段 WHERE ...` 慢的常见根源。
- `lz4`（PG 14+ 可选默认压缩，`ALTER TABLE ... ALTER COLUMN ... SET COMPRESSION lz4`）比 pglz 快数倍，压缩比略低。
- TOAST 让 PG 单行可以大到 1GB——**"行必须完整住在一页里"的铁律在 PG 的表述是：行内可压缩/外置部分后，剩余部分必须住在一页里**。

> MySQL 对照：InnoDB 溢出走"页内 20B 指针 → 溢出页链"（DYNAMIC 行格式，同行空间内）；PG 走"独立 TOAST 堆表 + chunk 索引"，语义更像一张隐藏的 blob 表。

---

## Q14 索引维护：ExecInsertIndexTuples

**问题：** 非 HOT 更新为什么要把所有索引都插一遍？唯一索引怎么检查？索引膨胀从哪来？

**答案：**

```text
ExecInsertIndexTuples [executor/execIndexing.c]:
  对表的每个索引:
    index_insert(索引, 新值, itup, 新TID, ...,
                 唯一索引 → UNIQUE_CHECK_YES)
  唯一检查: 对唯一索引做"存活版本"探测
    (并发场景两个事务插同键 → 后者等前者事务结果再判, 期间唯一性由索引本身把守)

代价核算(非HOT UPDATE):
  1 次行更新 = 1 条 heap WAL + 旧页/新页(可能2页)脏化
             + 每个索引 1 条插入 + 每索引 1 条 WAL + 索引页脏化
  10 个索引的表改一个被索引列 → 写放大 ≈ 原来的 10+ 倍
```

- **版本链的索引代价**：索引条目指向**所有版本**的 TID（旧版本的索引条目要等死版本被回收才删），这是 PG 索引比 InnoDB（二级索引只挂主键）更"胖"的根源。
- **索引膨胀与回收**：死元组清理时，VACUUM 把"指向死 TID"的索引条目批量收集（dead TID 数组）后走 `bulkdelete` 回收；PG 13+ B-tree 支持 **dedup**（去重压缩）、PG 14 支持 **bottom-up deletion**（HOT 链就地删索引条目）——都在缓解膨胀，但**改不动"非 HOT 更新必然插索引"这个源头**。
- **INSERT 与 DELETE 对照**：

```text
INSERT:  heap_insert + 每索引 index_insert
DELETE:  只打 xmax(t_ctid 不动), 索引条目原地保留 → 回收同样靠 VACUUM
UPDATE:  新版本 + 非HOT时全索引插入(本问主角)
```

> 调优启示：把"频繁更新的列"排除出索引、多建覆盖查询所需的窄索引而非宽索引、大表考虑 fillfactor——三件事都指向同一个目标：让更多 UPDATE 变成 HOT。

---

## Q15 缓冲区管理：shared_buffers 与两级缓存

**问题：** PG 怎么缓存数据页？ReadBuffer 的完整路径是什么？pin 和 LWLock 各保护什么？淘汰算法为什么不是 LRU？

**答案：**

```text
两级缓存模型:
  shared_buffers (默认128MB, 生产建议 RAM 25%)
     └ PG 自己管理的 8KB 页框阵列 (BLCKSZ=8192)
  OS page cache
     └ 同一份数据在 OS 里通常还有一份拷贝 → "双重缓存"
  effective_cache_size(4GB) 告诉优化器两级加起来的暖度, 但不分配任何内存

ReadBufferExtended → BufferAlloc [storage/buffer/bufmgr.c]:
  ① 哈希表查 (RelFileLocator, ForkNumber, BlockNumber) → buffer id
      BufMappingLock 分 128 个分区(partition), 查/插只锁对应分区
  ② 命中: PinBuffer(pin计数+1, usage_count++) → 直接用
  ③ 未命中: StrategyGetBuffer [buffer/freelist.c] → clock-sweep 扫 victim
      victim 脏 → 先按 WAL 铁律刷盘(Q19) 才能让出
      victim 被 pin → 跳过继续扫; 全 pinned → 报错(缓冲太小或 pin 泄漏)
  ④ 从磁盘 pg_pread 读 8KB 入页框, PinBuffer → 返回

clock-sweep (为什么不是 LRU):
  每个缓冲带 usage_count(0~5): 命中+1(封顶5), 扫描经过-1, 减到 0 抓走
  无全局链表、无频繁移动, O(1)均摊; 效果近似 LRU 且天然抗"全表扫描污染"
  (InnoDB 用 LRU young/old 5/8 + 3/8 分区解决同一个问题)
```

锁的层次（谁保护谁）：

```text
buffer header 自旋锁(s_lock):   保护标志位/计数器 — 纳秒级
buffer content LWLock(每缓冲一把): 保护页内字节(读:共享 / 改:排他) — 微秒级
BufMappingLock(128分区):        保护"页号→缓冲号"哈希表
heavyweight lock(锁表):         保护逻辑对象(表/行/事务), 与缓冲无关
pin: 不是锁, 是引用计数 — "内容锁已放, 但页框不许换出"
     pin 由 ResourceOwner 记账, 事务结束/连接退出兜底全部释放
```

- **检查工具**：`pg_buffercache` 扩展可看每缓冲装的谁、脏否、usage_count。
- **全表扫描的连锁反应**：大量页涌入会按 clock-sweep 自然稀释热点（usage_count 机制天然抗污染，无需 InnoDB 式分区缓解）。
- **读路径的随机 IO**：B+ 树没有"聚簇"概念——PG 堆表上任何索引扫描取多列都要按 TID 回堆取行（类似 MySQL 回表），所以 `random_page_cost` 对 PG 选路影响更大。

> MySQL 对照：Buffer Pool 一级缓存 + OS cache 同样双缓冲；PG 的 shared_buffers 传统建议只给 25% 内存（大了 LWLock 竞争与 double-caching 得不偿失），InnoDB 则鼓励 50~75%——这是两套架构下经验值相反的经典考点。

---

## Q16 WAL（上）：XLogInsert、LSN 与 FPW

**问题：** PG 的 WAL 记录了什么？LSN 是什么？没有 doublewrite 的 PG 怎么防断页？

**答案：**

```text
写入路径:
  XLogInsert(rmid, info, rdatas)        [access/transam/xloginsert.c]
    ① XLogRecordAssemble: 组装记录
        每个注册进来的数据页: 若该页的 pd_lsn < 当前 REDO 点
        → 说明它是 checkpoint 后第一次被改 → 把整页 8KB 镜像塞进记录 (FPW!)
        否则只记增量(页内偏移+新值, 或逻辑格式如删除元组的offset)
    ② WALInsertLock(共享内存里共 8 把) 排队
    ③ 把记录拷进 wal_buffers 的连续位置 → 得到这条记录的 LSN
    ④ 返回 LSN — 此刻日志只在内存!

wal_buffers:
  默认 -1 = shared_buffers/32, 下限 64KB, 上限 ≈ 16MB(一个 WAL 段)
  大批量写入(如 COPY)建议显式调到 16MB, 减少等待空间腾挪的压力

walwriter 后台: wal_writer_delay = 200ms, 把 WAL buffer 写到 OS(不 fsync)
```

- **LSN（Log Sequence Number）**：WAL 字节流的 64 位偏移，全库单调递增，是 PG 一切一致性的"时间线语言"——页头 `pd_lsn`、checkpoint 的 REDO 点、复制位点全是 LSN（`pg_current_wal_lsn()` 可观测）。
- **WAL 记录结构**：`XLogRecord` 头 24B（总长/xid/前记录LSN/资源管理器rmid/类型info/CRC）；rmgr 按对象分类：heap、btree、xact（事务状态）、clog、xlog（checkpoint 本身）……见 `src/include/access/rmgrlist.h`。 redo 记的是物理动作，崩溃恢复可以不看 SQL 语义机械重放——这一点与 InnoDB redo 完全同构。
- **FPW（full_page_writes=on 默认）为什么是 PG 的命根子**：

```text
断页(torn page)问题: 8KB 页底层设备可能只写进一半
  InnoDB 的答案: doublewrite — 先把完整页存到安全区再写真实位置
  PG 的答案:    checkpoint 后每页第一次修改时, WAL 里记整页镜像
      → 重放时: 页烂了 → 用 WAL 里的整页镜像整个重建, 再叠加增量
      → 相当于把"防断页"的成本转移到 WAL 空间与恢复重放量上
  关闭 FPW 可减 WAL 量, 但断电可能永久损坏数据 — 生产绝不可关
  hint bit 的修改默认不记 WAL; data checksums 或 wal_log_hints=on 时会
  FPW 化(否则从盘读页改个提示位就脏页, 会破坏断页防护)
  wal_compression = off(默认, 可 pglz/lz4/zstd): 压 FPW 的整页镜像, 省体积
```

> MySQL 对照：PG 的 WAL 同时扮演 InnoDB redo（物理恢复）**和** binlog 的部分角色（物理流复制、归档 PITR）；但 PG 没有"逻辑 ROW 日志"——逻辑变更要用逻辑解码从 WAL 挖（pgoutput）。

---

## Q17 WAL（下）：提交 fsync、synchronous_commit、组提交

**问题：** COMMIT 到底等什么？synchronous_commit 每个取值丢多少数据？PG 的"双 1"是什么？组提交怎么配？

**答案：**

```text
提交的强制动作只有一个: XLogFlush(本事务最后一条 WAL 的 LSN) [xlog.c]
  → 保证该 LSN 之前的 WAL: 已从 wal_buffers 写入 OS 并 fsync 到磁盘
  → wal_sync_method = fdatasync(Linux 默认)
  → 返回成功那一刻: 提交记录已在盘上 = 事务持久 (数据页还是旧的也没关系)

synchronous_commit 各取值:
  on(默认)       本机 fsync + (配置了同步备时)备库已收到并 fsync
  remote_apply   还要等备库"回放完成" — 读-your-writes 的跨机版本
  remote_write   备库收到即可(备库未 fsync)
  local          只等本机 fsync, 不管备库
  off            本机也不等! commit 立即返回
                 丢的只是最近几百 ms~1s 的 WAL(不会丢更早的已提交事务)
                 崩溃不损坏数据, 只可能"提交消失" — 与 MySQL 双1放松同型

组提交(commit group commit):
  commit_delay = 0(微秒, 超管参数) + commit_siblings = 5
  语义: 提交时若"活跃事务数 ≥ 5", 先睡 commit_delay 微秒
        让别的事务把 WAL 攒到同一批 → 一轮 fsync 服务多个提交
  PG 高并发下同一 WALInsertLock 队列上的提交本来就会自动组刷
  高并发写入场景 fsync 是瓶颈时: commit_delay=1000~10000 可显著摊薄
```

- **PG 的"双 1"**：

```text
MySQL:  innodb_flush_log_at_trx_commit=1 + sync_binlog=1  (每次提交两次 fsync)
PG:     fsync=on + synchronous_commit=on + full_page_writes=on   (三者默认即全开)
        单日志结构 → 一次 fsync 拿到与 MySQL"双1"等价的持久性
```

- **性能直觉**：PG 提交成本 ≈ 1 次 WAL fsync（+ 同步复制的额外等待）；没有 MySQL 那种"redo 一次 + binlog 一次"的两笔刷盘。

> MySQL 对照：MySQL commit 要走 redo prepare → binlog fsync → redo commit 三段握手；PG 单点提交，**XA 语义只在跨资源时才需要**（`PREPARE TRANSACTION`，受 `max_prepared_transactions=0` 默认关闭限制）。

---

## Q18 提交与回滚：CommitTransaction 与 CLOG

**问题：** CommitTransaction 提交后系统做了哪些收尾？事务状态存哪里？为什么 PG 的回滚几乎零成本？

**答案：**

```text
CommitTransaction [access/transam/xact.c]:
  ① 收尾用户语义: 延迟触发器队列 / NOTIFY / 预提交钩子
  ② RecordTransactionCommit:                                    ← 持久性分界线
       写 XLOG_XACT_COMMIT 记录 → XLogFlush (Q17)
       → TransactionIdSetTreeStatus [transam/clog.c]:
            CLOG(pg_xact 目录) 把该事务(含子事务)标 COMMITTED — 2bit/xid
       → ProcArrayEndTransaction [storage/ipc/procarray.c]:
            从共享 ProcArray 摘除 → 全局 xmin 推进 → VACUUM 可回收空间变多
       (CLOG 的落盘不单独 fsync — 崩溃后由 startup 从 WAL 的 commit
        记录重放 xact_redo 重建, 所以提交只需一次 fsync)
  ③ ResourceOwnerRelease → LockReleaseAll [storage/lmgr/lock.c]:
       释放本事务全部表锁/行锁/咨询锁
  ④ 失效消息: 本事务积累的 catcache/relcache 失效消息推入共享 SI 队列
       [utils/cache/inval.c] — 其他 backend 下一条命令开始时
       AcceptInvalidationMessages 处理 → 缓存失效 → 依赖它的预编译计划作废重规划
  ⑤ 释放快照/子事务/内存上下文 → 回到 idle, 发 ReadyForQuery 'Z'

CLOG(pg_xact) 的结构:
  每事务 2 bit: IN_PROGRESS(00) / COMMITTED(01) / ABORTED(10) / SUB_COMMITTED(11)
  4 事务/字节 → 百万事务 ≈ 256KB; 经 SLRU 缓冲访问, CLogControlLock 保护元数据
  可见性判断高频读它 → 常驻内存, 也可 pg_xactdump 类工具查看
```

**回滚为什么几乎零物理成本：**

```text
AbortTransaction:
  CLOG 标 ABORTED + 释放锁 + 丢弃快照 — 完了
  堆页里它已经改过的元组? 一个字节都不恢复!
    → xmin 为 ABORTED 的元组对所有快照天然不可见 = "逻辑上从未存在"
    → 这些死元组留待 VACUUM / heap_page_prune 物理回收
对比 InnoDB: 回滚要拿 undo 把每个页物理改回去(大事务回滚可能比执行还慢)
PG 哲学: 提交贵(1次fsync), 回滚贱(打个标记)
```

- **子事务（SAVEPOINT）**：每个 SAVEPOINT 分配子事务 id，回滚到点即把子事务标 ABORTED；父事务提交时子事务状态合并进 CLOG 树。滥用 SAVEPOINT 会撑爆子事务 SLRU/查找——另一个生产事故源。
- **失效消息的意义**：没有它，别的连接会拿着过期缓存（比如 DDL 后的旧表结构）继续跑——`ALTER TABLE` 后所有连接自动感知，靠的就是这一机制。

> MySQL 对照：InnoDB 的 undo 记旧值、回滚物理撤销；PG 无 undo，回滚 = 标记 + 逻辑不可见。InnoDB 的"事务在 redo 里带 prepare/commit 状态"，在 PG 里由 **CLOG + WAL commit 记录**两处等价表达。

---

## Q19 数据落盘：bgwriter、checkpointer 与 pd_lsn 铁律

**问题：** 脏页谁在刷？checkpoint 由什么触发？为什么刷页前必须先 XLogFlush(页的 pd_lsn)？

**答案：**

```text
两个后台进程分工:
① bgwriter [postmaster/bgwriter.c] — 日常保洁, 让前台永远找得到干净页框
   BgBufferSync: 跟在 clock-sweep 扫描手前面, 把"马上要被淘汰的脏页"提前刷掉
   bgwriter_delay          = 200ms  (轮询间隔)
   bgwriter_lru_maxpages   = 100    (每轮最多刷多少页)
   bgwriter_lru_multiplier = 2.0    (按近期需求量的2倍预判)
   它不推进 checkpoint, 只做"提前清洁"

② checkpointer [postmaster/checkpointer.c] — 定期结账
   CreateCheckPoint [xlog.c] 四步:
   ① 定 REDO 点: 此刻的 WAL 写入位置 → 之后产生的 WAL 才需要重放
      先把 checkpoint 记录写进 WAL(含 REDO LSN), 保证 REDO 点本身已持久
   ② BufferSync [bufmgr.c]: 收集全部脏页排序,
      匀速摊到 checkpoint_completion_target(0.9) × checkpoint_timeout
      的时间窗内刷完 — "spread checkpoint", 把 IO 毛刺削平
   ③ 对每一个要写的脏页: 先 XLogFlush(页头 pd_lsn), 再写页 ← WAL 先行铁律
   ④ fsync 所有数据文件 → 更新 global/pg_control 里的 checkpoint 位点
   ⑤ RemoveOldXlogFiles: 回收 REDO 点之前的 WAL 段

触发条件:
  checkpoint_timeout   = 5min  (时间到)
  max_wal_size         = 1GB   (WAL 用量逼近 → 提前触发; 是"软上限", 可被突破)
  min_wal_size         = 80MB  (回收段保底保留)
  手动 CHECKPOINT / 智能停机 / 在线备份开始
```

**铁律的因果**：页可以比它描述的 WAL 先写吗？不行。若数据页先落盘而对应 WAL 还在内存，一掉电：盘上是"新页"，WAL 没了——恢复后的状态 = 页里有本不该存在（未确认持久）的修改，且无法重放对账。所以 `FlushBuffer` 里写页之前**永远先** `XLogFlush(pd_lsn)`。这就是 WAL 协议在缓冲层的执行点。

- checkpoint 的三重意义（与 MySQL 完全同构）：

```text
1. 缩短恢复: 重启只重放 REDO 点之后的 WAL — checkpoint 越勤, 恢复越快
2. 回收 WAL: REDO 点之前的段可循环复用 — max_wal_size 就是"允许积压多少"
3. 平滑 IO: completion_target=0.9 → 用满 90% 窗口慢慢写, 避免突发全刷
   (MySQL 无此参数, redo 75%/90% 水位强刷就是写入毛刺的来源)
```

- `checkpoint_warning=30s`：checkpoint 间隔短于 30s 会告警——说明 `max_wal_size` 偏小或写入过大。
- **落盘粒度**：PG 每次刷的都是**完整 8KB 页**（与 InnoDB 的 16KB 整页同理——页必须整体完好校验和才有意义；PG 默认不开页校验和，`initdb --data-checksums` 可开）。
- **与提交解耦**：commit 返回 OK 时脏页可能还在内存——磁盘上是旧数据，但已持久安全；与 MySQL"commit 返回后磁盘还是旧值"完全同构。

> MySQL 对照：MySQL 靠 redo 水位被动加速刷脏；PG 用 max_wal_size（软上限）+ completion_target（主动摊匀）把刷脏节奏完全交给调度，写入更平滑。

---

## Q20 崩溃恢复：startup 进程与 pg_control

**问题：** 掉电重启后 PG 怎么恢复？REDO 从哪开始？未提交事务要不要回滚？pg_control 里有什么？

**答案：**

```mermaid
flowchart TD
    A["重启: postmaster 发现 pg_control 状态非正常关闭"] --> B["启动 startup 进程(唯一恢复进程)<br/>StartupXLOG [xlog.c]"]
    B --> C["读 global/pg_control<br/>取最近 checkpoint 的 REDO LSN"]
    C --> D["从 REDO LSN 顺序读 WAL<br/>XLogReadRecord → 按 rmid 分发"]
    D --> E{"记录类型"}
    E -->|"heap/btree 等物理修改"| F["rm_redo 重放<br/>(幂等: 比对 pd_lsn)<br/>页烂了? 用 FPW 整页镜像重建"]
    E -->|"xact 提交/中止"| G["xact_redo → CLOG 标状态"]
    F --> D
    G --> D
    D --> H["追平 WAL 末尾<br/>→ end-of-recovery checkpoint<br/>→ 接受连接"]
```

逐步说明：

```text
① pg_control [global/pg_control, 用 pg_controldata 查看]:
   Database cluster state: in production / in crash recovery / ...
   Latest checkpoint location / REDO location / TimeLineID
   系统标识符(systemid) / wal_level / max_connections 等
   (control 文件自身有 CRC; 损坏 = 集群级灾难, 只能靠备份或 pg_resetwal 抢救)

② 重放原则 — 单向重放, 不需要对账回滚:
   已提交事务 → WAL 里有 commit 记录 → xact_redo 标 CLOG COMMITTED → 数据保住
   未提交事务 → CLOG 仍是 IN_PROGRESS(或重放其 ABORT) → 元组对所有快照不可见
             → 不需要"回滚改页", 死元组交给 VACUUM — 与 Q18 回滚哲学一脉相承
   幂等性     → 重放时比对页头 pd_lsn, 已 ≥ 记录LSN 的页跳过 → 重复重放无害
   断页       → FPW 整页镜像直接重建(Q16) — PG 没有 doublewrite, 靠它兜底

③ 恢复结束: 打 end-of-recovery checkpoint, 清空恢复态, 正常服务
   时间线(TimeLine): PITR 回到过去再前滚会切新 timeline, history 文件记录分岔
```

- **单日志的优势**：MySQL 恢复要"redo prepare → 查 binlog 对账 → 补提交或回滚"三态判定；PG 只有 WAL 一本账，**事务是否提交的真相只有 CLOG + commit 记录两处且互相可推导**，恢复逻辑天然简单。
- **PITR（按时间点恢复）**：基础备份（`pg_basebackup`）+ 归档 WAL（`archive_mode=on` + `archive_command`）+ `recovery.signal` + `recovery_target_time`——对应 MySQL 的"全量备份 + binlog 重放"，PG 的"binlog"角色由归档的物理 WAL 承担。
- **跨资源分布式事务**：PG 本体不需要内部 2PC；与外部资源协调时用 `PREPARE TRANSACTION`（两阶段提交扩展，需开 `max_prepared_transactions`）——这才是 PG 里"prepare"二字唯一出现的地方。

---

## Q21 SELECT 快照读：MVCC 可见性判断

**问题：** SELECT 读到的到底是不是磁盘上那行？快照怎么取？可见性判断的完整规则是什么？

**答案：** 与写语句最本质的区别：SELECT 全程只读——**不产生 WAL、不改页、不参与提交**（除非读时顺手 prune 页或打 hint bit）。

```text
快照获取 GetTransactionSnapshot [utils/time/snapmgr.c]:
  READ COMMITTED:  每条语句开始时取新快照 → 能看到别人刚提交的
  REPEATABLE READ / SERIALIZABLE:  事务第一条语句定终身 → 全程同一快照
快照结构(Snapshot):
  xmin:   尚未结束的最老事务id (小于它的都已定局)
  xmax:   下一个待分配的事务id (大于它的都"还没出生")
  xip[]:  快照时刻仍活跃的 xid 列表
  curcid: 本事务的命令id(看到自己哪条命令的修改)

可见性判定 HeapTupleSatisfiesMVCC [access/heap/heapam_visibility.c]:
  对元组看 xmin(写入者):
    xmin 进行中 → 只对写入者自己可见(还要比 cid)
    xmin 已提交 且 xmin < snapshot.xmax 且不在 xip[] → 写入发生在我快照前 → 候选可见
    xmin 中止 / 提交晚于快照 → 不可见
  再看 xmax(删除/更新者):
    无效或未提交 → 该版本仍有效
    已提交且对快照可见 → 本快照视角该行"已删/已换版本" → 不可见
  判定过程大量依赖 hint bits: 首次判定后把"xmin已提交"等烙进 t_infomask
    → 后续判定免查 CLOG (hint bit 修改默认不记 WAL, 见 Q16 的例外)
```

- **读旧版本不需要"拼"**：InnoDB 要沿 roll_ptr 到 undo 里找旧值拼出来；PG 的旧版本**本来就在堆里**，可见性判断选中哪个版本，读哪个版本即可。代价是堆膨胀 + VACUUM 压力。
- **长事务的毒性**：快照的 xmin 卡住全局 xmin 地平线 → VACUUM 不能回收其后死元组 → 表/索引膨胀、WAL 涨——`idle_in_transaction_session_timeout`（默认 0，生产建议必设）就是为此。
- **SERIALIZABLE = SSI**：在快照隔离之上加谓词锁检测"读写反依赖环"，冲突则报 `serialization_failure`（40001）让应用重试——PG 是首个工业级 SSI 实现。
- **只读事务的优化**：纯 SELECT 的事务提交**不写 WAL**（RecordTransactionCommit 检测到无修改直接跳过）。

### 与写语句的对比总表

| 维度 | SELECT | INSERT/UPDATE/DELETE |
|------|--------|----------------------|
| 是否改堆页 | 否（除 hint/prune） | 是，追加新版本 |
| WAL | 不产生 | 边改边产生（XLogInsert） |
| CLOG | 只读判定用 | 提交/回滚时写 |
| 锁 | 不加行锁（快照读） | 行级 xmax/multixact + 表级 RowExclusiveLock |
| 落盘 | 无（临时文件除外） | 脏页经 bgwriter/checkpointer 异步刷 |
| 核心机制 | Snapshot + 可见性函数 | WAL + CLOG + checkpoint |

> MySQL 对照：Read View + undo 版本链回溯 vs Snapshot + 堆内多版本直读——判定逻辑几乎同构（MCV 的 m_ids/min/max 对应 PG 的 xip[]/xmin/xmax），差异只在"旧版本住在哪"。

---

## 附录A 完整链路复述（含常见误区校正）

```text
1. 协议/进程:  libpq 'Q' 或 P/B/E 报文 → postmaster fork 的 backend, PostgresMain 循环收包
2. 解析:       pg_parse_query(scan.l/gram.y) → RawStmt 纯语法树, 不查系统目录
3. 分析:       parse_analyze → 打开表(RowExclusiveLock) + 权限检查 + 类型推断 → Query
4. 重写:       QueryRewrite → 视图展开 / RLS 策略挂载
5. 优化:       planner(pg_statistic + 代价模型, DP/GEQO) → PlannedStmt
6. 执行:       ExecProcNode 迭代拉行 → ModifyTable → ExecUpdate
7. 写堆:       heap_update — 先 XLogInsert, 再改页: 旧元组打 xmax + t_ctid 指链,
               新元组追加进页; 非HOT再 ExecInsertIndexTuples
8. 提交:       XLogFlush fsync → CLOG 标 COMMITTED → 释放锁 + 失效消息 → 返回 OK
9. 落盘:       bgwriter/checkpointer 异步刷脏(先 XLogFlush(pd_lsn)), checkpoint 推进
```

**五个常见误区校正：**

| 误区 | 正确理解 |
|------|---------|
| "PG 的 UPDATE 就地改值" | 永远追加新版本，旧版本原地不动，t_ctid 串成版本链 |
| "PG 回滚要把页改回去" | 回滚 = CLOG 标 ABORTED，数据不恢复，死元组交 VACUUM |
| "PG 有 undo/redo/binlog 三本账" | 只有一本 WAL；多版本靠堆，复制/PITR 靠 WAL 流送与归档 |
| "PG 用 doublewrite 防断页" | 用 FPW：checkpoint 后首改页在 WAL 记整页镜像，重放时重建 |
| "提交成功 = 数据已落盘" | 提交 = WAL 已 fsync；数据页刷盘是后台异步，与提交完全解耦 |

---

## 附录B INSERT / DELETE 全链路速览

> 与 UPDATE 共用的机制（协议/编译/优化/WAL/提交/checkpoint）不赘述，只看差异点。

主线 SQL：

```sql
INSERT INTO td_company_profile (id, name) VALUES (101, 'X');
DELETE FROM td_company_profile WHERE id = 100;
```

```text
INSERT 与 UPDATE 的差异点:
  ① 定位: 不"找已有行", 而是"找插入位置"
     - 自增/递增主键 → 追加到堆的最后一页(顺序写最快)
     - 乱序主键     → FSM 找有空间的页, 找不到就扩展文件
  ② 写堆: heap_insert — 新元组 xmin=自己, 无 xmax, 页标脏
  ③ 索引: 每个索引必插(没有 HOT 概念) — ExecInsertIndexTuples
  ④ WAL: XLOG_HEAP_INSERT
  回滚: 同样只是 CLOG 标 ABORTED — 插入的元组变死元组等 VACUUM
       (对比 InnoDB: undo 记主键, 回滚按主键物理删除)

DELETE 与 UPDATE 的差异点:
  ① 定位行同 UPDATE(索引扫/顺序扫)
  ② 只打 xmax(t_ctid 不动, 无新版本) — "标记删除", 物理上行还在
  ③ 索引条目原地保留(仍指向该 TID), 回收靠 VACUUM
  ④ WAL: XLOG_HEAP_DELETE
  真正的物理移除 = VACUUM(对应 InnoDB 的 purge 线程)
  长事务卡住全局 xmin → 死元组无法回收 — 与 MySQL"长事务拖垮 purge"同构

四类语句对比总表:
| 维度   | SELECT   | INSERT            | UPDATE             | DELETE            |
|--------|----------|-------------------|--------------------|--------------------|
| 页动作 | 只读     | 追加新元组         | 追加新元组 + 旧打xmax | 只给旧元组打 xmax |
| 索引   | 读       | 全部插入           | 非HOT全部插入       | 原地保留等回收     |
| WAL    | 无       | XLOG_HEAP_INSERT   | XLOG_HEAP_UPDATE   | XLOG_HEAP_DELETE   |
| 提交   | 无事务尾 | 同一套(一次fsync)  | 同一套             | 同一套             |
| 清理   | 无       | 回滚则死元组       | 死元组(旧版本)     | 死元组(整行)       |
```

---

## 附录C 停电场景逐点分析（FPW 如何兜底）

```text
修改 → ①写 WAL buffer → ②提交时 fsync WAL → ③刷脏前 XLogFlush(pd_lsn) → ④写 8KB 页
            ↑停电点A        ↑停电点B                              ↑停电点C

停电点A(WAL 还在 buffer, 未 fsync):
  事务未提交 → 页多半还在内存未刷 → 磁盘旧数据, 完全一致 ✓

停电点B(已提交, WAL 已 fsync, 页未刷):
  磁盘旧数据 + 盘上有完整 WAL → startup 从 REDO 点重放追平 ✓
  这就是"commit 返回 ≠ 数据落盘"仍然安全的原因

停电点C(8KB 页写一半, torn page):
  页损坏 → WAL 里该页"checkpoint 后首改"的整页镜像仍在(其 LSN 在 REDO 点之后,
  段不会被回收) → startup 用镜像整页重建, 再叠加增量 → 恢复 ✓
  (PG 没有 doublewrite, FPW 就是它的等价物 — 代价是 WAL 更肥)

关键认知:
  能丢的:   内存里的脏页 / WAL buffer — 有盘上 WAL 兜底
  不能丢的: fsync 过的 WAL(提交边界) + pg_control 里的 checkpoint/REDO 位点
  整个恢复的底气 = 这两样在崩溃前已稳稳落盘
```

---

## Q22 MySQL ↔ PostgreSQL 对照总表

**问题：** 把 InnoDB 的核心机制逐一映射到 PG，面试时的"翻译表"长什么样？

**答案：**

| 维度 | MySQL (InnoDB) | PostgreSQL 15/16 |
|------|----------------|------------------|
| 架构分层 | Server 层 + InnoDB 插件引擎 | 单体，无引擎边界 |
| 并发单元 | 单进程多线程 | 多进程（postmaster fork backend） |
| 页大小 | 16KB | 8KB（BLCKSZ） |
| 表组织 | 聚簇索引组织（数据即 B+ 树） | 堆表，全部索引都是"二级"，ctid 寻址 |
| 缓冲池 | Buffer Pool，LRU（young 5/8 + old 3/8） | shared_buffers，clock-sweep |
| 断页防护 | doublewrite 两段写 | full_page_writes 整页镜像（FPW） |
| 修改方式 | 就地改页 + undo 记旧值 | 追加新元组，旧元组原地保留 |
| 版本链 | roll_ptr → undo 链 | t_ctid → 新版本（HOT 链） |
| 回滚 | undo 物理撤销（大事务回滚昂贵） | CLOG 标 ABORTED，零物理恢复 |
| redo | redo log 循环写，prepare/commit 标记 | WAL 顺序写，无内部 prepare |
| binlog | 有：复制 + PITR（ROW/STATEMENT/MIXED） | 无：物理流复制送 WAL；逻辑复制走逻辑解码；PITR = 基础备份 + 归档 WAL |
| 提交 | 内部 2PC（redo+binlog 同生同死，双1） | 单日志一次 XLogFlush（fsync+sync_commit+FPW） |
| 水位强刷 | redo 75%/90% 同步刷 → 写入毛刺 | max_wal_size 软上限 + spread checkpoint 匀速 |
| checkpoint | Master/Page Cleaner 刷脏推进位点 | checkpointer 进程：timeout 5min / 超 1GB WAL |
| 清理后台 | purge 线程（等所有快照结束） | autovacuum（等全局 xmin 地平线） |
| 间隙锁 | RR 下有 gap/next-key lock | 无间隙锁；RR=SI，SERIALIZABLE=SSI |
| 自增 | AUTO-INC 锁，回滚留空洞 | sequence/identity，同样回滚留空洞 |
| 并发更新 | 行锁等待 + 当前读 | XactLockTableWait 等事务 + EvalPlanQual |
| 统计信息 | 索引 cardinality 采样 | pg_statistic：MCV + 直方图 + 相关性 |
| 连接顺序 | 贪心 + 穷举混合 | DP（<12 表）/ GEQO 遗传算法（≥12） |

> 一图收尾（机制等效映射）：

```text
      InnoDB                          PostgreSQL
   redo log      ←──(等价)──→      WAL
   undo log      ←──(没有)──→      堆内旧版本 + CLOG ABORTED
   binlog        ←──(拆分)──→      流复制WAL(物理) + 逻辑解码(逻辑) + 归档PITR
   doublewrite   ←──(替代)──→      full_page_writes 整页镜像
   purge 线程    ←──(对应)──→      autovacuum + heap_page_prune
   内部2PC       ←──(取消)──→      单引擎单日志, 一次fsync
   Read View     ←──(对应)──→      Snapshot(xmin/xmax/xip/curcid)
```

---

## Q23 关键源码路径索引与速查卡

**问题：** 面试提到的每个函数都在哪个文件？速查卡有没有一张？

**答案：**

### 源码路径索引表

| 函数 | 源码文件 | 职责 |
|------|---------|------|
| PostmasterMain / BackendStartup | src/backend/postmaster/postmaster.c | 主进程，fork backend |
| PostgresMain | src/backend/tcop/postgres.c | backend 消息循环 |
| exec_simple_query | src/backend/tcop/postgres.c | 简单协议执行入口 |
| exec_parse_message / exec_bind_message / exec_execute_message | src/backend/tcop/postgres.c | 扩展协议三段 |
| pg_parse_query / raw_parser | src/backend/parser/parser.c | 词法语法 → RawStmt |
| scan.l / gram.y | src/backend/parser/ | 词法（flex）/ 语法（bison） |
| parse_analyze | src/backend/parser/analyze.c | 语义分析 → Query |
| addRangeTableEntryForRelation | src/backend/parser/parse_relation.c | 开表 / 锁表 / 查权限 |
| QueryRewrite / pg_rewrite_query | src/backend/rewrite/rewriteHandler.c | 视图展开、RLS |
| planner / standard_planner | src/backend/optimizer/plan/planner.c | 优化器入口 |
| make_one_rel | src/backend/optimizer/path/allpaths.c | 单关系层路径生成 |
| standard_join_search | src/backend/optimizer/plan/planmain.c | DP 连接搜索 |
| geqo | src/backend/optimizer/geqo/geqo_main.c | 遗传算法连接搜索 |
| cost_seqscan / cost_index | src/backend/optimizer/path/costsize.c | 代价估算 |
| ExecutorStart / ExecutorRun / ExecutorFinish / ExecutorEnd | src/backend/executor/execMain.c | 执行器生命周期 |
| ExecInitNode / ExecProcNode / ExecEndNode | src/backend/executor/execProcnode.c | Volcano 节点驱动 |
| ExecModifyTable / ExecUpdate / ExecInsert | src/backend/executor/nodeModifyTable.c | DML 分发 |
| heap_update / heap_insert | src/backend/access/heap/heapam.c | MVCC 写堆 |
| EvalPlanQual | src/backend/executor/execMain.c | 并发更新重评估 |
| ExecInsertIndexTuples | src/backend/executor/execIndexing.c | 索引条目插入 |
| heap_page_prune | src/backend/access/heap/pruneheap.c | 页内 HOT 修剪 |
| heap_toast_insert_or_update | src/backend/access/common/toast_helper.c | TOAST 入口 |
| HeapTupleSatisfiesMVCC / HeapTupleSatisfiesUpdate | src/backend/access/heap/heapam_visibility.c | 可见性判定 |
| GetTransactionSnapshot | src/backend/utils/time/snapmgr.c | 快照管理 |
| ReadBufferExtended / BufferAlloc / FlushBuffer | src/backend/storage/buffer/bufmgr.c | 缓冲读 / 刷 |
| StrategyGetBuffer | src/backend/storage/buffer/freelist.c | clock-sweep 淘汰 |
| XLogInsert / XLogFlush / CreateCheckPoint / StartupXLOG | src/backend/access/transam/xlog.c | WAL 核心 / 检查点 / 恢复 |
| XLogRecordAssemble | src/backend/access/transam/xloginsert.c | WAL 记录组装（FPW） |
| CommitTransaction / AbortTransaction / RecordTransactionCommit | src/backend/access/transam/xact.c | 事务提交 / 回滚 |
| TransactionIdSetTreeStatus | src/backend/access/transam/clog.c | CLOG 状态写入 |
| ProcArrayEndTransaction | src/backend/storage/ipc/procarray.c | 进程数组 / xmin 推进 |
| LockReleaseAll | src/backend/storage/lmgr/lock.c | 锁批量释放 |
| ProcessInvalidationMessages | src/backend/utils/cache/inval.c | 失效消息 |
| BackgroundWriterMain | src/backend/postmaster/bgwriter.c | bgwriter 主循环 |
| CheckpointerMain | src/backend/postmaster/checkpointer.c | checkpointer 主循环 |
| StartupProcessMain | src/backend/postmaster/startup.c | 恢复进程入口 |
| vacuum | src/backend/commands/vacuum.c | 死元组回收 |

### 速查卡

```text
问: UPDATE 全链路七阶段?          → 协议/进程 → 解析 → 分析 → 重写 → 优化 → 执行
                                    (ExecProcNode→ExecUpdate) → heap_update 追加新版本
                                    → XLogInsert → XLogFlush 提交 → 后台刷脏
问: PG 怎么"改"一行?              → 不改旧值: 旧元组打 xmax + t_ctid 指向新元组,
                                    新元组(xmin=自己)追加进页 — MVCC 版本链
问: 回滚的代价?                   → CLOG 标 ABORTED 即可, 不碰数据页; 残留死元组
                                    对所有快照不可见, 交给 VACUUM — 零物理恢复
问: 并发改同一行?                 → 等对方事务(XactLockTableWait); RC 下 EvalPlanQual
                                    拿最新版本重验 WHERE; RR/SSI 直接报序列化冲突
问: 什么时候不碰索引?             → HOT: 改的列都不在索引里 + 新版本同页
                                    → 免 ExecInsertIndexTuples; fillfactor 留空间
问: 大字段存哪?                   → TOAST: 压缩(pglz/lz4) → 行外 pg_toast 表分块~2KB
问: 缓冲怎么淘汰?                 → shared_buffers(128MB默认) clock-sweep(usage_count
                                    0~5) + OS cache 两级; pin + LWLock 保护页
问: WAL 记什么?                   → 物理修改(rmgr: heap/btree/xact...); checkpoint 后
                                    首改页记整页镜像(FPW) — 防断页, 替代 doublewrite
问: 提交等什么?                   → 只等一次 XLogFlush: WAL fsync 落盘; 数据页落盘
                                    与提交完全解耦; PG双1 = fsync+synchronous_commit+FPW
问: synchronous_commit=off 丢什么? → 最多丢最近亚秒级WAL(已提交事务消失), 不会损坏
问: 提交后系统做什么?             → CLOG 标 COMMITTED → ProcArray 摘除 → 释放锁
                                    → 发 catcache/relcache 失效消息 → 别的连接自动感知DDL
问: 脏页谁刷?                     → bgwriter 提前清洁(200ms轮询) + checkpointer 定期
                                    (5min/超1GB WAL, completion_target=0.9 匀速摊平)
问: 刷页前的铁律?                 → 先 XLogFlush(页头 pd_lsn) 再写页 — WAL 先行,
                                    否则掉电后"盘上新页+盘上没日志"无法对账
问: 崩溃恢复从哪开始?             → pg_control 里 checkpoint 的 REDO LSN, startup
                                    进程单向重放; 未提交事务无需回滚(天然不可见)
问: SELECT 为什么不写日志?        → 只读不改页; 靠 Snapshot + HeapTupleSatisfiesMVCC
                                    在堆内多版本里选中对自己可见的那一行
问: 与 MySQL 最要紧的三个差异?    → ①无undo(版本在堆里, 回滚=标记) ②单日志无内部2PC
                                    ③FPW替代doublewrite; 附加: 多进程/堆表/clock-sweep
```

### 一句话总纲

> **PostgreSQL 全链路的纪律同样两条：先日志后数据（WAL + pd_lsn 铁律）；提交的边界是 WAL 落盘的边界，不是数据页落盘的边界。它与 MySQL 最大的分岔在于"改"的定义——InnoDB 就地改页、undo 记旧值；PG 永远追加新版本、旧版本原地不动，于是回滚退化为在 CLOG 上打一个 2bit 标记，崩溃恢复退化为单向重放一本 WAL，无需对账、无需 undo。代价则是堆膨胀与 VACUUM——PG 的永恒主题。**
