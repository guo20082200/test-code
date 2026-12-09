# PostgreSQL 存储引擎面试题（含答案）

> 与 MySQL 对照阅读：InnoDB 全景见《02-mysql存储引擎.md》。本文以 PG 15/16 为准。

## 目录

1. Q1. 为什么 PG 没有可插拔存储引擎
2. Q2. 页与行的物理结构
3. Q3. 表文件布局与 fork
4. Q4. UPDATE 全链路
5. Q5. MVCC 可见性判断与快照
6. Q6. HOT update 与 fillfactor
7. Q7. TOAST：大字段的行外存储
8. Q8. DELETE 后空间为什么不缩
9. Q9. XID 回卷与冻结
10. Q10. 表种类与系统目录
11. Q11. SELECT 全链路
12. Q12. INSERT 全链路
13. Q13. ALTER TABLE：什么时候重写整张表

## 问题索引

| 编号 | 问题 | 关键词 |
|---|---|---|
| [Q1](#q1-为什么-pg-没有可插拔存储引擎) | 为什么 PG 只有 heap 一种引擎？PG12 的 table access method 和 FDW 算"多引擎"吗？ | 一种引擎走天下、TableAmRoutine、列存扩展 |
| [Q2](#q2-页与行的物理结构) | 8KB 页内部怎么布局？行头里藏了哪些 MVCC 字段？ | PageHeaderData、ItemId、HeapTupleHeader |
| [Q3](#q3-表文件布局与-fork) | 表数据存在哪？FSM/VM 两个伴生文件是干嘛的？ | base/dboid/relfilenode、1GB 分段、fork |
| [Q4](#q4-update-全链路) | 一条 UPDATE 在 PG 内部的完整路径（追加新版本/WAL/刷盘）？ | 原地改头、无 undo、clock-sweep |
| [Q5](#q5-mvcc-可见性判断与快照) | PG 怎么判断一行版本对我可见？RC/RR 的快照时机？ | xmin/xmax、快照四问、并发更新报错 |
| [Q6](#q6-hot-update-与-fillfactor) | HOT update 是什么？为什么 PG 更新索引列代价极高？ | HOT 链、索引零写、fillfactor |
| [Q7](#q7-toast大字段的行外存储) | 大字段存哪了？pglz/lz4 怎么选？什么时候 TOAST 失效？ | pg_toast、2KB 阈值、四种策略 |
| [Q8](#q8-delete-后空间为什么不缩) | DELETE 后磁盘为什么不缩？VACUUM/FULL/pg_repack 怎么选？ | 死元组、膨胀、在线重建 |
| [Q9](#q9-xid-回卷与冻结) | XID 用完会怎样？relfrozenxid 和冻结是什么？ | 32 位回卷、只读保护、age 监控 |
| [Q10](#q10-表种类与系统目录) | 临时表/UNLOGGED 表/分区表怎么选？系统目录和模板库是什么？ | ON COMMIT、UNLOGGED、template0、OID |
| [Q11](#q11-select-全链路) | 一条 SELECT 怎么从索引找到堆里的行？Index Only Scan 为什么还回表？ | TID 回表、High Key、VM、Heap Fetches |
| [Q12](#q12-insert-全链路) | 一条 INSERT 怎么找页、插索引？ON CONFLICT 的推测插入是什么？ | FSM 找页、heap_insert、speculative insert |
| [Q13](#q13-alter-table什么时候重写整张表) | 加字段为什么有时秒级、有时锁表半小时？改列类型为什么必重写？ | attmissingval、PG11 快速默认值、NOT VALID |

## 考点导览（追问链 → 题目）

1. 引擎架构追问链：MySQL 为什么能多引擎（ENGINE= 切换、InnoDB/MyISAM 分工）而 PG 不能 → Q1；PG12+ 的 table access method 接口（pg_am、CREATE TABLE ... USING、default_table_access_method）是"门缝不是开放市场" → Q1；FDW（postgres_fdw/parquet_s3）与列存扩展（Hydra/Citus columnar、OrioleDB）的现实格局 → Q1。
2. 页结构追问链：8KB = PageHeaderData 24B + ItemId 数组（自上而下）+ 元组区（自下而上），中间是空闲洞 → Q2；ItemId 间接层为什么是"页内搬行不动索引"的关键 → Q2；HeapTupleHeader 23B 的 xmin/xmax/cmin/cmax/ctid/infomask 与 InnoDB 三个隐藏列（DB_TRX_ID/DB_ROLL_PTR/DB_ROW_ID）对照 → Q2 + Q5。
3. 文件布局追问链：base/<数据库OID>/<relfilenode>，超过 1GB 切 relfilenode.1/.2 分段 → Q3；fork 四件套 main/_fsm/_vm/_init，FSM 管"插到哪页"、VM 管"index-only scan 能不能跳过堆" → Q3；任何写清掉 all-visible 位 → 频繁更新的表 index-only scan 退化的因果链 → Q3 + Q6。
4. UPDATE 写路径追问链：PG 不做原地覆盖——旧版本只把 xmax 改成本事务、新版本整行追加 → Q4；没有 undo log，回滚 = CLOG 标 ABORTED（O(1)），代价是死元组留给 VACUUM → Q4；buffer 命中/穿透、clock-sweep 替代 LRU、bgwriter/checkpointer 分工 → Q4。
5. MVCC 追问链：可见性快照四问（xmin 提交了吗 → xmax 介入了吗）+ CLOG 查询结果写回 hint bits → Q5；RC 每语句一张快照、RR 事务首条一张——与 MySQL 时机相同，但 PG 的 RR 是快照隔离，写写冲突直接报错 → Q5；长事务钉住死元组清理 → Q8。
6. HOT 追问链：HOT 两条件（不改任何索引列 + 新版本放得进同一页）→ Q6；HOT 时索引零新增条目、查询沿 t_ctid 页内跳链 → Q6；非 HOT 时 UPDATE = 1 + N 次写（N=索引数），PG 更新成本对索引数极度敏感 → Q6；fillfactor 降档（70~90）买 HOT 空间 → Q6。
7. TOAST 追问链：行超 ~2KB 先压缩（pglz / PG14+ lz4）再行外分片进 pg_toast.pg_toast_<oid> → Q7；四种策略 PLAIN/EXTENDED/EXTERNAL/MAIN 与 default_toast_compression → Q7；btree 索引条目 ~2704B 上限、detoast 读取税 → Q7。
8. 膨胀追问链：DELETE 只置 xmax 不移动物理数据，空间进 FSM 不还 OS（真空只在表尾全空页 truncate）→ Q8；VACUUM 复用空间 / VACUUM FULL 独占锁重写 / pg_repack 在线重建的选型 → Q8；autovacuum 触发式（50 + 0.2×reltuples）与 insert-only 表的 PG13 补丁 → Q8。
9. XID 追问链：32 位 XID 模 2^31 比较，冻结（frozen）= "无限老永远可见" → Q9；relfrozenxid 是表的冻结水位，age 超过 autovacuum_freeze_max_age（2 亿）强制反回卷 vacuum → Q9；剩余 ~1000 万告警、~300 万拒绝分配 XID（库只读）的红线 → Q9。
10. 表种类追问链：临时表三档 ON COMMIT、会话私有不写 WAL → Q10；UNLOGGED 表 = 不写 WAL + 崩溃截断 + 不复制，是"MyISAM 式危险场景"的 PG 解法 → Q10；分区表 PARTITION BY + 裁剪；系统目录即表（pg_class/pg_attribute 可直接 SQL 查询，对比 InnoDB 不可查的数据字典）+ template0/1 + OID 保留区 16384 → Q10。
11. 读写链路与 DDL 追问链：**堆表的读为什么比 InnoDB 多一跳**（索引叶子只有 TID，必须回堆）→ Q11；VM 与 Heap Fetches 决定 Index Only Scan 真不真「只索引」→ Q11；INSERT 靠 FSM 找页、唯一索引靠推测插入（speculative insertion）保证并发正确 → Q12；**PG11+ 加字段带默认值不重写表（attmissingval），而改列类型必重写** → Q13；DDL 在 PG 里可回滚但锁是 AccessExclusive，所以必须 NOT VALID + VALIDATE 拆两步 → Q13。

---

## Q1. 为什么 PG 没有可插拔存储引擎

**问题：** MySQL 有 InnoDB/MyISAM/Memory 多引擎（`ENGINE=` 切换），PostgreSQL 为什么只有 heap 一种引擎？PG12 的 table access method、FDW、列存扩展算"多引擎"吗？

**答案：**

**第一问：为什么一种引擎走天下**

1. **MVCC 焊死在堆里**：PG 的多版本直接存在堆页内（旧版本不外移到 undo），提交状态在 CLOG 位图里，可见性判断靠行头 xmin/xmax + 快照。事务、回滚、崩溃恢复、VACUUM 全部建立在"堆 + 行级多版本"这套语义上——想插拔引擎，等于把这套机制全部接口化，收益配不上接口化成本。
2. **上层能力依赖 heap 语义**：索引寻址用 ctid（堆内物理地址）、分区/继承、VACUUM、逻辑解码的 old/new 镜像，都假设底下是 PG 自己的堆。
3. **对比 MySQL 为什么能多引擎**：MySQL 把"事务语义"（undo/redo）下沉到引擎内部（InnoDB 私有），Server 层只要求引擎实现 handler 接口；再配一套跨引擎的 binlog 管复制。PG 没有这层"引擎无关的事务垫片"，自然也无需第二个引擎。

一句话：MySQL 的架构是"薄 Server + 厚引擎"，PG 的架构是"引擎即内核"——PG 没有"选错引擎"的问题，也没有"为场景换引擎"的自由。

**第二问：PG12 的 table access method 接口**

PG12 引入了表访问方法（table access method）抽象——注意这是"给扩展留的门缝"，不是开放市场：

```text
pg_am 系统目录: SELECT oid, amname, amtype FROM pg_am;   -- amtype 't' = 表访问方法
SQL 接口:
  CREATE TABLE t (...) USING heap;            -- 指定访问方法
  SET default_table_access_method = heap;     -- 默认值就是 heap
  CREATE ACCESS METHOD myam TYPE TABLE HANDLER myam_handler;  -- 注册新方法

核心结构: TableAmRoutine(一大张函数指针表)
  tuple_insert / tuple_delete / tuple_update
  scan_begin / scan_getnextslot / scan_bitmap_next_block ...
  → 实现这张表 = 实现一种"表引擎"
```

现实落地（面试加分认知）：

| 扩展 | 形态 | 定位 |
|---|---|---|
| Hydra columnar / Citus columnar | table AM | 列存（分析型查询压缩比高，但只能追加、无事务更新） |
| OrioleDB | table AM | B+ 树组织 + undo 语义，想解决 heap 膨胀与写放大 |
| postgres_fdw / file_fdw / mysql_fdw / parquet_s3 | FDW | SQL/MED 外部表：不是引擎，是"数据源适配器"（parquet_s3 直接查对象存储上的 Parquet） |

**面试收束：** "PG 一种引擎走天下"的底气 = 事务/MVCC 语义与 heap 深度耦合，多引擎的接口化成本大于收益；PG12 的 table access method（`CREATE TABLE ... USING`、`default_table_access_method`、TableAmRoutine）只是给列存/OrioleDB 这类扩展留的门缝，生产格局仍是 heap 绝对主力 + FDW 接外部数据源。面试答"PG 没有多引擎，但有 table AM 和 FDW 两条扩展通道"即为完整答案。

---

## Q2. 页与行的物理结构

**问题：** 一个 8KB 数据页内部怎么布局？一行数据头上藏了哪些字段？

**答案：**

**一、8KB 页 = 24B 页头 + 行指针数组 + 元组区，从两头向中间生长**

```text
8192B (BLCKSZ, 一切磁盘 IO 的锚点)
┌───────────────────────────────────────────┐ 偏移 0
│ PageHeaderData (24B)                      │
│  pd_lsn(8)      最近修改本页的 WAL 记录终点 │
│  pd_checksum(2) 页校验和                   │
│  pd_flags(2)    标志位                     │
│  pd_lower(2)    行指针数组的尾部(下界)      │
│  pd_upper(2)    空闲空间的上界              │
│  pd_special(2)  special 区起点(heap=页尾)  │
│  pd_pagesize_version(2) 大小|布局版本(4)   │
│  pd_prune_xid(4) 最老可 prune 的事务        │
├───────────────────────────────────────────┤ 24
│ ItemId 数组(行指针, 每个 4B)  → pd_lower ↓ │
│   lp_off(15bit)|lp_flags(2bit)|lp_len(15bit)│
├───────────────────────────────────────────┤ pd_lower
│              空闲空间(洞)                  │
├───────────────────────────────────────────┤ pd_upper
│ 元组数据区                     ← pd_upper ↑│  从页尾向页头生长
│  [HeapTupleHeader 23B+ | 列数据]           │
├───────────────────────────────────────────┤ pd_special
│ special 空间(heap 表不用, 索引页用)         │ 8192
└───────────────────────────────────────────┘
```

对比 InnoDB 16KB 页：PG 页只有 InnoDB 一半大——页越小，写一个页的代价越低，对"追加新版本"的 MVCC 更友好，但同样数据需要更多页、索引层级略深。

**二、ItemId 间接层：行寻址的枢纽**

行地址 TID = (页号, ItemId 下标)，如 `(0,5)`。索引条目、版本链存的都是 TID，而页内搬动/清理一行只需改 ItemId 的 lp_off——**外部引用全部不用动**。这是 PG 能在页内 prune（修剪）行而索引不自乱的前提。

**三、HeapTupleHeader：每行版本 23 字节（对齐后 24B）的行头**

| 字段 | 大小 | 含义 |
|---|---|---|
| t_xmin | 4B | 插入这行版本的事务 XID |
| t_xmax | 4B | 删除/更新该版本的事务 XID（0 = 仍有效） |
| t_cid / t_xvac | 4B | 同事务内的命令号 cmin/cmax（区分本事务先后语句） |
| t_ctid | 6B | 自身 TID；被更新后指向新版本（版本链的"next"） |
| t_infomask2 | 2B | 列数 + HEAP_HOT_UPDATED 等标志 |
| t_infomask | 2B | xmin/xmax 的提交状态提示位（hint bits）、有 NULL 位图等 |
| t_bits | 1B | NULL 位图（存在可空列时） |

```text
与 InnoDB 隐藏列对照:
  DB_TRX_ID(6B)   ↔ t_xmin/t_xmax(4B+4B, 插入与删除分开记)
  DB_ROLL_PTR(7B) ↔ 没有! 版本链靠 t_ctid 在堆内串联(旧版本不搬去 undo)
  DB_ROW_ID(6B)   ↔ 不需要(堆表无主键也行, 行地址就是 ctid)
hint bits: 查 CLOG 确认 xmin/xmax 状态后写回行头的"缓存位", 免得反复查 CLOG;
  它是缓存不是事实, 崩溃丢了无所谓; 写 hint bit 本身也可能触发 WAL 全页镜像
```

**面试收束：** 8KB 页 = PageHeaderData 24B（含 pd_lsn 这个"WAL 先行"的锚点）+ ItemId 数组自上而下 + 元组自下而上，中间是空闲洞；每行版本自带 23B 行头，xmin/xmax/cmin/cmax/ctid/infomask 六件套就是 PG 的行内 MVCC 状态机——与 InnoDB"隐藏列 + undo 版本链"的对照是必考延伸题。

---

## Q3. 表文件布局与 fork

**问题：** 表数据在磁盘上怎么组织？`_fsm`、`_vm` 这些伴生文件是干嘛的？

**答案：**

**一、目录树：base/<数据库OID>/<relfilenode>**

```text
$PGDATA
├── PG_VERSION / postgresql.conf / pg_hba.conf
├── base/              每库一个子目录, 目录名 = 数据库 OID
│   └── 16384/         表文件: <relfilenode>, <relfilenode>.1, <relfilenode>.2 ...
├── global/            集群级共享目录(pg_control, pg_database 等共享表)
├── pg_wal/            WAL 段(默认 16MB/段, 见《03-PostgreSQL的日志体系》)
├── pg_xact/           CLOG 事务提交位图
├── pg_multixact/ pg_subtrans/ pg_commit_ts/   配套小日志(→03篇Q6)
├── pg_replslot/       复制槽
└── ...

查路径三连(实战):
  SELECT pg_relation_filepath('t');        -- base/16384/16384
  SELECT pg_relation_size('t','main');     -- main fork 字节数
  SELECT pg_relation_size('t','fsm'), pg_relation_size('t','vm');
  SELECT pg_filenode_relation(16384, 16384);  -- 文件号反查表名
```

- 每个关系（表/索引/TOAST 表）一个 relfilenode，记录在 `pg_class.relfilenode`；TRUNCATE 会换新 relfilenode（见 Q8）。
- **1GB 分段**：单文件超 1GB（131072 块 × 8KB）切分为 `.1`、`.2`……这是为了兼容文件系统对 2GB 内文件的传统限制，对上层透明。
- 备份 = 拷贝整个 $PGDATA（配合 backup label，见 03 篇 Q8）。

**二、fork 四件套**

```text
main   无后缀           行数据/索引数据本体
_fsm   relfilenode_fsm  空闲空间映射(Free Space Map)
_vm    relfilenode_vm   可见性映射(Visibility Map)
_init  relfilenode_init 初始化页模板(用于 UNLOGGED 表崩溃后的快速重置)
```

**1. FSM（空闲空间映射）——"下一行插到哪页"**

堆是乱序的，INSERT 找"有足够空隙的页"不能全表扫页头，FSM 把每个页的可用空间组织成一棵二叉树（上层节点存子树最大可用空间），自顶向下 O(log N) 定位候选页；页内空间变化后增量更新。要点：FSM 的更新不严格 WAL 日志（崩了可以从头重建），所以它是"可重算的账本"而不是事实数据。FSM 记账不准时（页有空隙但 FSM 没记上）表会白白膨胀——诊断入口：`pgstattuple` 的 `free_percent`。

**2. VM（可见性映射）——"这一页还用回堆吗"**

每页只有 2 个 bit：**all-visible（页内所有行对所有事务可见）**、**all-frozen（全部已冻结，见 Q9）**。

```text
VM 的两大消费方:
① Index-Only Scan: 索引里拿到 TID → 查 VM
     all-visible = 1 → 跳过堆访问, 纯索引出结果(覆盖扫描的 PG 实现)
     all-visible = 0 → 必须回堆取行 + 做可见性判断
② VACUUM: all-frozen = 1 的页直接跳过, 不用反复冻结扫描

关键因果链(必考): 任何插入/更新都会清掉该页的 all-visible
  → 频繁写的表 VM 常年全 0 → index-only scan 退化为"索引+回堆"
  → 只有 autovacuum 重新扫过并确认后才会置回 1
  → EXPLAIN (ANALYZE, BUFFERS) 里的 "Heap Fetches" 就是退化程度的直接观测
```

**面试收束：** 表文件 = base/<库OID>/<relfilenode>，1GB 自动分段；fork 四件套中 main 是本体，FSM 回答"往哪页插"（可重建的空闲账本），VM 回答"能不能跳过堆"（index-only scan 与 VACUUM 的加速器）——"频繁更新清 all-visible → index-only scan 退化 → 等 autovacuum 置回"这条因果链是高频追问。

---

## Q4. UPDATE 全链路

**问题：** 一条 UPDATE 在 PG 内部的完整路径是什么？与 InnoDB 的"undo + 原地更新"路径本质差异在哪？

**答案：**

以 `UPDATE td_company SET name = 'X' WHERE id = 100;` 为主线。

**全链路数据流（先看图再拆）：**

```text
UPDATE 语句进入
  │
  ▼
┌─ 内存 ─────────────────────────────────────────────
│ ① 定位版本: 优化器选 Index Scan(B-tree 找 id=100 的 ctid)
│      / Seq Scan → buffer 命中?
│      shared_buffers 命中 → 直接用; 未命中 → 从 OS page cache/磁盘读入
│      (buffer 管理用 clock-sweep 近似 LRU, 不是 InnoDB 的分区 LRU)
│ ② 可见性检查: 行头 xmin/xmax + 快照判断(→ Q5), 通过才可更新
└───────────────┬────────────────────────────────────
                ▼
③ heap_update —— 核心动作: 追加新版本, 不做原地覆盖!
│    旧版本: 原地只改行头 xmax = 本事务 XID (数据一字节不动)
│            t_ctid → 指向新版本位置(版本链)
│    新版本: 复制整行 + 改 name, 追加到本页空闲处(或别的页)
│            行头 xmin = 本事务 XID
│    二级索引: 非 HOT(改了索引列/跨页) → 每个索引都插入新条目 → 新 ctid
│ ④ WAL: rmgr=Heap 的 XLOG_HEAP_UPDATE 记录(含新版本整行镜像)追加到 WAL
│    + 对涉及的每个页, 若是 checkpoint 后首改 → 整页镜像 FPW(→03篇Q1)
│ ⑤ 提交: WAL 刷盘(synchronous_commit) → CLOG 把本 XID 置为 COMMITTED
▼
⑥ 后台收尾: 死元组(旧版本)留给 autovacuum 清理(→ Q8)
   脏 buffer: bgwriter 平滑提前刷 / checkpointer 批量刷(pd_lsn 闸门, →03篇Q2)
```

**逐环节要点（与 InnoDB 逐项对撞）：**

1. **没有 undo log**：旧版本本身就是"undo"——它原封不动留在堆里，新版本读它可见性即可。因此：
   - **回滚 O(1)**：ROLLBACK 不需要反向应用任何操作，只要 CLOG 把 XID 标成 ABORTED，该事务写的所有新版本自动"永久不可见"，堆内垃圾等 VACUUM 收。InnoDB 回滚要沿 undo 反向重放，大事务回滚分钟级；PG 几乎瞬间。
   - **代价是写放大与膨胀**：UPDATE 即使改 1 列也要复制整行；死元组占着空间直到 vacuum。InnoDB 用 undo 外置旧版本，主表原地更新。
2. **二级索引全量追加**（非 HOT 时）：PG 的所有索引都是"二级索引"（叶子存 ctid 不存行），行换了版本就必须插新条目指向新 ctid——10 个索引 = 一次 UPDATE 最多 10 次索引写。缓解手段就是 Q6 的 HOT。
3. **提交的关键动作是 CLOG 置位**：对应 InnoDB "redo 置 commit 标记"。WAL 先刷盘，CLOG 位再落 pg_xact（CLOG 的修改与截断也受 WAL 保护）。
4. **buffer 层差异**：PG 用 clock-sweep（引用计数近似 LRU），shared_buffers 默认 128MB 偏小（生产常给物理内存 25% 左右，注意与 OS page cache 的双层缓存问题）；脏页由 bgwriter 平滑刷出 + checkpointer 批量落盘，刷页前过 pd_lsn 闸门保证 WAL 先行。

**面试收束：** PG 的 UPDATE = 定位版本 → 可见性检查 → **旧版本原地改 xmax + 新版本整行追加**（t_ctid 串链）→ 每个二级索引追加新条目（HOT 可豁免）→ WAL 顺序落盘 → CLOG 置提交位。与 InnoDB 的分水岭一句话：**InnoDB 是"原地更新 + undo 外置版本 + purge 清 undo"，PG 是"原地留旧版 + 就地建新版 + vacuum 清死元组"——前者回滚贵、更新轻，后者回滚免费、更新重，一切代价都从这一个设计分歧里长出来。**

---

## Q5. MVCC 可见性判断与快照

**问题：** PG 怎么判断一行版本对当前事务可见？Read Committed 和 Repeatable Read 的快照时机有什么区别？

**答案：**

**一、快照三要素**

事务拍快照（SnapshotData）那一刻记录：

- `xmin`：当时所有**活跃（已开始未结束）**事务的最小 XID（低水位）
- `xmax`：下一个将被分配的 XID（"未来"边界）
- `xip[]`：活跃事务 XID 列表

这与 MySQL Read View 四要素同构，只是 PG 的版本藏在堆里而不是 undo 里。

**二、可见性判断：对每行版本的 t_xmin/t_xmax 问"快照四问"**

```text
① xmin 是我自己吗?
   是 → 再比 cmin/cmax 与当前命令号: 我本事务更早语句插入的 → 可见
② xmin 提交了吗? (查 CLOG; 查到后把结果写回 hint bits 缓存)
   进行中(xip 里) → 不可见(还在路上)
   回滚了        → 不可见(从未存在)
   已提交        → 继续
③ xmax = 0 (没人删/更新过这版) → 可见(它就是最新有效版本)
④ xmax 介入了, 它什么状态?
   回滚/进行中            → 旧版本仍有效 → 可见
   已提交(且非本人加锁)    → 不可见 → 沿 t_ctid 跳到新版本重走四问
```

一句话：**"插入它的事务在我拍快照时已提交吗？删除/更新它的事务呢？"** 两问都过关，这个版本才是我的。

**三、隔离级别：算法相同，拍快照时机不同——但 PG 多一层报错**

```text
Read Committed(默认): 每条语句重新拍一张快照 → 别人提交, 下一条语句立即可见
Repeatable Read:      事务第一条快照读语句拍一张, 全程复用 → 可重复读
Serializable:         SSI(可串行化快照隔离), 谓词锁 + 冲突检测
```

关键差异（PG vs MySQL 必考点）：**PG 的 RR 是快照隔离（Snapshot Isolation）**——MySQL RR 里并发更新同一行会排队等锁；PG RR 里若本事务读过的行已被其他事务提交修改，本事务再更新它时直接报错：

```text
ERROR: could not serialize access due to concurrent update
(应用必须捕获重试 —— 这是 PG 事务模型给应用层的显式契约)
```

推论：autocommit 单语句下 PG 的 RC 与 RR 同样等价（只有一条语句，一张快照）。

**四、快照读 vs 当前读（FOR UPDATE）**

普通 SELECT 走快照读（无锁，沿 t_ctid 版本链回溯）；`SELECT ... FOR UPDATE/NO KEY UPDATE/FOR SHARE` 与 UPDATE/DELETE 是当前读——锁定**最新已提交版本**（必要时等待对方事务结束再评估可见性），否则 `SET x = x + 1` 会丢更新。语义与 MySQL 一致，实现不同（PG 的行锁记录在行头 xmax 上，多事务共享锁用 multixact，见 03 篇 Q6）。

**五、长事务的代价**

长事务持有老快照 → 它的 xmin 钉住全库清理水位（xmin horizon）→ 死元组清不掉（Q8 膨胀）+ XID 冻结推进不了（Q9 回卷风险）。监控：`pg_stat_activity` 的 `xact_start`/`backend_xmin`，重点抓 `state='idle in transaction'` 的会话（对应 MySQL "忘记 COMMIT"长事务，根源相同）。

**面试收束：** 可见性 = 快照四问（xmin 自己吗/提交了吗 → xmax 有介入吗/它提交了吗），查 CLOG 后写 hint bits 缓存，不可见沿 t_ctid 回溯——算法与 MySQL Read View 同构；**RC 每语句一张快照、RR 事务首条一张**的时机也与 MySQL 相同；差异在 PG 的 RR 是快照隔离，撞上并发更新直接报"could not serialize access"，应用要显式重试；长事务钉住死元组与 XID 水位，是 PG 侧"第一杀手"的同名事故。

---

## Q6. HOT update 与 fillfactor

**问题：** HOT（Heap-Only Tuple）update 是什么？为什么 PG 更新索引列代价极高？fillfactor 怎么用？

**答案：**

**一、问题的根源：PG 没有聚簇索引，所有索引都指向行地址**

InnoDB 二级索引叶子存主键，更新非索引列时二级索引纹丝不动；PG 任何索引叶子都存 ctid（行物理地址），**行换了版本，所有索引条目就全部作废**，必须逐个插入新条目。10 个索引的表非 HOT 更新一行 = 1 次堆写 + 10 次索引写 + 相应 WAL——这是"PG 对更新敏感"传闻的引擎层真相。

**二、HOT 的两个条件**

```text
① 本次 UPDATE 没有修改任何索引列(含表达式索引/部分索引涉及列)
② 新版本能放进同一页(页内还有空闲空间)

HOT 发生时:
  旧版本: t_ctid → 新版本 TID, 行头打 HEAP_HOT_UPDATED 标志
  所有索引: 一个条目都不加(旧条目仍指向旧版本, 查询沿链跳到新版)
  空间回收: 页内 prune(修剪)即可完成, pd_prune_xid 记录"本页可修剪",
            后续扫描/vacuum 顺手清掉链中间的垃圾 —— 清理局限在页内, 代价极低
```

不满足条件（改了索引列 / 本页放不下跨页）：退化为普通更新，全索引追加条目 + 全局 vacuum 追踪。

**三、观测与调优**

```sql
-- HOT 比例: 高更新表的黄金指标(经验: >70% 才算健康)
SELECT relname, n_tup_upd, n_tup_hot_upd,
       round(100.0*n_tup_hot_upd/nullif(n_tup_upd,0),1) AS hot_pct
FROM pg_stat_user_tables ORDER BY hot_pct;

-- fillfactor: 页填充因子, heap 默认 100
ALTER TABLE td_company SET (fillfactor = 80);  -- 留 20% 空间给 HOT
-- 注意: 只对之后新写的页生效; 改造存量页需重写表(VACUUM FULL/pg_repack, →Q8)
-- 高更新表经验: fillfactor 70~90, 用 10%~30% 空间换 HOT 命中率 + 索引零膨胀
```

另两条正交手段：把更新频繁的大字段挪出索引（配合 Q7 TOAST 的 EXTERNAL 策略降低行宽）、高频更新的列考虑单独拆表。

**面试收束：** HOT = "堆内自足的更新"：不改索引列 + 同页放得下 → 索引零新增、清理页内闭环；否则每索引追加条目，PG 的更新成本对索引数量与行宽度极度敏感。调优三板斧：`n_tup_hot_upd/n_tup_upd` 比值监控、fillfactor 降档买空间、瘦身更新列——面试落点是"HOT 让 PG 也享受到了 InnoDB 二级索引'不更新'的红利，但要用空间和表设计去挣"。

---

## Q7. TOAST：大字段的行外存储

**问题：** 一行里的巨大 TEXT 字段存哪了？pglz 和 lz4 怎么选？TOAST 什么时候不生效？

**答案：**

**一、TOAST 决策链（The Oversized-Attribute Storage Technique）**

```text
行组装后超过阈值(~2KB, toast_tuple_target 默认 2000B):
  ① 可压缩列先压缩: pglz(默认) / lz4(PG14+, ALTER COLUMN SET COMPRESSION lz4)
  ② 仍放不进一页 → 行外: 把大值切成 ~2KB 的 chunk
     存入伴生表 pg_toast.pg_toast_<toast表的OID>
     (chunk_id + chunk_seq + chunk_data, 唯一索引(chunk_id, chunk_seq))
  ③ 行内只留一个 18B 的行外指针(指向 toast 表的 chunk 序列)
读取时 detoast: 按指针去 toast 表拼回原值 —— 读大字段多付一次索引+堆读
```

四种列策略（`ALTER TABLE t ALTER COLUMN c SET STORAGE ...`）：

| 策略 | 压缩 | 行外 | 说明 |
|---|---|---|---|
| PLAIN | ✗ | ✗ | 定长小类型（int/timestamp 等）默认 |
| EXTENDED（默认） | ✓ | ✓ | 先压后行外，常规大字段 |
| EXTERNAL | ✗ | ✓ | 不压缩；支持子串/切片读取（只取前 N 字节不必拼全值） |
| MAIN | ✓(优先) | ✓(最后手段) | 想方设法留在行内 |

**二、压缩算法选型**

| | pglz | lz4（PG14+） |
|---|---|---|
| 压缩率 | 略高 | 略低 |
| 解压速度 | 慢 | 快 2~4 倍 |
| 开关 | 默认 | `default_toast_compression = lz4` 或按列设置 |

读多写少的归档型大字段用 pglz 省空间；高频读取（JSONB/日志正文）换 lz4，CPU 换延迟。

**三、两个失效边界（必考陷阱）**

1. **索引不吃 TOAST**：btree 索引条目上限约 2704 字节（约 1/3 页），给大字段建索引直接报 `index row size exceeds btree version 4 maximum`——大字段检索要用表达式索引（前缀、hash、GIN）而不是裸索引。
2. **detoast 是读取税**：`SELECT count(*)` 不碰大字段很快，但任何读到该列的操作（含 `SELECT *`、触发器、逻辑解码镜像）都要拼包。宽表设计口诀：能拆表就拆表，拆不了就 EXTERNAL + 分区归档。

**面试收束：** PG 行最大约 8KB，超出部分走 TOAST：先压缩（pglz 默认 / lz4 PG14+ 提速）再行外分片进 `pg_toast.pg_toast_<oid>`，行内留 18B 指针；四种策略默认 EXTENDED，EXTERNAL 换取切片读取；两个边界——索引条目 ~2704B 上限、detoast 读取税——决定了"大字段别建裸索引、宽表要拆"的工程结论。对照 InnoDB 的 Dynamic 行格式溢出页：机制同型（20B 指针 + 溢出页），PG 多了压缩与策略两档可调。

---

## Q8. DELETE 后空间为什么不缩

**问题：** DELETE 1000 万行磁盘为什么一点没变小？VACUUM、VACUUM FULL、pg_repack 怎么选？

**答案：**

**一、DELETE 链路：只打标记**

```text
DELETE t WHERE ...:
  定位行(可见性检查) → 行头 xmax = 本事务 XID (数据不动!) → 提交写 WAL/CLOG
→ 之后这些版本成为死元组(dead tuple), 等 autovacuum 物理清理
→ 空间进 FSM 只供本表复用, 不归还 OS
唯一例外: 表尾连续页全空时, VACUUM 会 truncate 文件尾部(瞬间持表级锁)
```

**二、三个清理选项的选型表**

| | VACUUM | VACUUM FULL | pg_repack |
|---|---|---|---|
| 原理 | 逐页清死元组，页内压实 | 复制活行到新 relfilenode，原子换名 | 触发器吞增量 + 建影子表 + swap |
| 锁 | 不阻塞读写（SHARE UPDATE EXCLUSIVE） | **ACCESS EXCLUSIVE 全程锁写** | 仅首尾短暂锁，在线 |
| 空间 | 还给 FSM（本表复用），不还 OS | 立即还 OS，表文件缩小 | 同 FULL，还 OS |
| 代价 | 后台 IO；不缩文件 | 与表大小成正比的停写窗口 | 需磁盘余量≈表大小；表需主键/唯一约束 |

选型口诀：**日常维护 autovacuum 兜底；偶发大膨胀且能停写 → VACUUM FULL；不能停写的大表 → pg_repack（或先 VACUUM 撑住靠 FSM 复用）**。

**三、autovacuum 的触发与调参（PG 侧 purge 线程）**

```text
触发式而非全库巡检: dead 元组数 > autovacuum_vacuum_threshold(50)
                    + autovacuum_vacuum_scale_factor(0.2) × reltuples
  → 1 亿行表要死 2000 万行才触发(默认) → 大表常按表级覆写:
    ALTER TABLE t SET (autovacuum_vacuum_scale_factor = 0.01);
insert-only 表(PG13+): autovacuum_vacuum_insert_scale_factor(0.2)
  → 追加不删的表也能触发 vacuum 推进 VM/冻结(index-only scan 的救星)
执行者: autovacuum launcher + autovacuum_max_workers(默认 3) + naptime(1min)
监控: pg_stat_user_tables(n_dead_tup/n_live_tup/last_autovacuum)
      pg_stat_progress_vacuum(进行中) / pgstattuple 扩展(精确膨胀率)
```

**四、TRUNCATE 与 DROP（对照 MySQL 的必考差异）**

PG 的 DDL 是**事务性的**：TRUNCATE/DROP 可以放进事务里 ROLLBACK（内部 = 登记新 relfilenode + 提交时切换、回滚时作废）。MySQL DDL 隐式提交不可回滚——"PG 的 DDL 能回滚"是与 MySQL 对撞的高频加分点。TRUNCATE 换新 relfilenode，空间立即归还，代价与行数无关，快的原因与 InnoDB 相同：不是删得快，是根本没删。

**面试收束：** DELETE 只置 xmax，死元组的物理清理交给 autovacuum，空间进 FSM 不还 OS（真空仅限表尾 truncate）；缩表三选一——VACUUM（不锁不缩文件）、VACUUM FULL（缩但全程锁写）、pg_repack（在线缩）；autovacuum 是触发式清理（50 + 0.2×reltuples），大表要按表级调 scale_factor，insert-only 表靠 PG13 的 insert 触发条件救 index-only scan；最后补一刀：PG 的 TRUNCATE/DROP 是事务性 DDL，可回滚，与 MySQL 隐式提交正相反。

---

## Q9. XID 回卷与冻结

**问题：** 事务 ID 用完会怎样？relfrozenxid、冻结（freeze）是什么？线上怎么防"库变只读"？

**答案：**

**一、为什么会有回卷问题**

XID 是 32 位无符号数（约 42 亿），用完即回绕；PG 靠"模 2^31 的环形比较"判断事务新旧（给每个 XID 21 亿的"未来"半区）。因此**行头里的 xmin 不能永远保留**：一个"很老"的行如果 xmin 值被后来者追平环绕，按环形比较会变成"未来事务"而不可见——数据凭空消失。解法：**冻结**——把足够老的 xmin 改写成特殊状态（infomask 置 HEAP_XMIN_FROZEN 位），语义为"无限老，对所有快照永远可见"，从此不再依赖具体 XID 值。

**二、relfrozenxid：每张表的冻结水位**

```text
pg_class.relfrozenxid = 本表内"可能还有未冻结 xmin"的最老 XID
age(relfrozenxid) = 当前 XID 与它的距离 = 这张表"必须重新扫一遍冻结"的紧迫度

推进机制: autovacuum(反回卷模式)整表扫描 → 冻结老行 → 前移 relfrozenxid
强制线: age > autovacuum_freeze_max_age(默认 2 亿)
  → 即使 autovacuum 被关也会强制触发 anti-wraparound vacuum
调参: vacuum_freeze_min_age(5000万, 多老的行值得冻结)
      vacuum_freeze_table_age(1.5亿, 超过则放弃增量改全表扫)
      vacuum_failsafe_age(16亿, PG14+ 紧急模式: 跳过索引清理只求快速冻结)
```

**三、内核红线（生产事故的经典形态）**

```text
age(datfrozenxid) 逼近 21 亿:
  剩余 ~1000 万事务 → WARNING: database ... must be vacuumed within ... transactions
  剩余 ~300 万事务  → ERROR: database is not accepting commands to avoid wraparound data loss
                    → 拒绝分配新 XID, 库变只读(写业务全停)
  → 此时唯一解法: 连上去对最大表跑 VACUUM FREEZE(或 vacuumdb --freeze --jobs=N),
    但库里塞满未清理死元组时 vacuum 本身极慢 —— 事故周期常以天计
```

监控标配（每日报表三条）：

```sql
SELECT datname, age(datfrozenxid) FROM pg_database ORDER BY 2 DESC;   -- 库级
SELECT relname, age(relfrozenxid) FROM pg_class
 WHERE relkind IN ('r','t','m') ORDER BY 2 DESC LIMIT 10;             -- 表级 TOP
-- 长事务会拖住水位: pg_stat_activity 里 backend_xmin 最老的会话优先处理
```

**面试收束：** PG 用 32 位 XID + 环形比较，42 亿用完即回卷；冻结 = 把老 xmin 改写成"无限老永远可见"，relfrozenxid 是表的冻结水位，age 超过 2 亿强制反回卷 vacuum；内核红线剩 ~1000 万告警、~300 万只读，一旦踩线要靠 VACUUM FREEZE 硬救——所以"盯 age(datfrozenxid) + 杀长事务 + 别关 autovacuum"是 PG DBA 的三条铁律。这是 MySQL 完全没有的运维维度（InnoDB trx_id 6 字节无回卷问题），也是 PG heap + 行内多版本设计付出的架构税。

---

## Q10. 表种类与系统目录

**问题：** 临时表、UNLOGGED 表、分区表分别什么场景用？系统目录（pg_class 等）和模板数据库、OID 是什么？

**答案：**

**一、表种类全景**

| | 永久表 | 临时表 | UNLOGGED 表 | 分区表 |
|---|---|---|---|---|
| 创建 | `CREATE TABLE` | `CREATE TEMP TABLE` | `CREATE UNLOGGED TABLE` | `PARTITION BY RANGE/LIST/HASH` |
| relpersistence | p | t | u | 父表 p（分区本体 r） |
| WAL | 写 | **不写** | **不写** | 写 |
| 崩溃后 | 恢复 | 随会话消失 | **整表截断为空** | 恢复 |
| 可见范围 | 全库 | 仅本会话（pg_temp_N 模式） | 全库（但复制不含它） | 全库 |

1. **临时表**：会话私有，数据在 temp buffer/文件（`temp_buffers` 默认 8MB 为界）；`ON COMMIT {PRESERVE ROWS(默认) | DELETE ROWS | DROP}` 控制事务结束行为；不写 WAL 所以快，但连接池场景"临时表残留 + 目录膨胀"是经典坑（PgBouncer 事务池下直接禁用）。
2. **UNLOGGED 表**：定位 = "我要 MyISAM 级的裸速度，接受崩溃清空"。不写 WAL → 插入吞吐高、复制流不带它（备库是空表）、崩溃/非正常关机后整表被重置（`_init` fork 就是为此准备的空白模板）；干净重启则存活。标准场景：ETL staging、中间结果集、可重算的缓存表——对应 MySQL 里"用 MyISAM 换速度"的需求，PG 给了它一个语义受控的替身。
3. **分区表**：父表只是"路由壳"（relkind 'p'，本身不存行），分区是真实表；`CREATE TABLE t_2026 PARTITION OF t FOR VALUES FROM ('2026-01-01') TO ('2027-01-01')`，计划期/运行期裁剪（partition pruning）让查询只碰目标分区；父表建索引自动落到全部分区；唯一约束必须包含分区键；`DETACH PARTITION CONCURRENTLY`（PG14+）支持在线摘分区归档。

**二、系统目录即表（对比 InnoDB 数据字典的必考点）**

```sql
-- PG 的元数据就是普通表, 可以直接 SQL 查询/JOIN:
SELECT c.relname, c.relkind, c.relpersistence,
       pg_size_pretty(pg_relation_size(c.oid)) AS size,
       c.reltuples::bigint AS est_rows, c.relpages
FROM pg_class c WHERE c.relname = 'td_company';

SELECT a.attname, format_type(a.atttypid, a.atttypmod) AS type, a.attnotnull
FROM pg_attribute a
WHERE a.attrelid = 'td_company'::regclass AND a.attnum > 0 AND NOT a.attisdropped
ORDER BY a.attnum;
-- psql 的 \d 命令就是查这些目录; information_schema 是标准兼容视图(慢, 少用)
```

| | PostgreSQL | MySQL(InnoDB) |
|---|---|---|
| 元数据载体 | pg_catalog 一组普通表（pg_class/pg_attribute/pg_namespace/pg_index/pg_am/pg_database） | 8.0 数据字典在隐藏表空间 mysql.ibd，不可直接 SQL 查询，只暴露 information_schema 视图 |
| 可操作性 | 可 JOIN、可建索引、（危险地）可改 | 只读视图 |
| 统计信息 | pg_class.reltuples/relpages 由 ANALYZE/VACUUM 更新（估计值） | information_schema.tables.table_rows（估计值） |

**三、模板数据库与 OID**

```text
CREATE DATABASE 的本体 = 复制一个模板库的目录
  template1: 默认模板(可自由定制: 装好扩展/权限再建新库)
  template0: 纯净原始模板(datallowconn=false), 两个用途:
     ① 换编码/区域建库(CREATE DATABASE newdb TEMPLATE template0 ENCODING 'UTF8')
     ② template1 被改坏后的恢复源
pg_database.datistemplate / datallowconn 控制模板属性

OID(Object Identifier): 全集群对象的 32 位无符号主键
  系统 OID < 16384 保留(pg_class 自身=1259, int4=23 这些魔法数字由此来)
  用户对象从 16384(FirstNormalObjectId) 起分配
  'td_company'::regclass → 拿到表的 OID(文本↔OID 转换类型: regclass/regproc/regtype)
  PG12 起用户表已不能有 OID 列(WITH OIDS 移除) —— OID 只是内核内部标识
```

**面试收束：** 表种类按"持久化语义"分四档——临时表（会话私有 + ON COMMIT 三档）、UNLOGGED（不写 WAL + 崩溃清空 + 不复制，是 MyISAM 危险场景的受控替身）、分区表（父壳子实 + 裁剪）、永久表；系统目录是 PG 的招牌——pg_class/pg_attribute 就是可 JOIN 的普通表（InnoDB 字典则锁在 mysql.ibd 里只给视图），template1 定制/template0 纯净，OID 是 32 位对象主键（系统区 <16384，regclass 做文本转换）——这一问收束的是"PG 一切皆表"的内核审美。

---

## Q11. SELECT 全链路

**问题：** 一条 `SELECT * FROM t WHERE id = 10` 在 PG 内部怎么定位到行？为什么堆表的读比 InnoDB 多一跳？Index Only Scan 为什么还回表？

**答案：**

```text
链路总览（以 Index Scan 为例）:
  SQL → 解析/分析/重写/规划 → 选出 Index Scan
      → ① B-tree 下降: root → internal → leaf（High Key + ItemId 二分）
      → ② 拿到叶子里的 TID（即 ctid = 块号 + 行偏移）
      → ③ 回堆: ReadBuffer(block) → pin 页 → LWLock（与修改者互斥）
      → ④ 可见性: xmin/xmax + hint bits 判断这个版本对我可见吗
      → ⑤ 过滤/投影: Index Cond（索引层过滤）vs Filter（取行后过滤）
      → ⑥ 输出: 逐行返回客户端，LIMIT 命中即提前终止

★与 InnoDB 的"多一跳"就在 ②→③:
  InnoDB 聚簇索引叶子直接存整行 → 命中叶子即拿到数据（1 次页访问）
  PG 索引叶子只有 TID，必须再按 TID 去堆页取行 → 回表（2 次页访问）
  → 这就是 PG 需要 Index Only Scan / INCLUDE 覆盖列 / VM 的原因（《01》Q21/Q22）
```

**五种访问方式的定位逻辑（EXPLAIN 里的 node 名）：**

| 节点 | 怎么定位 | 适用 |
|---|---|---|
| `Seq Scan` | 从第 0 块顺序读到最后，逐行可见性判断 | 选择率高（>5%~10%）、小表 |
| `Index Scan` | B-tree 定位 TID → 逐行回表 | 选择率低、需要有序输出 |
| `Index Only Scan` | 只读索引；靠 **VM（all-visible）** 判断能否跳过堆 | 覆盖索引 + 表刚被 vacuum |
| `Bitmap Heap Scan` | 先由 `BitmapIndexScan` 攒 TID 位图，再按块号排序回表 | 中等选择率（页级局部性） |
| `TidScan` | 直接按 ctid 定位（`WHERE ctid = '(0,1)'`） | 运维/游标续取，业务不用 |

```text
B-tree 下降的三个细节（《01》Q15/Q17）:
  ① High Key: 每个页记录"下一页的起始键"，用来判断"要不要往右走"
  ② ItemId 二分: 页内不是链表扫描，是对 ItemId 数组二分 → O(log N)
  ③ 唯一索引等值: 找到第一个匹配项即可停；非唯一需继续向右扫同键项

Index Only Scan 的"回表"条件（高频追问）:
  VM 中存在 all-visible 位（该页所有元组对所有事务可见）→ 完全跳过堆，Heap Fetches = 0
  VM 位不满足（页上有未清理的死元组/未冻结元组）→ 仍然回堆确认可见性 → Heap Fetches > 0
  → 所以"刚大批量更新过的表，Index Only Scan 会退化成 Index Scan + 堆访问"
  → 监控 EXPLAIN (ANALYZE) 输出里的 Heap Fetches 就是量化指标
```

```text
顺序扫描为什么在 PG 里不算"傻":
  8KB 页顺序读 + ring buffer（BAS_BULKREAD，256KB 循环）
  → 故意只给大扫描 256KB 的 shared_buffers 配额，扫完就丢，不污染热页
  → 同时利用 VM 跳过"整页全可见"的页（不做逐行可见性判断）→ page pruning
  所以大表全扫在 PG 上常常比"低效索引 + 海量回表"更快 —— 规划器靠 correlation
  与 random_page_cost 判断"索引回表是不是随机 IO 灾难"（《07》Q2）
```

```text
并行查询（PG9.6+）:
  Gather → Parallel Seq Scan / Parallel Index Scan
  每个 worker 领取一段 block 区间（block range），各自回表、各自过滤
  → 注意: 并行 worker 各自有 work_mem（《07》Q2 的内存三重乘法来源之一）
```

**面试收束：** 一句话——**"PG 读 = 索引找 TID + 回堆取行，比 InnoDB 多一跳；这一跳就是 Index Only Scan、INCLUDE、VM 三个机制存在的全部理由"**；追问必答三点：**Index Only Scan 真不真只看 Heap Fetches（背后是 visibility map）**、**Bitmap Heap Scan 是"用位图把随机回表变成按块顺序回表"**、**顺序扫描靠 ring buffer 不污染缓存 + VM 跳页，所以大表全扫并不总是坏事**。

---

## Q12. INSERT 全链路

**问题：** 一条 `INSERT` 怎么找页、怎么写索引？`ON CONFLICT` 的实现原理是什么？

**答案：**

```text
六步链路:
  ① 构造元组: 求默认值（identity/sequence 取号）→ NOT NULL/CHECK 检查
     → BEFORE INSERT 触发器 → heap_form_tuple；行超 ~2KB 先 TOAST（Q7）
  ② 找页: RelationGetBufferForTuple → 先查 FSM（fsm_search）
     找 free space ≥ 所需的页；都没有 → 扩展文件（smgrextend）追加新页
     ★优化: 优先尝试"relation 的最后一个页"（target block）→ 顺序插入最快
       → 这就是"递增主键插入快、随机主键插入慢"的物理原因
  ③ 写堆: heap_insert
     xmin = 本事务, ctid 指向自己, infomask 打 HEAP_XMAX_INVALID
     PageAddItem 放入页内空闲区 → MarkBufferDirty
     → WAL: XLOG_HEAP_INSERT（checkpoint 后首改该页还要塞 FPW 整页镜像）
  ④ 写索引: 对【每一个】索引执行 ExecInsertIndexTuples → 各自 B-tree 插入
     → 唯一索引要检查冲突（见下"推测插入"）→ 可能触发页分裂 → 每条索引各自写 WAL
  ⑤ 收尾: AFTER 触发器、外键检查（对父表行加 FOR KEY SHARE）、CommandCounterIncrement
  ⑥ 提交: COMMIT 的 WAL → fsync；脏页延后由 bgwriter/checkpointer 刷（《03》Q5）
```

### 唯一索引与 ON CONFLICT：推测插入（speculative insertion）

```text
问题: 两个事务同时插入同一个唯一键，怎么保证只有一个成功？
朴素做法: 先查有没有 → 再插  ← 有竞态窗口，不行

PG 的做法（PG9.5+，ON CONFLICT 的底层）:
  ① heap_insert 时先以"推测"状态插入（元组带 speculative token，对其他事务不可见）
  ② 检查索引唯一性: 发现冲突则等待对方事务结束
     - 对方提交 → 本次插入失败（ON CONFLICT DO NOTHING 则静默跳过，
                  DO UPDATE 则在冲突行上执行更新）
     - 对方回滚 → 本次插入成功
  ③ 成功则"确认"推测插入（清掉 token，元组正式可见）
  → 所以 PG 的 upsert 不依赖"锁表"，是行级正确 + 无竞态
```

### 与 UPDATE / DELETE 的页动作对比

| 维度 | INSERT | UPDATE（非 HOT） | DELETE |
|---|---|---|---|
| 页动作 | 追加新元组 | 旧元组改头 + 追加新元组 | 只给旧元组打 xmax |
| 索引 | **全部索引都插**（无 HOT 概念） | 非 HOT 时全部索引插 | 条目原地保留，靠 VACUUM 回收 |
| WAL | `XLOG_HEAP_INSERT` | `XLOG_HEAP_UPDATE` | `XLOG_HEAP_DELETE` |
| 回滚 | CLOG 标 ABORTED → 变死元组 | 同左 | 同左（xmax 失效 → 行"复活"） |
| 空间 | FSM 记空闲；死元组等 vacuum | 同左 | 同左 |

```text
写入性能要点（面试常问"为什么我的 INSERT 慢"）:
  ① 索引越多越慢: 每行 = 1 次堆写 + N 次索引写 + N+1 条 WAL
  ② 随机主键（UUID v4）: 打破 target block 顺序性 + 索引页频繁分裂
  ③ 单条 INSERT 循环: 每次一个事务一次 fsync → 改成多值 INSERT / COPY
  ④ fillfactor=100 的只插表: 没留更新空间，一旦更新就非 HOT（Q6）
  ⑤ 大批量导入: COPY 比 INSERT 快一个数量级；导入前删索引、导完重建
```

**面试收束：** 一句话——**"INSERT = FSM 找页 → 堆追加 → 每个索引都写一遍；PG 没有 HOT 概念，索引数直接乘在写入成本上"**；最加分的两点：**顺序主键快的物理原因是"优先尝试最后一页（target block）"**；**`ON CONFLICT` 背后的 speculative insertion 是"先以不可见状态插入、再检查唯一性、最后确认"，所以并发 upsert 天然正确且不需要锁表**——能讲出这个机制，说明看过 heap_insert 的真实实现而不是只背语法。

---

## Q13. ALTER TABLE：什么时候重写整张表

**问题：** 为什么 `ADD COLUMN` 有时秒级完成、有时锁表半小时？改列类型为什么必然重写？大表变更的正确姿势是什么？

**答案：**

### 一、操作 → 是否重写 → 锁强度（背这张表）

| 操作 | 重写表？ | 锁 | 说明 |
|---|---|---|---|
| `ADD COLUMN`（无默认值） | ❌ | AccessExclusive（瞬时） | 只改 catalog |
| `ADD COLUMN ... DEFAULT 非易失值` | ❌（**PG11+**） | AccessExclusive（瞬时） | 存进 `attmissingval`，读时填充；**PG10 及以前会重写整表** |
| `ADD COLUMN ... DEFAULT random()` | ✅ | AccessExclusive（长） | **volatile 默认值必须逐行计算 → 重写** |
| `DROP COLUMN` | ❌ | AccessExclusive（瞬时） | 只打 `attisdropped` 标记，空间不回收（要 VACUUM） |
| `ALTER COLUMN TYPE` | ✅ | AccessExclusive（长） | **全表重写 + 所有索引重建**；例外见下 |
| `SET/DROP DEFAULT` | ❌ | AccessExclusive（瞬时） | 只改 catalog |
| `SET NOT NULL` | ⚠️ 全表扫描 | AccessExclusive（长） | PG12+ 若已有等价 `CHECK (col IS NOT NULL)` 则**跳过扫描** |
| `ADD CHECK`（直接加） | ⚠️ 全表验证 | AccessExclusive（长） | 改为 `NOT VALID` 再 `VALIDATE` 可降为 ShareUpdateExclusive |
| `ADD FOREIGN KEY` | ⚠️ 全表验证 | AccessExclusive / ShareRowExclusive | 同样用 `NOT VALID` + `VALIDATE` |
| `CREATE INDEX` | — | ShareLock（阻塞写） | 用 `CONCURRENTLY` 换成不阻塞（《01》Q29） |
| `VACUUM FULL` / `CLUSTER` | ✅ | AccessExclusive（长） | 用 `pg_repack` 在线替代（Q8） |

```text
"改列类型必重写"的三个例外（面试加分）:
  ① varchar(n) 加长 → 不重写（PG9.2+，长度只是约束元数据）
  ② text ↔ varchar → 不重写（二进制兼容）
  ③ numeric 提高精度 → 重写（二进制布局变化）；int4 → int8 重写
  通用判据: 类型的二进制表示是否兼容（pg_cast 的 castmethod 是 binary 才可能免重写）
```

### 二、PG11 的"快速默认值"到底怎么做

```text
PG10 及以前:
  ALTER TABLE t ADD COLUMN c int DEFAULT 0;
  → 必须给【已存在的每一行】都写上 0 → 重写整表（10 亿行 = 几十分钟 + 双倍磁盘）

PG11+:
  ALTER TABLE t ADD COLUMN c int DEFAULT 0;
  → 只改 pg_attribute: 记 atthasmissing=true + attmissingval=0
  → 老行读出来时，发现 atthasmissing 就直接"虚拟补上"这个值（不占空间！）
  → 新写入的行正常存值
  → 之后任何对该列的 UPDATE 会物化该值（此时才真正占空间）
  ★前提: 默认值必须是【非 volatile】（常量、now() 这类 stable 可以；
         random()/clock_timestamp() 是 volatile → 仍要重写）
```

### 三、大表 DDL 的正确姿势

```text
① 先检查有没有长事务/长查询（否则 DDL 排队 → 后续所有查询连锁排队，《08》Q10）
   SELECT pid, now()-xact_start AS age, state, left(query,60)
   FROM pg_stat_activity WHERE xact_start IS NOT NULL ORDER BY age DESC LIMIT 10;

② 设置 lock_timeout，让 DDL 快速失败而不是无限排队
   SET lock_timeout = '3s';
   ALTER TABLE big_t ADD COLUMN c int DEFAULT 0;   -- 拿不到锁 3 秒就放弃，可重试

③ 需要验证数据的约束，一律拆两步（NOT VALID + VALIDATE）
   ALTER TABLE big_t ADD CONSTRAINT ck CHECK (c >= 0) NOT VALID;      -- 瞬时，只改 catalog
   ALTER TABLE big_t VALIDATE CONSTRAINT ck;    -- ShareUpdateExclusive，不阻塞读写，可中断续跑

④ 改列类型/重排物理顺序这类"必然重写"的操作
   → pg_repack / pg_squeeze 在线重建（需要额外磁盘 + 触发器同步增量）
   → 或者"影子表 + 双写 + 切换"的经典打法

⑤ DDL 是事务性的（可 ROLLBACK）—— 这是 PG 相对 MySQL 的一大优势
   但事务性 ≠ 无锁：重写期间仍持 AccessExclusive，回滚只是"反悔"，不能"免痛"
```

**面试收束：** 一句话——**"PG 的 DDL 分两类：改 catalog 的（秒级）和重写数据的（锁表）；判据是「二进制表示是否要变」"**；必须能说出三条：**PG11+ 带非易失默认值的 ADD COLUMN 靠 attmissingval 免重写（PG10 会重写）**、**改列类型必重写 + 索引全重建（varchar 加长是例外）**、**约束一律 NOT VALID + VALIDATE 降到 ShareUpdateExclusive**；最加分的一句：**"PG 的 DDL 可回滚，但重写期间的 AccessExclusive 一样会锁表——事务性给的是「反悔权」，不是「免锁权」"**。

---

## 对照总表：PG heap vs InnoDB

| 维度 | PostgreSQL heap | InnoDB |
|---|---|---|
| 存储组织 | 堆表，行无全局物理序，按 ctid（页+行指针）寻址 | 聚簇索引组织表，数据按主键序 |
| 主键地位 | 普通唯一索引，不决定物理序 | 决定整表物理序，二级索引叶子存主键 |
| 页大小 | 8KB（BLCKSZ） | 16KB |
| 行头 | HeapTupleHeader 23B：xmin/xmax/cmin/cmax/ctid | 隐藏列 DB_TRX_ID/DB_ROLL_PTR/DB_ROW_ID |
| 旧版本 | 留在堆内（t_ctid 串链），死元组 | 搬到 undo log（roll_ptr 串链） |
| 回滚 | CLOG 标 ABORTED，O(1)，垃圾留 vacuum | 沿 undo 反向应用，大事务回滚慢 |
| 写日志 | 只有 WAL（物理生理混合，FPW 整页镜像） | redo + undo（受 redo 保护）+ binlog 三层 |
| 部分写保护 | FPW（checkpoint 后首改记整页） | doublewrite 缓冲 |
| 死元组/undo 清理 | autovacuum（触发式） | purge 线程（按最老 Read View 水位） |
| 更新二级索引 | 非 HOT 时所有索引追加条目 | 只更新被改列涉及的索引 |
| HOT 对应物 | HOT update（同页 + 不改索引列） | 天然（原地更新二级索引不动） |
| 事务 ID | 32 位 XID，需冻结防回卷 | 6 字节 trx_id，无回卷 |
| 空间回收 | VACUUM / VACUUM FULL / pg_repack | purge + OPTIMIZE/rebuild |
| 复制 | WAL 物理流复制 | binlog 逻辑复制 |
| 元数据 | 系统目录即表，可 SQL 查 | 数据字典隐藏，仅 information_schema |
| 大字段 | TOAST（压缩 + 行外分片） | Dynamic 行格式溢出页 |
| 可插拔 | 无（PG12+ table AM 门缝 + FDW） | ENGINE= 多引擎 |

---

## 延伸追问弹药库（一问一句）

- **"PG 为什么不需要 doublewrite？"** → FPW 整页镜像承担了页级原子性：checkpoint 后每页首改记 8KB 镜像，恢复时先盖镜像再重放，半页/烂页被治愈（代价是 WAL 增量，可用 wal_compression = pglz/lz4/zstd 减肥）。
- **"PG 为什么没有回滚段？"** → 多版本就在堆里，回滚只是把 CLOG 位翻成 ABORTED；InnoDB 的 undo 三职责（回滚/MVCC/崩溃未提交事务处理）在 PG 由"堆内旧版本 + CLOG"分摊。
- **"PG 的 buffer 命中率怎么看？"** → pg_statio_user_tables 的 heap_blks_hit/heap_blks_read；shared_buffers 默认 128MB 必调，OS page cache 双层缓存是 PG 与 InnoDB BP 直管磁盘的关键差异。
- **"临时表为什么拖累 autovacuum？"** → 会话退出才清理目录项，海量建删临时表会撑大 pg_class/pg_attribute 并触发全库 autovacuum 抗膨胀——高并发短连接场景用 VALUES/CTE 或 UNLOGGED 替代。
- **"PG 表能有几个主键？没主键会怎样？"** → 一个；没主键完全合法（堆表不依赖聚簇键），行照常存取——这是与 InnoDB"必须有聚簇树"的根本差异，ctid 就是行的物理身份。

---

## 速查卡

```text
问: PG 为什么没有多引擎?          → MVCC/事务焊死在 heap 里, 接口化成本>收益; PG12+ table AM 是门缝, FDW 接外部数据源
问: 8KB 页里有什么?               → PageHeaderData 24B(pd_lsn 是 WAL 先行锚点) + ItemId 4B×N + 元组区两头生长
问: 行头藏了什么?                 → xmin/xmax/cmin/cmax/ctid/infomask 23B; 版本链在堆内(t_ctid), 没有 roll_ptr
问: 表文件在哪?                   → base/<库OID>/<relfilenode>, 1GB 分段; fork: main/_fsm/_vm/_init
问: FSM 和 VM 干嘛的?             → FSM 管"插到哪页"(可重建账本); VM 管 index-only scan 跳堆 + vacuum 跳页, 写一次清一次 all-visible
问: PG 的 UPDATE 和 InnoDB 差在哪? → 旧版原地改 xmax + 新版整行追加 vs 原地更新 + undo 外置; 回滚 PG 免费(标 ABORTED), 更新 PG 更贵
问: 可见性怎么判?                 → 快照四问: xmin 提交了吗→xmax 介入了吗; RC 每语句一张快照, RR 首条一张; PG RR 撞更新直接报错
问: HOT 条件?                     → 不改任何索引列 + 新版本同页放得下 → 索引零写; 监控 n_tup_hot_upd/n_tup_upd; fillfactor 70~90 买空间
问: 大字段存哪?                   → TOAST: 压缩(pglz/lz4) + 行外分片 pg_toast; 默认 EXTENDED; 索引条目 ~2704B 上限, 大字段别建裸索引
问: DELETE 后为什么不缩?          → 只置 xmax, 死元组等 autovacuum; 空间进 FSM 不还 OS; 缩表: VACUUM FULL(锁写)/pg_repack(在线)
问: XID 会用完吗?                 → 会(32 位); 冻结老 xmin, relfrozenxid 水位, age>2亿强制 vacuum; 剩 300 万只读, 盯 age(datfrozenxid)
问: UNLOGGED 表是什么?            → 不写 WAL + 崩溃清空 + 不复制; MyISAM 式速度的受控替身, 用于 staging/ETL
问: DDL 能回滚吗?                 → 能! PG 事务性 DDL(TRUNCATE/DROP 可 ROLLBACK), 与 MySQL 隐式提交相反
问: 元数据怎么查?                 → 系统目录即表: pg_class/pg_attribute 直接 SQL; template1 定制模板/template0 纯净; OID 系统区 <16384
问: SELECT 为什么比 InnoDB 多一跳? → 索引叶子只存 TID, 必须回堆取行; Index Only Scan 靠 VM 免回堆, 看 Heap Fetches 是否为 0
问: 顺序大扫描会不会污染缓存?     → 不会: ring buffer(BAS_BULKREAD 256KB) 限配额 + VM 跳全可见页(pruning)
问: INSERT 怎么找页?              → FSM 找 free space, 优先最后一页(target block); 每个索引都写一遍; upsert 靠 speculative insertion
问: 加字段会重写表吗?             → PG11+ 非易失默认值不重写(attmissingval); volatile 默认值/改列类型 必重写+重建索引
问: 大表加约束怎么不锁表?         → ADD ... NOT VALID(瞬时) 再 VALIDATE(ShareUpdateExclusive) + 前面加 lock_timeout
```

一句话：**PostgreSQL 的一切围绕"版本就在堆里"展开——行头六件套自管 MVCC，回滚免费而更新昂贵，于是 HOT/TOAST/fillfactor 是省钱的手段，VACUUM/冻结是还债的机制；对比 InnoDB"原地更新 + undo 外置 + purge 回收"，两种引擎是同一个 MVCC 问题的两种代价分布，面试的全部深度都在"代价放在了哪一侧"。**
