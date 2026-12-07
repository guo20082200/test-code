# MySQL 存储引擎面试题（含答案）

## 问题索引

| 编号 | 问题 | 关键词 |
|---|---|---|
| [Q1](#q1-主键与聚簇索引) | 为什么默认主键用聚簇索引？没有主键时会怎样（隐藏 rowid）？ | 聚簇索引、三级兜底、sql_require_primary_key |
| [Q2](#q2-buffer-pool) | Buffer Pool：LRU 为什么分 old/new 两段？容量怎么定？命中率怎么监控？ | 改进 LRU、扫描污染、工作集 |
| [Q3](#q3-change-buffer) | Change Buffer：解决什么问题？什么时候不起作用？参数与触发条件？ | 二级索引随机写、唯一索引陷阱 |
| [Q4](#q4-ahi) | 自适应哈希索引（AHI）：构建条件？内存开销？为什么有时要关（8.4 默认 OFF）？ | btr_search_latch、热点外挂 |
| [Q5](#q5-磁盘结构) | 磁盘结构：表空间/区/页/行格式；`innodb_file_per_table` 的作用与坑？ | 四级结构、ibdata1 只增不减 |
| [Q6](#q6-update-全链路) | 一条 UPDATE 在 InnoDB 内部的完整路径（含 doublewrite/checkpoint）？ | WAL、2PC、torn page、刷脏 |
| [Q7](#q7-select-全链路) | 一条 SELECT 的完整执行链路（连接器到返回结果，与 UPDATE 对比）？ | 连接器、分析器、优化器、MVCC |
| [Q8](#q8-insert-全链路) | 一条 INSERT 的完整执行链路（定位、页分裂、Change Buffer、自增锁）？ | 尾部追加、唯一查重、写放大 |
| [Q9](#q9-delete-全链路) | 一条 DELETE 的完整执行链路（标记删除、purge、空间为什么没变小）？ | delete-mark、purge 线程、空洞 |
| [Q10](#q10-truncate-与-ddl) | TRUNCATE 全链路 + ALTER 加字段/改字段的 Online DDL 三档算法？ | instant/inplace/copy、秒加列、gh-ost |

---

## Q1. 主键与聚簇索引

**问题：** InnoDB 为什么默认主键用聚簇索引？没有主键时会怎样（隐藏 rowid）？

**答案：**

**第一问：为什么主键当聚簇索引**

前提：InnoDB 表数据只有一份，必须挂在一棵 B+ 树上按某个键排序存放（这棵树就是聚簇索引）。问题只剩"挂哪个键"，选主键的四个理由：

1. 主键是最稳的排序键：数据按某列物理排序后该列就不能随便变（页分裂/搬动代价巨大），主键被约束为 NOT NULL + 唯一 + 极少更新，天然满足稳定要求。反例：按 created_at 建聚簇，UPDATE 一条记录的时间戳会导致整行物理搬家。
2. 范围查询的主场：`WHERE id BETWEEN`、`ORDER BY id`、取最新 N 条——主键查询是最高频访问模式，数据按主键聚簇后这些查询变成叶子链表顺序滑（顺序 IO）。"聚簇"的含义：主键相邻的行物理上也相邻。
3. 二级索引的指针最便宜：所有二级索引叶子只存 (索引列, 主键值)，指针复用主键本身。若用别的列当聚簇键，二级索引得存两份键（聚簇键 + 主键），空间膨胀。
4. 自增主键写入永远最右追加：页写满才分裂且分裂点在末尾，老页保持满页填充——空间利用率与写入性能双优。（这也是"建议自增主键而不是 UUID"的根：UUID 随机插中间，页分裂致碎片化。）

一句话：数据总得按某个序物理存放，主键是这个序的最优解——稳定、高频、让二级索引指针免费、配合自增尾部追加。

**第二问：没有主键会怎样——三级兜底链**

InnoDB 必须有一棵聚簇树，没主键时按优先级找替代：

- ① 显式主键 PRIMARY KEY → 用它（首选）
- ② 没有主键 → 找第一个 NOT NULL 的 UNIQUE 索引，把它"提拔"为聚簇排序键（此时该 UNIQUE 索引与聚簇索引合二为一，不再额外建树；二级索引叶子指针改存这个键）
- ③ 连 NOT NULL UNIQUE 都没有 → 隐式生成 6 字节 rowid，建 GEN_CLUST_INDEX（隐藏聚簇索引），对所有行按插入顺序编号

第 ③ 层的两个坑（面试追问点）：

1. rowid 是全局自增（全实例共用一个计数器），不绑定单表 → 所有无主键表的插入竞争同一个计数器（全局锁点）；且按插入序聚簇，无业务含义，WHERE 无法有效利用。
2. 主从复制隐患（实战事故高发）：ROW 格式 binlog 同步无主键表时，从库执行 UPDATE/DELETE 无法用主键定位行 → 全表扫描 → 主库毫秒的操作从库秒级甚至分钟级 → 复制延迟飙升。解法：8.0.13+ 可设 `sql_require_primary_key=ON`，建表时直接拒绝无主键表。

**面试收束：** 数据必须有且只有一份物理序 → InnoDB 选主键做这个序（稳定、范围查询主场、二级索引指针免费、自增尾部追加友好）；没有主键就退化：拿第一个 NOT NULL UNIQUE 顶上，再没有就造 6 字节隐藏 rowid——但无主键表在 ROW 复制下会让从库全表扫定位行，是复制延迟的经典事故源，生产上应开 `sql_require_primary_key=ON` 从建表层堵死。

---

## Q2. Buffer Pool

**问题：** LRU 链表结构（old/new 分区，为什么分两段）？`innodb_buffer_pool_size` 怎么定？Buffer Pool 命中率怎么监控？

**答案：**

**1. LRU 为什么分 old/new 两段**

朴素 LRU 的病：一次全表扫描（或 mysqldump、定时任务大范围扫）把几千个页灌进 LRU 链表头部，把真正的热点页全部挤到链尾淘汰——一次扫描污染整个缓存。

药方：5/3 分区的改进 LRU：

```text
new 区(约 5/8, 热点页) ←→ old 区(约 3/8, 新读入页的"收容所")

页首次读入 → 先放 old 区头部
old 区停留超过 innodb_old_blocks_time (默认 1000ms) 且再次被访问
  → 才晋升 new 区头部
一直没人第二次访问 → 从 old 区尾部淘汰
```

全表扫描的页每页只在扫描时被访问一次，停留时间远不足 1 秒 / 没有第二次访问 → 在 old 区自生自灭，碰不到 new 区（扫描污染被隔离）；真正的热点页被反复访问，晋升 new 区安然无恙。

一句话：分两段 = 给新页设"转正考察期"，1 秒内没有第二次访问就不是热点，防止一次性扫描把热点缓存冲掉。参数：`innodb_old_blocks_pct=37`（old 区占比，默认约 3/8）、`innodb_old_blocks_time=1000`。

**2. `innodb_buffer_pool_size` 怎么定**

经验基线：专用数据库服务器 = 物理内存的 50%~75%（8.0 起支持在线动态调整，不用重启）。

上限推算（必须减掉的）：总内存 - 其他进程（OS/监控/备份）- 连接级内存峰值（max_connections × [sort_buffer_size + join_buffer_size + read_rnd_buffer_size 等 per-session 上限]）- redo log 相关 - 双写缓冲 - mysqld 本身 ≈ 可给 BP 的量。

经验校准：以装下系统最热的数据集（工作集）为准——数据总量 10GB、访问集中在 1GB 热数据 → BP 8GB 足够，不必追着 100GB 表扩。

**3. 命中率怎么监控**

```sql
SHOW GLOBAL STATUS LIKE 'Innodb_buffer_pool_read%';
-- Innodb_buffer_pool_read_requests   从 BP 读到的次数(逻辑读)
-- Innodb_buffer_pool_reads           不得不穿透到磁盘的次数(物理读)

命中率 = 1 - reads / read_requests × 100%
-- OLTP 健康线: > 99%; 低于 95% 说明内存太小或访问太随机
```

配套观测：`SHOW ENGINE INNODB STATUS` 的 BUFFER POOL AND MEMORY 段（各链表长度、脏页比例）；`Innodb_buffer_pool_pages_dirty/total` 看脏页水位。

---

## Q3. Change Buffer

**问题：** 解决什么问题（二级索引的随机写）？什么时候不起作用（唯一索引）？参数与触发条件？

**答案：**

**1. 解决什么问题**

INSERT/UPDATE 一行，所有二级索引都要同步维护。二级索引按索引列序存放——插入的行在索引里往往落在"中间某页"（不像自增主键永远尾部追加），该页多半不在 Buffer Pool 里：

```text
无 Change Buffer:
  每个二级索引插入 → 磁盘读入目标页(随机 IO!) → 改内存 → 等刷盘
  10 个二级索引 = 一次 INSERT 最多 10 次随机读页   ← 写放大重灾区

有 Change Buffer:
  目标页不在内存? 不读了。把"这次修改"记账到 Change Buffer
  → INSERT 立刻返回
  → 之后该页真被读入内存时(或后台 merge 线程)再把修改应用上去
随机读页 × N 次 → 变成 0 次(推迟/合并)   ← 写密集场景的命根子
```

**2. 什么时候不起作用（必考陷阱：唯一索引）**

唯一索引插入必须立刻查重 → 必须读目标页确认无冲突 → 页都读了，Change Buffer 毫无意义（这就是"唯一索引写入略慢"的根源）；普通索引无需查重 → 可以放心记账（Change Buffer 的唯一服务对象）。

其他失效场景：操作的列不是二级索引（聚簇索引不享受）；`innodb_change_buffering=none`；目标页恰好在 Buffer Pool 里（直接改内存更快）。

**3. 参数与触发条件**

参数（历史沿革，面试加分）：`innodb_change_buffering: all/none/inserts/deletes/purges/changes`；`innodb_change_buffer_max_size` 占 BP 比例上限，默认 25%。

触发条件：对普通二级索引的修改 + 目标页不在 BP → 记入 buffer。merge 时机：① 该页被读入 BP 时（被动）；② 后台线程定期（主动）；③ 数据库正常关闭 / redo 快满等压力场景。

注意：MySQL 8.4 已把 Change Buffer 整个移除（SSD 普及 + 收益场景收窄），面试答 8.0 及以下的机制即可，答出"8.4 已移除"是明显加分项。

---

## Q4. 自适应哈希索引（AHI）

**问题：** 什么条件下构建？内存开销？为什么有时要关闭（8.4 默认已改为 OFF）？

**答案：**

**1. 什么条件下构建**

B+ 树等值查询要走"根→中间→叶子"约 3~4 层。InnoDB 观察到某些查询模式极其固定（同样的索引、同样的等值条件反复出现）时，自动为这些热点页建内存哈希：

```text
触发条件(自动, 不可指定哪个页):
  ① 同一个索引的等值查询(pattern 相同: WHERE country='US' 反复出现)
  ② 该模式被访问到一定次数(阈值内部控制)
  ③ 页内数据可被完整哈希化

效果: 等值查询从 O(树高≈3~4 次页访问) → O(1) 次哈希查找
只服务等值(= / IN), 范围查询/模糊/排序完全不受益
```

**2. 内存开销与代价**

内存：从 Buffer Pool 里划一块（buffer pool 的 1/64 起，可涨到 `innodb_adaptive_hash_index_parts` 控制的多个分区）。代价（为什么"有时要关"）：

1. 读写 AHI 需要全局锁竞争（btr_search_latch）→ 高并发下成为热点锁（读写极快的小查询反而被哈希锁排队拖慢——CPU 打满但 QPS 上不去的经典元凶之一）
2. 哈希条目维护有开销：页分裂/大量 DML 时要重建哈希，收益波动
3. 内存不可控：不好预估占用，监控里也难归因

**3. 为什么有时要关闭（8.4 默认 OFF）**

关闭信号：高并发、极短小查询场景（btr_search_latch 争用 > 哈希收益）；SHOW ENGINE INNODB STATUS 的 SEMAPHORES 段频繁出现 btr0sea / btr_search_latch 等待（实锤 AHI 锁热点）；命中率低但内存吃得多。`SET GLOBAL innodb_adaptive_hash_index = OFF;` 动态可关。

MySQL 8.4 起默认值改为 OFF——官方判断：现代硬件 + 高并发场景下锁争用代价普遍大于哈希收益。同时 Change Buffer 也在 8.4 被移除，两者同属"为机械盘 + 低并发时代设计的优化"的退役潮。

**三大特性连读总纲：** Buffer Pool 分区 LRU 是"保护热点不被扫描冲掉"，Change Buffer 是"二级索引随机写不用当场读页"，AHI 是"热点等值查询跳过树高"——三者都是 InnoDB 对热点访问模式的自动优化，共同特点：默认开、可观测、在特定场景（扫描污染、唯一索引、高并发锁争用）下失效甚至反噬，所以面试的落点永远是"什么条件下起作用/失效"，而不是"是什么"。

---

## Q5. 磁盘结构

**问题：** 表空间（ibd/system tablespace）、区（extent，1MB 64 页）、页（16KB）、行格式（Compact/Dynamic）；`innodb_file_per_table` 的作用与坑。

**答案：**

**一、四层物理结构：表空间 → 段 → 区 → 页（行存在页里）**

```text
表空间 (tablespace, 逻辑最大单位)
  └─ 段 (segment, B+树的叶段/非叶段/undo段等)
      └─ 区 (extent, 1MB = 64 个连续 16KB 页, 分配的基本单位)
          └─ 页 (page, 16KB, InnoDB 磁盘管理/IO 的最小单位)
              └─ 行 (row, Compact/Dynamic 格式, 最小存储单位)
```

1. 表空间

```text
独立表空间 (.ibd, innodb_file_per_table=ON, 默认): 每张表一个文件
系统表空间 (ibdata1): 数据字典/change buffer 历史归属/双写区域/回滚段(老版本)
其他: undo 表空间(8.0 独立, 可truncate)、临时表空间(ibtmp/temporary)
```

2. 区（extent）：1MB = 64 页

为什么需要"区"这一层：如果按页分配，B+ 树相邻的页在磁盘上可能相距很远，范围扫描就退化成随机 IO。**以区为单位分配，保证一棵树（至少是段内）拿到连续的 64 页**——顺序 IO 是从分配策略上"买"来的，不是运气。小表不满 1 个区时按碎页（fragment page）分配，32 个碎页后才按整区申请。

3. 页（16KB）

InnoDB 磁盘 IO 的最小单位（读一个页、写一个页、buffer pool 缓存的也是页）。页内结构：File Header/Fil Trailer（校验和、LSN）→ 页目录（Page Directory，二分查找的路标）→ 行记录区。这与"回表要整页读""doublewrite 防页撕裂""B+ 树一个节点=一个页"全部同源——**16KB 是理解 InnoDB 一切 IO 行为的锚点**。

4. 行格式（Compact / Dynamic）

```text
记录结构: 变长字段长度列表 + NULL 标志位 + 记录头 + 列数据
关键机制——溢出页(overflow page):
  一行太大(如超长 TEXT/BLOB), 页里只放前 20 字节指针, 其余溢出到独立的溢出页
Compact vs Dynamic 的区别就在溢出策略:
  Compact: 768 字节前缀留在本页, 其余溢出
  Dynamic(默认): 本页只留 20 字节指针, 全部溢出 → 大字段不占热页空间
另有 Compressed(压缩页)但生产少用(CPU 换空间, 命中率与CPU双输的风险)
```

**二、`innodb_file_per_table`：作用与坑**

作用：控制每张表的数据+索引放进独立的 `.ibd` 文件（ON，8.0 默认）还是统统塞进系统表空间 ibdata1（OFF，5.6 前默认）。

```text
ON(独立表空间)的好处:
  ① truncate/drop 表 = 删文件, 空间立即还给 OS
  ② 单表导出传输(可传输表空间, transportable tablespace)
  ③ 单表空间隔离, 一个表文件损坏不拖累全库
OFF(系统表空间)的问题——这就是"坑"的本体:
  ibdata1 只增不减: 表 drop 掉, ibdata1 里的空洞不能还给 OS
  → 唯一回收方式: mysqldump 全量导出 → 删库重建 → 导回 (重量级运维)
```

**两个追问级坑：**

1. **切换参数不迁移存量**：`innodb_file_per_table` 只对**新建表**生效——历史上建在系统表空间的表不会自动搬家。存量迁移用 `ALTER TABLE t ENGINE=InnoDB`（表重建）或可传输表空间搬运，且 ibdata1 不会因此缩小（它的体积是历史最高水位决定的）。
2. **ibtmp 临时表空间同样只增不减**：大查询/大排序撑爆临时表空间后，即使查询结束，ibtmp 文件也不自动缩小，重启实例才会重建——磁盘报警的常见"隐形凶手"。

**面试收束：** InnoDB 磁盘四级结构=表空间→段→区（1MB/64 页，分配单位，用连续性买顺序 IO）→页（16KB，IO 最小单位，一切机制的锚点）→行（Compact/Dynamic，大字段溢出页）。`innodb_file_per_table=ON` 让空间能随 drop/truncate 归还 OS、支持单表搬运；坑在于参数只管新表（存量要手动重建迁移）、ibdata1/ibtmp 只增不缩（回收靠全量重建/重启）。

---

## Q6. UPDATE 全链路

**问题：** 一条 UPDATE 语句在 InnoDB 内部的完整路径：Buffer Pool 读页 → 修改 → 脏页 → redo log → 双写缓冲（doublewrite，解决什么问题）→ checkpoint 刷盘——把每一环的数据流向讲清楚。

**答案：**

以 `UPDATE td_company_profile SET name = 'X' WHERE id = 100;` 为主线。

**全链路数据流（先看图再拆）：**

```text
UPDATE 语句进入
  │
  ▼
┌─ 内存 ─────────────────────────────
│ ① 定位页: 聚簇索引 B+ 树 → Buffer Pool 中的 16KB 页
│      ├─ 改前旧值 → undo log (回滚 / MVCC 用)
│      └─ 改后新值 → 页变"脏页"
│ ② WAL: 修改顺序追加到 redo log buffer
└───────────────┬────────────────────
                │ commit 时 fsync (双1配置)
                ▼
③ redo log file (磁盘, 顺序写)
                │
                ▼
④ binlog (Server 层, 2PC 协调: prepare → 写binlog → commit)
                │
                ▼
⑤ 后台脏页刷盘: 脏页 → doublewrite(顺序写副本) → .ibd 真实位置(随机写)
⑥ checkpoint: redo 可截断推进的位点(⑤的进度刻度)
```

**① 定位 + Buffer Pool 读页**

聚簇索引 B+ 树根→中间→叶子定位 id=100 所在的 16KB 页。页在 BP 直接用；不在则从 .ibd 磁盘读入 BP（随机 IO）。顺带对该行加行锁（RR 下可能带间隙锁）。

**② 修改：undo 与脏页**

先写 undo log（记录改前旧值 + trx_id + 回滚指针）：作用是回滚（ROLLBACK 用）和 MVCC（其他事务读旧版本）。再改 BP 里的页，此刻内存页 ≠ 磁盘页，成为"脏页"。关键理解：此时磁盘上还是旧数据，不怕——因为 redo 即将落盘（WAL：先写日志后刷数据页）。

**③ redo log：WAL 的核心**

物理日志（"第 N 号表空间第 M 页 偏移 X 处改成 V"）。写入路径：redo log buffer（顺序追加）→ commit 时 fsync 到 redo log file。WAL 的意义：直接刷脏页是随机 IO 且每页整块 16KB；先顺序写 redo（几十字节追加）把"随机写页"降级成"顺序写日志"，崩溃时重放 redo 即可恢复，数据页可以慢慢刷。fsync 时机由 `innodb_flush_log_at_trx_commit` 控制：1（默认）每次提交 fsync 不丢；2 只写 OS cache，崩机可能丢 1 秒；0 每秒刷，崩机丢 1 秒。双 1 配置的另一半是 `sync_binlog=1`。

**④ binlog 与两阶段提交（2PC）**

Server 层逻辑日志（ROW 改后整行 / STATEMENT SQL）。必须 2PC 的原因：redo（InnoDB 层）和 binlog（Server 层）是两个独立文件，提交中途崩溃会导致主从数据不一致（redo 提交了 binlog 没写 → 从库缺这条）。流程：redo 写入标记 prepare → 写 binlog → redo 标记 commit。崩溃恢复对账：redo 处于 prepare 且 binlog 完整 → 提交；binlog 不完整 → 回滚。

**⑤ doublewrite：解决"部分写失效"（torn page）**

问题：刷脏页一次写 16KB，但 OS/磁盘单次原子写往往只有 4KB——写到 8KB 掉电，页烂一半，checksum 校验失败；redo 也救不了（redo 是在好页上应用增量，页本身烂了无从应用）。机制：刷脏页前先把整页拷到 doublewrite buffer（内存）→ 顺序写入系统表空间的 doublewrite 区域（连续，顺序 IO）→ fsync 成功后才写到 .ibd 真实位置（随机 IO）。崩溃恢复发现某页 checksum 坏 → 从 doublewrite 拷回完整副本 → 再应用 redo。本质：用"多一次顺序写"换"页级原子性"。

**⑥ checkpoint 刷盘**

脏页找机会写入 .ibd，写入推进到的 redo 位点就是 checkpoint——之前的 redo 不再需要，文件可循环复用。触发刷盘的时机（毛刺排查入口）：① redo 快写满（75% 异步刷 / 90% 同步刷，同步刷 = 用户线程被拉去刷页，卡顿）；② BP 空闲页不足（淘汰页，脏的先刷）；③ 后台 Master Thread 定期/空闲刷；④ 正常关闭。线上"周期性写入毛刺"的标准答案：redo 空间周期性逼近 → 大量刷脏 → IO 打满。监控：SHOW ENGINE INNODB STATUS 的 LOG 段 + `Innodb_buffer_pool_pages_dirty` 水位。

**面试收束：** 一条 UPDATE = 定位页 → 写 undo（保回滚/MVCC）→ 改 BP 成脏页 → redo 顺序落盘（WAL：用顺序写代替随机写页）→ binlog 走 2PC 保主从一致 → 后台经 doublewrite（防 16KB 部分写烂页）刷脏页 → checkpoint 推进让 redo 可复用。整条链的哲学一句话：随机写全部推迟或降级为顺序写，原子性由 undo/redo/doublewrite 三层日志兜底。

---

## Q7. SELECT 全链路

**问题：** 一条 SELECT 语句的完整执行链路是什么？（连接器 → 分析器 → 优化器 → 执行器 → 引擎 → 返回，并与 UPDATE 全链路对比）

**答案：**

以一条具体 SQL 为主线：

```sql
SELECT id, symbol, name FROM td_company_profile WHERE country = 'US' ORDER BY employees LIMIT 20;
```

**全链路总图：**

```text
客户端
 └→ ① 连接器:     TCP握手 + 认证 + 权限校验(连接级, 之后的每步都带着这份权限)
     └→ ② 分析器:  词法/语法分析 → AST; 表/列是否存在(预处理器)
         └→ ③ 优化器: 选索引/选join顺序/决定是否filesort → 生成执行计划
             └→ ④ 执行器: 按计划调引擎接口, 逐行取数, Server层过滤/排序/截断
                 └→ ⑤ InnoDB 引擎: B+树定位 → 页/BP → 返回行
                     └→ ⑥ 返回: 结果集(或流式) → 协议编码 → 客户端
```

**① 连接器（Server 层门口）**

TCP 建连 → 校验用户名密码 → 拉取该用户的权限快照 → 权限判断在连接生存期内不再更新（改了权限要重连才生效，经典追问点）。长短连接问题：长连接累积内存 → 定期 disconnect 或 mysql_reset_connection。

（查询缓存 query cache 在 8.0 已整个移除——命中条件太苛刻、表一更新全失效，面试答"8.0 删除"是加分项。）

**② 分析器 + 预处理器**

```text
词法分析: 拆 token → 语法分析: 校验 SQL 合法性, 生成抽象语法树(AST)
预处理器: 语义检查(表/列存在性, * 展开, 别名解析), 视图展开, 常量折叠
走不到这里就报语法错: "You have an error in your SQL syntax"
```

**③ 优化器（这条链里最值钱的一环）**

```text
基于成本做决策(拿统计档案):
  - country='US' 走 idx_country 还是全表扫? (成本比较)
  - 需要 employees 排序 → 无索引提供序 → 计划里挂 filesort(Top-N优先队列)
  - name 不在索引 → 计划里必然含回表
产出: 一棵执行计划树(EXPLAIN 看到的就是它)
```

**④⑤ 执行器 ↔ InnoDB（接口往返）**

```text
执行器按计划调引擎接口:
  ① index lookup: "给我 country='US' 的第一行"
     InnoDB: idx_country 树定位 → 叶子项( country, id )
     → 回表: 拿 id 回聚簇树取整行 → 交回执行器
  ② read next: 执行器不断"下一行", InnoDB 顺叶子链表滑
  ③ 每行回到 Server 层: Top-N 优先队列按 employees 淘汰(小 LIMIT 特权)
  ④ 第 21 名之后不再回表, US 段滑完或集齐 20 行即停
```

对比 UPDATE 链的关键差异：**SELECT 没有 undo/redo/doublewrite 这些写入保障环节**——它只有读路径（BP 命中/穿透磁盘），脏读防护靠 MVCC（沿 undo 版本链找到自己可见的版本），而不是锁等待。

**SELECT vs UPDATE 全链路对比：**

```text
环节          SELECT                    UPDATE
Server 层     连接→分析→优化→执行        同左(多一步 binlog 写入)
引擎层        定位→读行(必要时MVCC回溯)   定位→加锁→undo→改页→redo→2PC
落盘         无(只读, 可能触发预读/刷脏)   redo 落盘 + 后台 doublewrite 刷脏页
核心难点      计划好不好(索引/回表/排序)   数据不丢不乱(WAL/2PC/页原子性)
```

**面试收束：** SELECT 链 = 连接器（认证+权限快照）→ 分析器（词法/语法/语义）→ 优化器（成本模型选计划：索引/回表/排序）→ 执行器与引擎接口往返（定位、回表、逐行读、Server 层加工）→ 结果返回。它和 UPDATE 链的分水岭在引擎层：SELECT 只有读路径（BP + MVCC 保一致性），UPDATE 多出整套写入保障（加锁、undo、redo、2PC、doublewrite）——前者的灵魂是"计划对不对"，后者的灵魂是"数据丢不丢"。

---

## Q8. INSERT 全链路

**问题：** 一条 INSERT 语句在 InnoDB 内部的完整路径是什么？（定位、页分裂、Change Buffer、自增锁）

**答案：**

以一条具体 SQL 为主线：

```sql
INSERT INTO td_company_profile (symbol, country, employees) VALUES ('NVDA', 'US', 29000);
```

**全链路总图：**

```text
INSERT 语句进入
  │
  ▼
Server 层: 连接器 → 分析器 → 优化器(很薄: 单表插入无索引选择难题)
  │
  ▼
引擎层:
  ① 分配主键: 自增列 → 轻量 mutex 取号(AUTO-INC 计数器)
  ② 定位插入位置: 按主键 B+ 树搜索目标页
       ├─ 自增主键 → 最右叶子页尾部追加(顺序写, 理想路径)
       └─ 随机主键(UUID) → 树中某中间页(随机写, 可能触发页分裂)
  ③ 写 undo log (TRX_UNDO_INSERT_REC: 只记录主键, 用于回滚"删掉它")
  ④ 唯一索引逐个查重: 必须读目标页 → 不能用 Change Buffer
  ⑤ 普通二级索引: 目标页不在 BP → Change Buffer 记账, 不读页
  ⑥ 页内插入行 → 页变脏页 → redo log buffer 记 redo
  │
  ▼
commit: redo fsync → binlog → 2PC (与 UPDATE 相同, 见 Q6 ③④)
```

**逐环节要点：**

1. **自增锁（经典追问）**：取自增号用轻量 mutex 而非表锁（`innodb_autoinc_lock_mode=2` 交错模式为 8.0 默认，配合 ROW binlog 并发最好；mode=0 传统表锁模式只为了 STATEMENT 复制的语句重放安全）。
2. **页分裂（写放大的主要来源）**：目标页满 → 先看兄弟页有没有空（分裂点若在页中间，两页各分一半）；兄弟也满 → 申请新页。自增主键永远尾部追加，只在链尾分裂、老页保持满填充；UUID 随机落点导致**每次插入都可能把一个满页劈成两个半空页**——空间利用率掉到 50% 上下，二级索引更碎。
3. **undo 的特殊性**：INSERT 的 undo 只需记录主键（回滚 = 删掉这行），且事务提交后立即可 purge——插入的行对其他事务本来就不可见，**不像 UPDATE/DELETE 的 undo 要留作 MVCC 旧版本**。所以大 INSERT 事务的回滚段压力反而小。
4. **二级索引维护**：每个普通二级索引都要插一项（目标页不在内存时走 Change Buffer 缓解，见 Q3）；唯一索引因查重读页享受不到。10 个索引 = 一行 INSERT 至少 10 处树维护——"索引不是越多越好"的引擎层证据。

**面试收束：** INSERT 链 = 取自增号 → B+ 树定位目标页 → 写轻量 undo → 唯一索引读页查重 / 普通索引 Change Buffer 记账 → 页内插入（可能页分裂）→ redo/2PC。灵魂问题一个：**主键的"随机性"决定写放大**——自增尾部追加 vs UUID 全树乱插，是插入性能的第一分水岭。

---

## Q9. DELETE 全链路

**问题：** 一条 DELETE 语句在 InnoDB 内部的完整路径是什么？（标记删除、purge、空间为什么没变小）

**答案：**

以一条具体 SQL 为主线：

```sql
DELETE FROM td_company_profile WHERE id = 100;
```

**全链路总图：**

```text
DELETE 语句进入
  │
  ▼
Server 层: 连接器 → 分析器 → 优化器(选索引定位: WHERE id → 聚簇索引)
  │
  ▼
引擎层:
  ① 定位行 + 加锁: 行锁(RR 下额外加间隙/临键锁, 防幻影行)
  ② 写 undo log: 记录整行旧值(供回滚重建 + MVCC 旧版本, 与 UPDATE 同)
  ③ 标记删除: 行头 delete-mark 位打标 —— 不移动物理数据!
       聚簇索引记录、所有二级索引记录, 全部只打标记
  ④ 页变脏页 → redo 记录"标记删除"这个物理修改
  │
  ▼
commit: redo fsync → binlog → 2PC (与 UPDATE 相同)
  │
  ▼
⑤ purge 后台线程(延迟清理):
     确认没有事务还需要读这个旧版本(MVCC 快照无人引用)
     → 真正物理移除行 + 回收页内空间 + 清理二级索引的删除标记
```

**逐环节要点：**

1. **为什么标记删除而不是立刻物理删**：其他并发事务的 MVCC 快照可能还要读这行的旧版本；物理删了版本链就断了。所以删除动作分两步——**事务里打标记（快），purge 线程事后真正删（慢）**。
2. **核心追问："DELETE 1000 万行，磁盘为什么一点没变小？"**

   ```text
   答案链条: DELETE 只是打标记 + purge 清行
     → 空间变成"页内空洞", 只对这张表复用, 不归还 OS
     → 表空间文件(.ibd)大小不变
   想真正缩表: OPTIMIZE TABLE t / ALTER TABLE t ENGINE=InnoDB
     → 重建表: 把活行拷进新文件替换旧文件 (8.0 对 InnoDB 是 ONLINE 的 rebuild)
   注意: OPTIMIZE 前如果 delete-mark 还没 purge 完, 效果打折(先等 purge)
   ```

3. **DELETE vs TRUNCATE vs DROP**（必考对比）：

   ```text
   DELETE:  DML, 逐行标记删除+purge, 可带WHERE回滚, 不释放空间, 触发binlog(慢)
   TRUNCATE: DDL, 直接新建一个空表文件替换(秒完成), 不可回滚, 空间立即释放
             自增计数器归零, binlog 只记一条 DDL
   DROP:    DDL, 整表删除(表结构+数据+索引), 空间释放, 不可回滚
   ```

4. **大量删除的正确姿势**：分批删（LIMIT 1000 循环）——单事务删太多会导致：undo 膨胀、purge 追不上（历史链表变长拖慢一切读）、大事务 binlog 一次性传输压垮主从。

**面试收束：** DELETE 链 = 定位加锁 → 写完整 undo（MVCC 仍要读旧版本）→ **只打删除标记**（聚簇+二级索引全部）→ redo/2PC → purge 线程延迟物理清理。灵魂问题一个：**DELETE 后空间为什么不缩？**——标记删除只产生页内空洞，.ibd 不归还 OS；真正缩表靠 OPTIMIZE/rebuild 重建。这也是"DELETE vs TRUNCATE vs DROP"对比题的引擎层根基。

---

## Q10. TRUNCATE 与 ALTER（加字段/改字段）

**问题：** TRUNCATE 的内部全链路是什么？ALTER TABLE 加字段、改字段在 InnoDB 里怎么执行（Online DDL 的三档算法）？大表怎么做 DDL 才安全？

**答案：**

### 一、TRUNCATE 全链路

```sql
TRUNCATE TABLE td_company_profile;
```

```text
TRUNCATE 语句进入
  │
  ▼
DDL 路径(不走 DML 的逐行删除!):
  ① 隐式提交: 提交当前会话所有未提交事务(DDL 自动 commit, 无法回滚)
  ② 保留表定义: 新建一个同结构的空 .ibd 文件
  ③ 原子替换: 表的 tablespace 指向切到新文件, 旧 .ibd 整个删掉
     → 空间立即归还 OS (对比 DELETE: 只打标记不还空间, 见 Q9)
  ④ 重置 AUTO-INC 计数器归零
  ⑤ binlog: 整条 TRUNCATE 作为一条 DDL 语句记录(ROW 格式也不拆成行事件)
  ⑥ 统计信息归零: rows=0, 索引基数清空 (所以重灌数据后要 ANALYZE, 见 08 篇)
```

**要点：**

1. **它快的原因**：不是"删得快"，是**根本没删**——换文件。代价与行数无关，100 行和 10 亿行一样快。
2. **不可回滚**：DDL 隐式提交，undo 里没有它的记录（②③步不是 DML）。
3. **权限**：需要 DROP 权限（不是 DELETE 权限）——本质是"删表重建"，这也是它危险的语义提示。

### 二、ALTER 加字段/改字段：Online DDL 三档算法

8.0 的 ALTER 每种操作落在三档之一，性能天差地别：

```text
ALGORITHM=INSTANT  只改元数据(数据字典), 不动数据 → 秒级
ALGORITHM=INPLACE  引擎内部重建/修改, 允许并发 DML → 与数据量成正比, 但不锁写
ALGORITHM=COPY     建影子表 → 拷数据 → 换名(旧版做法) → 锁写, 最慢
```

**1. 加字段（8.0 的招牌优化：INSTANT 秒加列）**

```sql
ALTER TABLE td_company_profile ADD COLUMN remark VARCHAR(255) DEFAULT NULL,
  ALGORITHM=INSTANT;
```

```text
5.6/5.7 时代: 加列也要 rebuild 整表(INPLACE 拷数据) → 千万级表数小时
8.0.12+ 默认 INSTANT:
  数据一行不动! 只在数据字典里登记"第 N 列, 默认值 NULL"
  每行的 remark 值不物理存储 —— 读到老格式行时按默认值即时补齐
  → 秒级完成, 无论 1 万行还是 10 亿行
限制(经典追问): INSTANT 加列只能在最后(8.0.29 起支持任意位置);
  行格式变化时(如改行格式)退化为 rebuild
```

**2. 改字段（MODIFY/CHANGE）：按"是否动数据"分级**

```sql
-- 扩容 varchar: INPLACE (不 rebuild)
ALTER TABLE td_company_profile MODIFY name VARCHAR(200);
-- 字节 200→100 缩短: COPY (8.0.27+ 部分 INPLACE)
-- 改数据类型 int→bigint:  COPY (必须重建)
-- 改字符集 utf8→utf8mb4:  COPY
-- 加索引: INPLACE (建 B+ 树, 允许并发写)
-- 加/删列: 8.0 加列 INSTANT; 列通常 INPLACE rebuild
```

判定心法：**改元数据就够 → INSTANT；要动数据但能"边改边写" → INPLACE；数据格式不兼容必须整体拷贝 → COPY。**

**3. Online DDL 的执行骨架（INPLACE 时）**

```text
① 拿 metadata 锁(MDL) 短暂独占 → 注册"进行中" → 放开写
② 后台建新的索引/结构, 期间 DML 照常
③ 增量改动记入 online log(临时文件) → DDL 收尾阶段应用
④ 再拿 MDL → 原子切换 → 完成
暗坑: ③④ 需要 MDL 排队 —— 如果有长事务/未提交事务持着这张表的 MDL,
  ALTER 的收尾 MDL 请求会排队, 并堵死它后面所有新查询 → 整表"假死"
  (生产事故经典: 一条未提交的 SELECT 事务卡住凌晨的大 DDL → 全站查询超时)
```

**4. 大表 DDL 的稳妥做法（工程必答）**

```text
首选: 直接 Online DDL(INSTANT/INPLACE), 低峰期执行
  前置检查: information_schema.innodb_trx 确认无长事务
风险场景(仍要 gh-ost/pt-osc):
  - 老版本/无法 INPLACE 的操作(改数据类型)
  - 主从延迟敏感: INPLACE 在从库也要重放一遍大事务
  - 需要可暂停/可回退/限流
gh-ost 原理: 建影子表(ghost) → 拉取 binlog 异步应用到影子表 → 数据追平后
  原子 cut-over 切换; 全程不碰原表结构, 可限速可暂停可随时放弃
pt-online-schema-change: 类似, 用触发器同步增量(gh-ost 无触发器, 更轻)
```

### 三、速查对照

| 操作 | 算法 | 锁写? | 空间释放? | 可回滚? | binlog |
|---|---|---|---|---|---|
| DELETE | DML | 否 | 否(空洞) | 是 | 行事件(多) |
| TRUNCATE | DDL | 是(瞬间) | 是 | 否 | 单条语句 |
| DROP | DDL | 是(瞬间) | 是 | 否 | 单条语句 |
| 加列(8.0) | INSTANT | 否 | - | 否 | 单条语句 |
| 改类型/字符集 | COPY | 是 | - | 否 | 单条语句 |
| 加索引 | INPLACE | 否 | - | 否 | 单条语句 |

**面试收束：** TRUNCATE = 隐式提交 + 换空文件（与行数无关地快，不可回滚，空间立还 OS，统计归零记得 ANALYZE）；ALTER 的分级心法 = **INSTANT 只改字典（8.0 秒加列，行内不存值读时补默认）、INPLACE 边建边写（online log 吞增量）、COPY 重建拷贝（改类型/字符集逃不掉）**——真正的事故点不在 DDL 本身而在 MDL 排队：长事务卡住收尾切换 → 全表查询堵死，所以大表 DDL 的标准动作是查 `innodb_trx` 无长事务 + 低峰 + 必要时 gh-ost 影子表方案。
