# PostgreSQL 索引知识点合集

> 本文是 MySQL 索引笔记（《01-MySQL索引知识点合集》）的 PostgreSQL 对照版：主题一一对应，问题措辞 PG 化，结构与深度对齐。
> 基准版本：PostgreSQL 15/16（特性首次引入的版本号单独标注，如 PG11+/PG13+/PG14+/PG15+）。

## 目录

1. PostgreSQL 面试题 —— 索引全景与追问链（考点导览）
2. 堆表、ctid 与「没有聚簇索引」（PG 与 InnoDB 最大的分歧点）
3. 索引类型全家桶（B-tree / Hash / GIN / GiST / SP-GiST / BRIN）
4. B-tree 页结构：8KB 页里的精密机器（对照 InnoDB 16KB B+ 树）
5. 扫描方式与 EXPLAIN 详解（Index Scan / Index Only Scan / Bitmap Scan）
6. 索引特性清单（唯一 / 部分 / 表达式 / INCLUDE / 并发创建与重建）
7. B-tree 工程优化：deduplication 与 bottom-up deletion（为频繁更新的表而生）
8. 可见性、垃圾与统计信息（VACUUM / 索引膨胀 / pg_statistic / correlation）
9. 索引失效场景全盘点（附速查总卡）

## 问题索引（Q 编号 + 锚点 + 关键词）

| Q | 锚点 | 关键词 |
|---|---|---|
| Q1 | [Q1](#q1) | 堆表 vs 聚簇索引、两种表组织方式的本质区别 |
| Q2 | [Q2](#q2) | ctid、ItemPointer 6 字节、为什么不能当长期主键 |
| Q3 | [Q3](#q3) | 二级索引回表、覆盖预览、三种扫描的分工 |
| Q4 | [Q4](#q4) | CLUSTER 一次性重排、ACCESS EXCLUSIVE、pg_repack |
| Q5 | [Q5](#q5) | HOT Update、change buffer 的 PG 替代品、fillfactor |
| Q6 | [Q6](#q6) | 非 HOT 更新写所有索引、PG 写放大根源 |
| Q7 | [Q7](#q7) | 六种索引 AM、可插拔架构、能力矩阵 |
| Q8 | [Q8](#q8) | B-tree 适用边界、支持的操作符 |
| Q9 | [Q9](#q9) | Hash 索引、只支持等值、对比自适应哈希 |
| Q10 | [Q10](#q10) | GIN 倒排、全文检索、jsonb、pg_trgm、pending list |
| Q11 | [Q11](#q11) | GiST、几何/范围/KNN、排他约束、lossy recheck |
| Q12 | [Q12](#q12) | SP-GiST、quadtree/k-d tree/radix tree |
| Q13 | [Q13](#q13) | BRIN、块区间 min-max、时序大表、pages_per_range |
| Q14 | [Q14](#q14) | 8KB 页布局、ItemId、IndexTuple、special space |
| Q15 | [Q15](#q15) | metapage/internal/leaf、high key、move right |
| Q16 | [Q16](#q16) | 单索引项 2704 字节上限、超长文本索引方案 |
| Q17 | [Q17](#q17) | 页内二分、ItemId 数组 vs InnoDB 稀疏目录 |
| Q18 | [Q18](#q18) | 页分裂、50/50、右插入 fastpath、树高估算 |
| Q19 | [Q19](#q19) | PG B-tree 与 InnoDB B+tree 全维度对照 |
| Q20 | [Q20](#q20) | EXPLAIN 读法、cost/rows/width、ANALYZE、BUFFERS |
| Q21 | [Q21](#q21) | Index Scan、逐行回表、代价构成 |
| Q22 | [Q22](#q22) | Index Only Scan、visibility map、Heap Fetches |
| Q23 | [Q23](#q23) | Bitmap Scan、BitmapAnd/Or、lossy、work_mem |
| Q24 | [Q24](#q24) | 三种扫描选型、优化器决策直觉 |
| Q25 | [Q25](#q25) | 唯一索引、NULLS NOT DISTINCT（PG15） |
| Q26 | [Q26](#q26) | 部分索引、谓词匹配、索引瘦身 |
| Q27 | [Q27](#q27) | 表达式索引、IMMUTABLE、模拟前缀索引 |
| Q28 | [Q28](#q28) | INCLUDE 覆盖列（PG11+）、覆盖索引姿势 |
| Q29 | [Q29](#q29) | CREATE INDEX CONCURRENTLY、两次扫描、INVALID |
| Q30 | [Q30](#q30) | REINDEX CONCURRENTLY（PG12+）、重建策略 |
| Q31 | [Q31](#q31) | 降序索引、NULLS FIRST/LAST、pattern ops |
| Q32 | [Q32](#q32) | deduplication 去重（PG13+）、posting list |
| Q33 | [Q33](#q33) | bottom-up deletion（PG14+）、fratricide |
| Q34 | [Q34](#q34) | 频繁更新表的索引配置组合拳 |
| Q35 | [Q35](#q35) | kill_prior_tuple、扫描期 LP_DEAD 标记 |
| Q36 | [Q36](#q36) | 索引项只留不动、指向 dead tuple、生命周期 |
| Q37 | [Q37](#q37) | VACUUM bulk delete、不缩文件、膨胀修复三路 |
| Q38 | [Q38](#q38) | pgstattuple/pgstatindex、膨胀量化 |
| Q39 | [Q39](#q39) | pg_stat_user_indexes、无用索引下线、无 INVISIBLE |
| Q40 | [Q40](#q40) | pg_statistic、MCV/直方图/n_distinct、ANALYZE 采样 |
| Q41 | [Q41](#q41) | correlation、random_page_cost、CLUSTER 后计划突变 |
| Q42 | [Q42](#q42) | IN 估算无潜水、CREATE STATISTICS、统计过期 |
| Q43 | [Q43](#q43) | 函数/列运算/类型转换/collation 失效 |
| Q44 | [Q44](#q44) | LIKE/OR/!=/统计过期/generic plan 失效 |
| Q45 | [Q45](#q45) | PG 反而能用上的：BitmapOr/表达式索引/BRIN |
| Q46 | [Q46](#q46) | 排序失效、索引序利用、外键无索引隐藏坑 |

## 考点导览（追问链）

### 链 1：堆表与 ctid 追问链（PG 与 InnoDB 的世界观差异）

- 为什么 PG 表是堆表、没有聚簇索引？InnoDB 的「表 = 聚簇索引」在 PG 对应什么？
- 所有索引叶子存的都是 ctid——ctid 是什么、多少字节、为什么不能当长期主键？
- 二级索引查询一定要回表吗？什么时候不用回表（Index Only Scan 预告）？
- 想让表按索引序物理存放怎么办：CLUSTER 命令的代价、为什么它不是「聚簇索引」？
- 追问深化：PG 没有 change buffer，写入优化靠什么——HOT Update 的两个成立条件、为什么非 HOT 更新要写所有索引（写放大根源）？

### 链 2：索引类型追问链（MySQL 只有 B+tree/Hash，PG 有六件套）

- 六种索引 AM（B-tree/Hash/GIN/GiST/SP-GiST/BRIN）各自的数据结构与适用场景？
- 全文检索/jsonb/数组用 GIN 的理由（倒排索引）；`LIKE '%x%'` 为什么只有 pg_trgm GIN 能救？
- GiST 与 SP-GiST 都是「广义树」，平衡与不平衡、重叠划分与不重叠划分的取舍？
- BRIN 为什么能小三个数量级？什么时候它是神器、什么时候纯坑？
- 对照：MySQL 的 HASH 只是引擎内部优化（自适应哈希）与 MEMORY 引擎专属，PG 的 Hash 是显式可选项，但为什么日常仍然少见？

### 链 3：B-tree 页结构追问链

- 一个 8KB 页里有什么：PageHeader / ItemId 数组 / IndexTuple / special space？
- metapage、internal、leaf 三种页各存什么？high key 的导航作用（对照 InnoDB supremum）？
- 为什么单条索引项上限约 2704 字节（InnoDB 是 3072）？超长文本怎么建索引？
- 页内查找 PG 用 ItemId 数组直接二分，InnoDB 用稀疏目录——两种设计的取舍？
- 页分裂：50/50 与右插入 fastpath；千万行表树高估算（对照 InnoDB「3 层查 2000 万行」）？

### 链 4：扫描方式与 EXPLAIN 追问链

- Index Scan / Index Only Scan / Bitmap Scan 各自的执行方式、代价与适用场景？
- Index Only Scan 为什么依赖 visibility map？EXPLAIN ANALYZE 里的 Heap Fetches 说明了什么？
- Bitmap Scan 怎么把多个索引 AND/OR 起来（BitmapAnd/BitmapOr）？lossy 位图与 work_mem 的关系？
- 三种扫描怎么选：优化器用哪些成本参数拍板（random_page_cost / effective_cache_size / correlation）？
- 对应 MySQL 的 type 列：PG 的三种扫描分别接近 ref / range / index_merge 的哪些形态？

### 链 5：索引治理追问链（特性 + 工程 + 膨胀 + 统计）

- 唯一索引里 NULL 允许重复吗？NULLS NOT DISTINCT（PG15）改了什么（对照 MySQL 的行为）？
- 部分索引、表达式索引、INCLUDE 覆盖列各自的适用场景与限制？
- 大表加索引不锁写：CREATE INDEX CONCURRENTLY 的两次扫描、INVALID 残留、长事务坑？
- deduplication（PG13+）与 bottom-up deletion（PG14+）为什么是为「频繁更新的表」设计的？
- 索引膨胀怎么形成、怎么量化（pgstattuple）、怎么修（VACUUM / REINDEX / pg_repack）？
- 无用索引怎么发现（pg_stat_user_indexes.idx_scan）？PG 没有 INVISIBLE INDEX，下线怎么做才稳？
- 优化器靠什么估算：pg_statistic 的 MCV/直方图、correlation 与随机 IO 代价、为什么 PG 没有「索引潜水」？

### 链 6：失效场景与设计实战追问链

- 函数包裹列、列参与运算、类型转换、collation 不一致——PG 里逐一还失效吗？为什么？
- `LIKE '%x'`、`OR`、`!=`、统计过期——哪些真失效，哪些在 PG 反而能用上？
- 排序/分组的索引序利用：降序索引与 NULLS FIRST/LAST 为什么 PG 一直是标配？
- 外键不会自动建索引（对比 MySQL）——这个隐藏坑的代价是什么？
- 一张 5000 万行的订单表，PG 的索引设计与 MySQL 版答案有哪些不同？

### 跨域追问：索引 × MVCC / 锁 / DDL（联动上游 02-PostgreSQL事务与MVCC，未收录本合集；事故与面试双高频）

- `UPDATE ... WHERE 非索引列` 会锁全表吗？——PG 无间隙锁，行锁挂在元组上；未命中行扫过即放，但全表扫描本身慢 + 死元组膨胀
- SERIALIZABLE（SSI）的谓词锁依赖索引：谓词无索引可用时退化为「整表谓词锁」，并发度雪崩——这是 PG 索引设计的隐藏收益
- CREATE INDEX CONCURRENTLY 与长事务互相等待：CIC 必须等所有「还能看见旧快照」的事务结束，一个 `idle in transaction` 就能卡死 DDL（对应 MySQL 的 MDL 排队事故）
- 唯一索引插入冲突时的等待行为、`FOR UPDATE SKIP LOCKED` 与任务队列表——索引命中的精确性直接决定锁竞争面

### 合集部分覆盖对照（复习入口）

| 考察点 | 文档 |
|---|---|
| 堆表/ctid/CLUSTER/HOT/写放大 | 本合集第 2 部分 |
| 六种索引类型与能力矩阵 | 本合集第 3 部分 |
| B-tree 页结构、2704 字节、页分裂、InnoDB 对照 | 本合集第 4 部分 |
| EXPLAIN 三板斧、三种扫描、成本参数 | 本合集第 5 部分 |
| 唯一/部分/表达式/INCLUDE/CIC/REINDEX CC/降序 | 本合集第 6 部分 |
| deduplication、bottom-up deletion、kill_prior_tuple | 本合集第 7 部分 |
| VACUUM、膨胀、unused index、pg_statistic、correlation | 本合集第 8 部分 |
| 失效清单、BitmapOr、pg_trgm、外键无索引、generic plan | 本合集第 9 部分 |
| 分区表（本地索引、无全局索引、PK 必须含分区键） | 未收录本合集（行为与 MySQL 相同；PG11+ 父表建索引自动落到各分区） |
| WAL、checkpoint、复制 | 上游 01 文档（未收录本合集） |

---

# 一、PostgreSQL 面试题 —— 索引全景与追问链（考点导览）

> 本部分是全文的地图：先用一张能力矩阵收束六种索引类型，再用追问链组织 46 个问题。正文从第 2 部分开始按 Q 编号展开。

## 1. 一张图看懂 PG 的「表 + 索引」世界观

```text
InnoDB:  表 = 一棵聚簇 B+ 树（叶子=整行） + N 棵二级 B+ 树（叶子=主键值）
         ┌────────────┐
         │ PRIMARY    │ ← 叶子: id│整行22列        （表本身）
         ├────────────┤
         │ idx_1      │ ← 叶子: 索引列 + id
         │ idx_2      │ ← 叶子: 索引列 + id
         └────────────┘

PG:      表 = 一个无序堆（append 为主） + N 棵彼此独立的索引树（叶子=key + ctid）
         ┌────────────┐
         │ heap       │ ← 行按插入序物理摆放，没有"按主键排"这回事
         ├────────────┤
         │ idx_pkey   │ ← 叶子: id → ctid (块,偏移)
         │ idx_1      │ ← 叶子: key → ctid
         │ idx_2      │ ← 叶子: key → ctid
         └────────────┘
```

一句话：**InnoDB 用主键把数据「聚」起来，PG 把数据摊成堆、所有索引一律是二级索引。** 由此派生出本文全部主题：回表、CLUSTER、HOT update、写放大、bitmap scan、统计里的 correlation……

## 2. 六种索引类型能力矩阵（先背这张表）

| | B-tree | Hash | GiST | SP-GiST | GIN | BRIN |
|---|---|---|---|---|---|---|
| 本质 | 有序平衡树 | 哈希桶 | 广义搜索树框架 | 空间划分树 | 倒排索引 | 块区间摘要 |
| 等值 `=` | ✅ | ✅（仅此一项） | ✅ | ✅ | ✅ | ⚠️ lossy |
| 范围 `< > BETWEEN` | ✅ | ❌ | ✅ | 部分 | ❌ | ⚠️ lossy |
| 排序 / ORDER BY | ✅ | ❌ | ✅（KNN `<->`） | ❌ | ❌ | ❌ |
| 唯一约束 / 主键 | ✅（唯一支持者） | ❌ | ❌ | ❌ | ❌ | ❌ |
| 多列索引 | ✅（≤32 列） | ❌（单列） | ✅ | ✅ | ✅ | ✅ |
| 「值内部再切分」（全文/jsonb/数组/相似度） | ❌ | ❌ | ✅（部分） | ✅（前缀类） | ✅✅ 主战场 | ❌ |
| 索引体积 | 中 | 小~中 | 中 | 中 | 大 | 极小 |
| 典型场景 | 一切 OLTP | 长字符串等值点查 | 几何/range/KNN | 点/文本前缀/IP | 全文、jsonb、pg_trgm | 时序大表、追加写 |

> 记忆：**主键唯一只有 B-tree 能扛；「复合值成员查询」找 GIN；「空间/重叠/KNN」找 GiST；「不重叠空间划分/前缀」找 SP-GiST；「海量追加数据的范围概览」找 BRIN；Hash 只有等值一招。**

## 3. 索引与约束的绑定关系

```text
PRIMARY KEY / UNIQUE 约束     → 自动创建唯一 B-tree 索引（没有第二选项）
EXCLUDE 约束（排他约束）       → 自动创建 GiST 索引（如会议室预定: 不允许时间段重叠）
FOREIGN KEY                   → 什么都不建！（MySQL InnoDB 会自动给外键列建索引，PG 不会——见 Q46）
CREATE INDEX ... USING xxx    → 显式选择 AM，默认 btree（default_index_access_method）
```

## 4. 与 MySQL 索引笔记的主题对应表（对照阅读指南）

| MySQL 笔记主题 | PG 对应主题（本合集） | 最大的不同 |
|---|---|---|
| B+ 树选型、树高、页分裂 | Q8 / Q18 / Q19 | PG 页 8KB、叶子存 ctid 而非主键 |
| 聚簇索引与二级索引、回表 | Q1~Q3 | PG 没有聚簇索引，全部索引都回堆 |
| 覆盖索引（Using index） | Q22 / Q28 | Index Only Scan 额外依赖 visibility map |
| ICP 索引下推 | Q21（Index Cond vs Filter） | PG 没有两层引擎架构，「下推」天然存在 |
| MRR | Q23（Bitmap Heap Scan） | PG 优化器内建「按物理序回堆」，无需开关 |
| Change Buffer | Q5（HOT Update） | PG 的答案是「干脆不写索引」而非「攒着写」 |
| 最左前缀原则 | Q31 / Q46 | 规则完全一致；PG 无 skip scan（PG18 才引入） |
| 前缀索引 name(10) | Q16 / Q27 | PG 没有原生前缀索引，用表达式索引模拟 |
| 函数索引（8.0.13+） | Q27 | PG 从远古就支持，且要求 IMMUTABLE |
| Index Merge | Q23 / Q44 | BitmapAnd/BitmapOr 更成熟、可用性更高 |
| filesort / temporary | Q46（Sort 节点 + work_mem） | 对应 EXPLAIN 里的 Sort / HashAggregate 节点 |
| cardinality / 直方图 / ANALYZE | Q40~Q42 | PG 统计更丰富（MCV+直方图+correlation），且无索引潜水 |
| 无用索引 / INVISIBLE 下线 | Q39 | PG 无 INVISIBLE，靠观察期 + DROP INDEX CONCURRENTLY |
| Online DDL | Q29 / Q30 | CIC / REINDEX CONCURRENTLY，失败留 INVALID |
| 分区表无全局索引 | （行为一致） | PG11+ 父表建索引自动落到各分区 |

---

# 二、堆表、ctid 与「没有聚簇索引」

> PG 与 InnoDB 的第一分歧点。理解了「堆 + ctid」，后面所有主题（回表、HOT、膨胀、correlation）都有了锚点。

<a id="q1"></a>

## Q1：为什么 PostgreSQL 表是堆表、没有聚簇索引？两种表组织方式的本质区别？

**问题：** InnoDB 的表就是一棵聚簇 B+ 树（叶子存整行），PostgreSQL 的表为什么是「堆」？这不是落后吗？

**答案：**

PG 的表数据存放在**堆文件（heap）**里：行（tuple）按大致插入顺序物理摆放，**全表没有一个全局排序键**。主键在 PG 里只是一个「唯一 B-tree 索引」，和普通索引在结构上平级——它也是一棵「叶子存 key + ctid」的树，并不承载行数据。

```text
InnoDB:  表 = 聚簇索引（数据即索引，索引即数据）
PG:      表 = 堆（数据就是数据） + 索引（索引就是索引），两者物理分离
```

| 维度 | InnoDB（聚簇） | PG（堆） |
|---|---|---|
| 行的物理顺序 | 按主键序永久维持 | 插入序，无全局序 |
| 主键的角色 | 表的组织方式本身 | 只是一个唯一索引 |
| 无主键/乱序主键插入 | 页分裂、碎片（UUID 之痛） | 堆无所谓——它本来就无序 |
| 二级索引回表 | 回主键树（再下一棵 B+ 树） | 直接按 ctid 跳到堆页（一次页访问） |
| 排序友好性 | 主键序查询天然顺序 IO | 任何列都要靠索引 + 关注 correlation |
| 行版本（MVCC） | undo log，旧版本在回滚段 | 旧版本留在原地（堆内多版本） |

**为什么 PG 敢选堆？三个理由：**

1. **MVCC 实现方式使然**：PG 的多版本是「堆内多版本」——UPDATE 直接在堆里写新版本、旧版本原地过期（等 VACUUM 回收）。如果表是一棵按主键组织的树，每次更新都要在新位置重插、老位置留 tombstone，聚簇序会被 MVCC 快速搅乱；堆对「行会搬家」这件事天然免疫。
2. **更新不搬家也带来 HOT 优化**（见 Q5/Q6）：版本链留在同页时，索引完全不用动。
3. **解耦**：堆的写入路径（追加）和索引的写入路径（按 key 有序插入）互不拖累；N 个索引就是 N 棵独立的树，可以单独重建、单独换 AM。

**代价（必须同样清楚）：**

- 二级索引（在 PG 里=所有索引）都要**回堆**，ctid 指向物理位置，行版本搬迁时索引项变「死」（见 Q36）
- 没有「按主键顺序读」这个天赋——顺序性退化成统计项 correlation（见 Q41）
- 想要聚簇序只能用 `CLUSTER` 命令一次性重排（见 Q4），且后续更新会逐渐打乱

一句话：**聚簇是「写时永远维持秩序」，堆是「写时不管秩序、读时按需补救」——PG 把秩序问题从写入侧挪到了读取侧（索引 + 统计 + bitmap scan），换来的是 MVCC 与更新路径的简单。**

> 面试加分：MySQL 的 InnoDB 与 MyISAM 之争其实是「聚簇 vs 堆」之争——MyISAM 就是堆组织（`.MYD` 数据文件 + 索引存物理地址），PG 的堆 + ctid 与 MyISAM 的形态神似，但叠加了 MVCC 与 WAL，工程完备度完全不同。

<a id="q2"></a>

## Q2：ctid 是什么？为什么所有索引叶子存的都是它？它为什么不能当主键？

**问题：** 「PG 所有索引都存 ctid」——ctid 到底是什么？为什么 InnoDB 二级索引存主键值，PG 却存一个物理地址？

**答案：**

ctid（tuple identifier）是**行在堆里的物理坐标**：`(块号, 块内偏移号)`，类型 `tid`。

```text
ctid = (block_number, offset_number)
        4 字节（最大 2^32-1 块）  2 字节（每页最多 291 行 @8KB）
        → ItemPointer 固定 6 字节

查一下:
SELECT ctid, id FROM orders LIMIT 5;
  ctid   |  id
---------+--------
 (0,1)   | 10001     ← 第 0 块第 1 个槽位
 (0,2)   | 10002
 (5,17)  | 10003     ← 第 5 块第 17 个槽位
```

B-tree 索引叶子的每一项 = **索引键 + 6 字节 ctid**（源码 `IndexTupleData` 尾部挂 `ItemPointerData`）。查到键后拿 ctid 直接跳到堆页偏移取行——**一步点查，不经过任何别的树**（对比 InnoDB 二级索引回主键树还要再下一棵 B+ 树）。

**为什么存物理地址而不是主键？**

| | InnoDB（存主键值） | PG（存物理地址） |
|---|---|---|
| 回表路径 | 再下一棵 B+ 树（3~4 层） | 一次堆页访问 |
| 二级索引体积 | 主键越宽索引越肥 | 恒定 6 字节，与主键无关 |
| 行移动时 | 主键值不变，索引不用修 | **ctid 失效**——PG 行会因 MVCC 更新而搬家 |

**ctid 为什么不能当长期主键（高频陷阱）：**

- `UPDATE` 产生新版本 tuple，ctid 变化（旧 ctid 指向死版本）
- `VACUUM FULL`、`CLUSTER` 整表搬迁重写，ctid 全变
- autovacuum 的页清理（page pruning）也可能回收/重排行位置

所以 ctid 只在两类场景可用：**当前时刻的调试/定位**（如人工修数 `WHERE ctid='(5,17)'`，EXPLAIN 里会看到 TID Scan 节点）和**索引内部的行指针**。业务主键永远自己建。

> 顺带记一组 fork：一个 PG 表不止一个文件——`main`（数据本体）、`_fsm`（空闲空间映射）、`_vm`（可见性映射，Index Only Scan 的命根子，见 Q22）、`_init`（初始化 fork）。索引也有自己的 fsm。表和索引都是 relation，各有 relfilenode。

<a id="q3"></a>

## Q3：二级索引查询一定要回表吗？三种扫描方式的分工预览

**问题：** PG 所有索引都是二级索引，那是不是每次查询都要回堆？MySQL 的「覆盖索引」在 PG 怎么对应？

**答案：**

不一定。三种扫描方式就是「回表策略」的三档：

| 扫描方式 | 回表行为 | 适用 | 对应 MySQL 味道 |
|---|---|---|---|
| Index Scan | **每行回表一次**（边走索引边跳堆） | 选择性极高（点到几十行） | ref / range |
| Index Only Scan | **不回表**（前提①查询列全在索引里；前提②页 all-visible，见 Q22） | 覆盖了查询所有列的窄查询 | Extra: Using index |
| Bitmap Scan | **回表，但按堆物理页序批量回**（先攒 ctid 集合再统一访问） | 中等行数且 ctid 分散；多索引 AND/OR | index_merge / MRR 味道 |

```text
Index Scan:    索引项 → 堆页A → 索引项 → 堆页B → 索引项 → 堆页A   ← 随机跳, 每行一趟
Index Only:    索引项 → (直接出结果, 页 all-visible 时零堆访问)     ← 回表归零
Bitmap Scan:   索引项 → 攒 ctid 位图 → 按块号排序后成批读堆页       ← 回表仍在, 但顺序化
```

- 「不回表」的完整条件与 Heap Fetches 细节 → Q22
- Bitmap Scan 的 AND/OR 合并与 lossy → Q23
- 优化器怎么在三档之间拍板 → Q24 / Q41

一句话：**PG 的覆盖索引 = Index Only Scan + INCLUDE（Q28）；PG 的 MRR = Bitmap Scan 的常态行为，不需要任何开关。**

<a id="q4"></a>

## Q4：没有聚簇索引，想让表按索引序物理存放怎么办？CLUSTER 命令全解

**问题：** 大范围按时间扫描很慢，统计里 correlation 接近 0——MySQL 天生按主键聚簇没这个问题，PG 怎么补救？

**答案：**

`CLUSTER` 命令：**按某个索引的顺序，把整张表重写一遍**。

```sql
-- 按索引 idx_orders_created 的顺序物理重排表
CLUSTER orders USING idx_orders_created;

-- 也可以先用 ALTER TABLE 登记"默认聚簇键"（只记元数据，不马上重排）
ALTER TABLE orders CLUSTER ON idx_orders_created;
CLUSTER orders;          -- 之后裸 CLUSTER 就按登记的索引重排
CLUSTER;                 -- 重排库里所有登记过默认聚簇键的表
```

执行后的效果：

```text
堆物理序:    2026-01-01 → 2026-01-02 → ... → 2026-12-08   ← 与索引序一致
correlation: ≈ 1.0                                        ← 统计项更新（Q41）
代价模型:    大范围 Index Scan 的回表从"随机页"改按"顺序页"估 → 计划更爱走索引
```

**四条代价与边界（必记）：**

1. **ACCESS EXCLUSIVE 锁**：重写期间整表独占，读写全堵——它不是 Online DDL，生产大表慎用
2. **磁盘与时间**：整表重写，需要约等于表大小的额外空间，期间写满 WAL
3. **一次性快照**：CLUSTER 完成后，新 UPDATE/INSERT 照旧乱入，correlation 逐渐衰减——它不是 InnoDB 那种「永远维持的聚簇序」，而是定期保养
4. **顺带重建索引**：CLUSTER 重写堆的同时会按新堆重建所有索引（顺带消除索引膨胀），但不能只重排索引不重排表

**在线替代方案：`pg_repack` 扩展**——用触发器捕获增量 + 临时表重写 + 短暂 swap，除交换瞬间外基本不阻塞 DML，是生产上重排大表/消膨胀的主力（对应 MySQL 世界的 gh-ost / pt-osc 的生态位）。

> 记忆：**PG 的 CLUSTER = 「手动挡聚簇」：想聚就聚，聚完会乱，乱了再聚；InnoDB 的聚簇 = 「自动挡」：永远有序，代价是主键设计绑死整张表的物理布局。**

<a id="q5"></a>

## Q5：没有 change buffer，PG 靠什么优化「索引维护写入」？—— HOT Update 全解

**问题：** InnoDB 对二级索引的写入有 change buffer 兜底（非唯一索引延迟合并），PG 没有这东西，写入优化靠什么？

**答案：**

靠 **HOT Update（Heap-Only Tuples）**——思路与 change buffer 相反：change buffer 是「索引更新先攒着，异步合并」；HOT 是「这次更新干脆**不写索引**」。

**HOT 成立的两个条件（缺一不可）：**

```text
① 修改的列不涉及任何索引列          ← 涉及了，索引必须知道新 key
② 新版本 tuple 能塞进同一页          ← 塞不进，索引指向的旧位置就"够不着"新版本
```

**HOT 的执行机制（一次 UPDATE 的内部走位）：**

```text
UPDATE orders SET remark = 'x' WHERE id = 1001;   -- remark 无索引, 同页有空间

① 堆页内: 新版本 tuple 插入同页, 旧版本的 t_ctid 指向新版本   ← 版本链( HOT chain )
② 索引:   idx_pkey 等所有索引 → 一个条目都没写！             ← 本体优化
③ 查询:   索引 → 旧 ctid → 页内顺着版本链走到最新可见版本
④ 清理:   页清理(pruning)/VACUUM 之后, 旧版本回收, 索引项被
          重定向(LP_REDIRECT)直指新版本, 链变短
```

**观测与调优：**

```sql
SELECT n_tup_upd, n_tup_hot_upd,
       round(100.0*n_tup_hot_upd/nullif(n_tup_upd,0), 1) AS hot_ratio
FROM pg_stat_user_tables WHERE relname = 'orders';
-- hot_ratio 长期 < 50% 就要查: 是不是更新了索引列? 是不是页太满?
```

- **fillfactor** 是 HOT 的燃料：建表时预留页内空闲空间给未来更新。频繁更新表建议 `CREATE TABLE ... WITH (fillfactor = 80);`（默认 100 的静态表，第一次更新几乎必然页满 → HOT 失败）
- HOT 的收益是三重的：少写 WAL、不制造索引膨胀（Q36）、避免索引页分裂

**与 change buffer 的哲学对照：**

| | InnoDB change buffer | PG HOT |
|---|---|---|
| 思路 | 索引照写，但**攒着延迟合并** | 评估后**这次不写索引** |
| 条件 | 非唯一二级索引 + 命中页不在 buffer pool | 更新列不含索引列 + 新版本同页 |
| 风险 | 读回表时需合并、崩溃恢复复杂 | 页满即失效，依赖 fillfactor 规划 |
| 粒度 | 页级延迟 | 行级避免 |

一句话：**change buffer 是「缓交作业」，HOT 是「免作业」——PG 用「表设计上给更新留空间」换掉了那台异步合并机器。**

<a id="q6"></a>

## Q6：非 HOT 更新为什么要把所有索引都写一遍？—— PG 写放大的根源与 InnoDB 对照

**问题：** 为什么 PG 社区总说「PG 的 UPDATE 会写所有索引，即使你改的列不在索引里」？InnoDB 为什么没这个问题？

**答案：**

HOT 两个条件只要破一个（改了索引列，**或者**页放不下），就退化为**非 HOT 更新**：

```text
非 HOT UPDATE = 插入新堆版本(新 ctid) + 在【每一棵】索引里插入一条新条目

orders: 20 列, 10 个索引, 更新了 remark(无索引列) 但页满 →
  堆: +1 新版本
  idx_pkey, idx_user, idx_status, ... 全部 10 棵索引: 各 +1 条 (key 相同, ctid 指向新版本)
  = 11 处写入
```

**为什么改了 remark 也要写 idx_user？** 因为索引条目的语义是「key → 行的物理位置」。新版本在新的 ctid 上，旧索引项指向的还是旧版本；不写新条目，走 `idx_user` 来的查询就找不到新数据。**索引项里没有「版本」概念，位置变了就得重登记**——这就是根源。

InnoDB 为什么没事？它的二级索引叶子存**主键值**（逻辑指针）：行在页内因更新而移动位置时主键不变，索引不用动；只有 key 列本身变了才动对应索引，且还有 change buffer 兜底。**逻辑指针 vs 物理指针，是两家写放大差异的总根源**：

| | InnoDB（逻辑指针=主键） | PG（物理指针=ctid） |
|---|---|---|
| 更新非索引列 | 二级索引零维护 | 非 HOT 时**全部**索引 +1 条 |
| 更新索引列 | 只动含该列的索引（可缓交） | 全部索引 +1 条 |
| 长期后果 | — | 高频非 HOT 更新的表，索引膨胀最快（Q36~Q38） |

**PG 的对策链（按优先级）：**

```text
① 让 HOT 成立:      更新列与索引列解耦 + fillfactor 留页内空间
② 减少版本数:       业务侧少全量 UPDATE（改哪个字段更新哪个字段）
③ 索引侧自我修复:   deduplication(PG13+) / bottom-up deletion(PG14+)  → 见第 7 部分
④ 定期重建:         REINDEX CONCURRENTLY / pg_repack                  → 见 Q30 / Q37
```

一句话：**「物理指针便宜了读（一步回表），贵了写（搬家必登记）」——PG 把索引维护成本从「写时按需」变成了「写时全量」，HOT 与两个 B-tree 新特性就是给这笔账找的分期方案。**

## 速查卡

```text
问: PG 表为什么是堆?              → 堆内多版本 MVCC 的自然选择; 主键只是普通唯一索引
问: InnoDB 二级索引叶子存什么?     → 主键值; PG 所有索引叶子存 ctid(6字节物理坐标)
问: ctid 能当主键吗?               → 不能; UPDATE/VACUUM FULL/CLUSTER 都会改它
问: PG 怎么获得聚簇序?             → CLUSTER 一次性重排(ACCESS EXCLUSIVE), 会再乱; 在线用 pg_repack
问: change buffer 的 PG 替代?      → HOT Update: 改的列不含索引列 + 新版本同页 → 索引零写入
问: 怎么观测 HOT 比例?             → pg_stat_user_tables: n_tup_hot_upd / n_tup_upd
问: HOT 失败的两大原因?            → 更新涉及索引列 / 目标页放不下(fillfactor 太满)
问: 非 HOT 更新的代价?             → 所有索引各插一条(key 相同 ctid 不同) → 写放大与膨胀根源
问: 回表一定能免掉吗?              → Index Only Scan 可免(列全在索引+页 all-visible); Bitmap Scan 回表但顺序化
```


---

# 三、索引类型全家桶（B-tree / Hash / GIN / GiST / SP-GiST / BRIN）

> MySQL 只有两张牌：B+ 树和哈希（外加 FULLTEXT 倒排与 SPATIAL R-tree）。PG 把「索引」做成可插拔的访问方法（Index Access Method）接口，内核自带六件套，扩展还能继续加（bloom、rum、pgvector 的 HNSW/IVFFlat）。

<a id="q7"></a>

## Q7：PG 的索引「全家桶」有哪些？与 MySQL 只有 B+tree/Hash 的本质差异？

**问题：** 为什么 PG 能有六种索引而 MySQL 的 InnoDB 实际只有 B+ 树？「全家桶」各自管什么？

**答案：**

**机制差异先行**：PG 内核定义了 Index Access Method（索引访问方法）接口——源码里是一张函数指针表 `IndexAmRoutine`（`aminsert` / `ambeginscan` / `amgettuple` / `ambulkdelete` / `amcostestimate` …），注册在 `pg_am` 系统目录里。任何满足接口的数据结构都能成为「索引」：

```sql
SELECT amname, amhandler FROM pg_am WHERE amtype = 'i';
-- amname | amhandler
-- btree  | bthandler
-- hash   | hashhandler
-- gist   | gisthandler
-- gin    | ginhandler
-- spgist | spghandler
-- brin   | brinhandler

CREATE INDEX idx ON t USING gin (doc);   -- 显式选 AM
SHOW default_index_access_method;        -- 默认 btree
```

MySQL 的 FULLTEXT/SPATIAL 是引擎内的「特型索引」，不可组合、不可扩展；PG 的 AM 是通用契约，contrib/第三方都能造新 AM（bloom、rum、pgvector）。这是「引擎内置 vs 内核扩展点」的架构差距。

**六件套一句话分工：**

| AM | 数据结构 | 管什么 | 典型场景 |
|---|---|---|---|
| B-tree | 有序平衡树（Lehman-Yao 高并发变体） | 全序：等值/范围/排序 | 99% 的 OLTP 索引 |
| Hash | 静态哈希桶 + 溢出页 | 仅等值 | 长字符串等值点查 |
| GIN | 倒排索引（键 → 行号列表/树） | 「值内部成员」查询 | 全文检索、jsonb、数组、pg_trgm |
| GiST | 广义搜索树框架（平衡树 + 可扩展谓词） | 空间/重叠/近邻 | 几何、range 类型、KNN、排他约束 |
| SP-GiST | 空间划分树（非平衡：quadtree/k-d/radix） | 不重叠空间划分、前缀 | 点、IP、文本前缀 |
| BRIN | 块区间的 min-max 摘要 | 物理相关性高的列的范围概览 | 追加写时序大表 |

**约束只认 B-tree（外加 EXCLUDE 认 GiST）：**

```text
PRIMARY KEY / UNIQUE  → 只能 B-tree（唯一性 = 有序树上的查重）
EXCLUDE 约束          → 只能 GiST（"不允许重叠"这种谓词唯一性）
外键                  → 谁都不自动建（见 Q46）
```

一句话：**MySQL 把索引做成了引擎的两个「型号」，PG 把索引做成了内核的一个「插槽」——插槽思维让 GIN 救了全文检索、GiST 救了 GIS、BRIN 救了时序、pgvector 救了向量。**

<a id="q8"></a>

## Q8：B-tree：默认选项的适用边界

**问题：** B-tree 默认扛起一切，它到底支持哪些操作符？哪些查询它接不住？

**答案：**

B-tree 是**按排序序维护键的多路平衡树**，天然服务于「序」：

```text
能走 B-tree 的条件（操作符类 btree_ops）:
  <  <=  =  >=  >            比较五件套
  BETWEEN / NOT BETWEEN      范围
  IN (= ANY)                 多个等值
  IS NULL / IS NOT NULL      NULL 是树里的合法键值（可定位！）
  LIKE 'abc%' / ~ '^abc'     前缀匹配 → 退化为范围（前提见 Q31 pattern ops）
  ORDER BY / GROUP BY / DISTINCT 消费索引序（含降序与 NULLS FIRST/LAST，见 Q31）

接不住的:
  LIKE '%abc' / '%abc%'      后缀/中缀无序   → pg_trgm GIN（Q44）
  <> / NOT IN                不是"定位区间"的形状 → 只能全索引扫+过滤，或全表扫
  数组包含 @>、JSON 成员、相似度 %  → 值内部查询 → GIN/GiST
```

**多列（复合）B-tree**：≤32 列（`INDEX_MAX_KEYS`），遵守与 MySQL 完全一致的最左前缀原则——等值列在前、范围列靠右、范围截断右边、`IN` 不截断。PG 没有 skip scan（PG 18 才引入，且初版限制多），首列缺失照样全废，设计上不能指望优化器兜底。

**fillfactor**：B-tree 索引默认 90（叶页装 90% 就分裂），可在建索引时调整：`CREATE INDEX ... WITH (fillfactor = 70)`——给频繁更新（非 HOT）的表留出页内余量，减少分裂与膨胀。

一句话：**B-tree 管「有序世界」的一切：找得到区间就能查，排得出序就能免排序。值内部结构、空间、相似度——出界就换 AM。**

<a id="q9"></a>

## Q9：Hash 索引：只支持等值的小众选项（对比 InnoDB 自适应哈希）

**问题：** PG 的 Hash 索引和 InnoDB 的自适应哈希是一回事吗？什么时候真的该用 Hash 索引？

**答案：**

完全不是一回事：

| | InnoDB 自适应哈希（AHI） | PG Hash 索引 |
|---|---|---|
| 本质 | 引擎内部的**内存加速器**，自动为热点页建哈希，不可 SQL 控制 | **显式持久化的索引**（`USING hash`），和 B-tree 平级 |
| 可见性 | `SHOW ENGINE INNODB STATUS` 里能看到，无法指定建 | `CREATE INDEX ... USING hash` |
| 范围/排序 | 不支持（仅等值加速） | 不支持（**仅 `=` 一个操作符**） |
| 持久性 | 内存态，重启重建 | 磁盘持久，**PG10 起写 WAL、崩溃安全**（PG10 前不写 WAL，官方劝退） |
| 唯一性 | — | 不支持 UNIQUE，不支持多列 |

**PG Hash 索引的结构**：metapage（桶数等元信息）+ 桶页（bucket）+ 溢出页（overflow page）。`_hash_doinsert` 按哈希值定位桶，桶内冲突串溢出页。

**什么时候真的用它（极少数）：**

```sql
-- 键很长、只做等值、B-tree 太肥的场景
CREATE INDEX idx_url_hash ON access_log USING hash (raw_url);
-- hash 条目 = 哈希值(定长) + ctid，键 500 字节时比 B-tree 明显小
-- 查询必须原样写 =，LIKE/ORDER BY/范围全部出局
```

实战结论：**90% 的「想用 hash」场景，B-tree 点查性能差距可忽略（都是 3~4 次页访问），而 B-tree 还附赠范围、排序、唯一性——所以 Hash 是「知识型考点」，不是「工程型默认」。真正的高频等值热点，PG 优化器靠 buffer pool 缓存 + 执行期预编译计划兜住。**


<a id="q10"></a>

## Q10：GIN：倒排索引（全文检索 / jsonb / 数组 / pg_trgm）

**问题：** GIN 是什么结构的索引？为什么全文检索、jsonb、数组查询全靠它？

**答案：**

GIN = Generalized Inverted Index（通用倒排索引）。B-tree 的逻辑是「行 → 键」，GIN 反过来：「键（成员/词素）→ 行号列表」。

```text
B-tree:    每行一个条目, 树按键有序
GIN:       键 → posting list (行号数组, 压缩存储)
           键 → posting tree  (行号太多时, 变成一棵只存行号的 B-tree)

例: 文档表 tsvector 列
  '数据库' → ctid{1,3}, {2,7}, {5,1} ...
  '索引'   → ctid{1,3}, {4,2} ...
  '事务'   → ctid{2,7} ...
查询: WHERE doc @@ '数据库 & 索引'  → 两个键的行号集求交
```

**常用场景与操作符类：**

| 场景 | 操作符类 | 查询形状 |
|---|---|---|
| 全文检索 | 默认（tsvector，可选 english 等分词配置） | `doc @@ to_tsquery('数据 & 索引')` |
| jsonb | `jsonb_ops`（默认）/ `jsonb_path_ops`（更小更快，仅 `@>`） | `data @> '{"status": "A"}'` |
| 数组 | 默认 | `tags @> ARRAY['pg']`、`tags && ARRAY[...]` |
| 相似文本 | `pg_trgm` 扩展的 `gin_trgm_ops` | `name % 'postgres'`、`LIKE '%abc%'`、`ILIKE` |

**GIN 的两大工程特性（面试高频）：**

1. **fastupdate 与 pending list（待更新列表）**：`fastupdate=on`（默认）时，新行的条目先堆进索引共享的 pending list（`gin_pending_list_limit`，默认 4MB），攒够再批量合并进树——写快了，但查询要顺带扫 pending list，且 list 满时的那次插入会卡一下（批量合并的分摊）。清理靠 vacuum/autovacuum 或 `gin_clean_pending_list()`。**写多读多的 GIN 索引要盯这个参数**。
2. **Recheck**：EXPLAIN 里 GIN 位图扫描常带 `Recheck Cond`——部分操作符（如 trigram 相似度）的索引匹配只是「候选」，要回行后用原值复核。

**代价**：GIN 更新开销大（尤其 fastupdate=off 时每行都要插树）、体积比 B-tree 大、不支持唯一/排序。**它是「读多写相对少」的检索型索引。**

一句话：**GIN 把「在值里面找东西」从全表扫描变成键值查找——凡是「一行里有多个可查成员」的数据（文档/JSON/数组/分词），倒排都是唯一正解。**

<a id="q11"></a>

## Q11：GiST：广义搜索树（几何 / 范围 / KNN / 排他约束）

**问题：** GiST 也是树，和 B-tree 的本质区别是什么？「lossy」「Recheck」是什么意思？

**答案：**

GiST = Generalized Search Tree，是一个**平衡树的「框架」**：树的结构（节点分裂、谓词计算）交给具体的数据类型实现（策略类 opclass）。B-tree 只懂「全序比较」，GiST 节点存的是**任意谓词**（比如几何外接矩形 MBR、range 区间），子节点的谓词覆盖其下所有键。

```text
B-tree 节点谓词: "子树全部键 ∈ [10, 20)"      ← 只能表达区间
GiST 节点谓词:   "子树全部点 ∈ 这个外接矩形"   ← 任意空间谓词
                 "子树全部区间与 [t1,t2] 有交" ← 重叠判断
```

**主战场：**

| 场景 | 操作符类 | 查询形状 |
|---|---|---|
| 几何（PostGIS） | gist(geometry_ops) | `WHERE geom && 矩形`（相交）、`ST_DWithin` |
| KNN 近邻排序 | gist(geometry_ops) | `ORDER BY geom <-> point LIMIT 10`（按距离有序返回！） |
| range 类型 | gist(tsrange_ops) | `WHERE during && '[10:00,11:00)'`（重叠） |
| 排他约束 | — | `EXCLUDE USING gist (room WITH =, during WITH &&)`：同一房间时间不重叠 |
| inet | gist(inet_ops) | 网段包含 |
| pg_trgm | gist_trgm_ops | 与 GIN 三元组同款（GiST 建得快/更新快，GIN 查得快） |

**lossy 与 Recheck（必考）**：GiST 的节点谓词常常是「超集近似」——外接矩形包含点，但矩形相交 ≠ 点相交。所以 GiST 匹配出的行要**回行复核**（EXPLAIN 显示 `Recheck Cond`），这就是文档说的 lossy（有损）。正确性无损，代价是多取几次行。

**与 GIN 的三角对照（trigram 场景）**：GiST 建索引快、更新便宜、查询稍慢；GIN 查询快、建得慢、更新贵。数据仓库型只读用 GIN，高频写入用 GiST。

一句话：**GiST 把「树」抽象成「谓词层级」，让「重叠、距离、包含」这类空间语义能下推到树里导航——B-tree 问「比大小」，GiST 问「有没有交」。**

<a id="q12"></a>

## Q12：SP-GiST：空间划分树（quadtree / k-d tree / radix tree）

**问题：** 有了 GiST 为什么还要 SP-GiST？「空间划分」「非平衡」各是什么意思？

**答案：**

SP-GiST = Space-Partitioned GiST。与 GiST 的根本差异在**空间怎么切**：

```text
GiST:     重叠划分 —— 各节点的谓词区域允许互相重叠(外接矩形彼此嵌套交叠)
          数据倾斜时树会失衡, 靠分裂重平衡

SP-GiST:  不重叠划分 —— 整个空间被递归切成互不重叠的分区(像四叉树/字典树)
          天然非平衡: 数据扎堆时某条链特别深, 但每层判定极廉价
```

**内置三种家族：**

| 结构 | 适合的数据 | 典型查询 |
|---|---|---|
| quadtree（四叉树） | 二维点 | `point <@ box` 落在区域内 |
| k-d tree | 二维/高维点 | 最近点、范围切分 |
| radix tree（基数树） | 文本 | `LIKE 'abc%'` 前缀匹配（比 B-tree 前缀扫更贴合，按字符逐层下树） |

**适用判断**：数据能**不重叠地划分空间**时 SP-GiST 占优（点、前缀类文本、IP）；数据需要**重叠区域表达**（矩形、多边形、range）时只能 GiST。SP-GiST 不支持 KNN 排序以外的高级语义也有限（knn 距离操作 SP-GiST 也支持部分），不支持唯一约束。

一句话：**GiST = 「外接框」世界（允许重叠），SP-GiST = 「切蛋糕」世界（严格互斥分区）——前者通用，后者在划分天然的数据上更深更省。**

<a id="q13"></a>

## Q13：BRIN：块区间摘要（时序大表的高性价比选项）

**问题：** BRIN 为什么能比 B-tree 小三个数量级？它凭什么敢这么小？什么场景它是神器、什么时候纯坑？

**答案：**

BRIN = Block Range Index。它不索引行，只索引**块区间**：每连续 `pages_per_range`（默认 128）个块，记一条摘要（该区间内各列的 min/max）。

```text
B-tree 1 亿行时间列:  2~3 GB
BRIN 同一列:          几 MB   (1 亿行 ≈ 80 万块 ÷ 128 ≈ 6000 条摘要)

BRIN 逻辑: WHERE created_at BETWEEN '2026-11-01' AND '2026-11-02'
  → 在摘要里找 min/max 与查询区间有交的块区间
  → 把这些整段块交给 bitmap heap scan 扫描 + recheck
```

**它敢这么小的前提（命门）：物理相关性。** 摘要要「一查一个准」，必须保证「同区间的 created_at 都挤在一起」——即列的写入顺序与物理顺序一致。追加写（append-only）的时序表（日志、订单流、埋点）天然满足（correlation ≈ 1）；随机写、乱序写入的表会让每个区间的 min/max 变成「几乎全表」，BRIN 退化为「换个姿势全表扫」。

**要点清单：**

- **维护**：新块的摘要由 vacuum/autovacuum 顺带补（summarization），也可手动 `SELECT brin_summarize_new_values('idx');`
- **乱序友好版**：PG14 起内置 `minmax_multi`（存例外值）与 `bloom`（块内布隆过滤器）操作符类，缓解乱序
- **点查是坑**：命中一个 range = 扫最多 128 块 ≈ 1MB，等值查一行绝不能用 BRIN
- **组合用法**：BRIN 管大范围裁剪（报表/归档查询），B-tree 管点查——两者并存各司其职

一句话：**BRIN 是「用物理顺序换索引体积」的极端赌注：correlation 高 → 一本极薄的目录管一个天文数字的表；correlation 低 → 废纸。判断标准只有一条：这列是不是基本按时间追加的？**

## 速查卡

```text
问: MySQL 与 PG 索引选型的最大差异?   → MySQL 引擎内置两型号; PG 的 Index AM 是内核扩展点(pg_am)
问: 默认索引是什么?                   → btree; 等值/范围/排序/唯一全包
问: Hash 索引什么时候用?              → 长键纯等值点查; 仅 =; PG10 起才崩溃安全; 日常罕见
问: 全文/jsonb/数组/相似度用什么?     → GIN 倒排; 写入走 pending list(gin_pending_list_limit)
问: 几何/range/KNN/排他约束用什么?    → GiST; lossy 匹配 → Recheck Cond 回行复核
问: GiST 和 SP-GiST 区别?            → GiST 重叠划分(外接框); SP-GiST 不重叠划分(quadtree/k-d/radix)
问: BRIN 为什么小?                    → 每块区间(默认128页)只存 min/max; 前提是物理相关性高(追加写)
问: BRIN 点查能用吗?                  → 不能; 命中一个 range 要扫 128 块; 点查仍需 B-tree
问: 主键/唯一约束可用哪些 AM?         → 只有 btree; EXCLUDE 排他约束只能 GiST
问: 怎么选 AM?                        → 序→btree; 成员→GIN; 空间重叠→GiST; 划分/前缀→SP-GiST; 时序范围→BRIN
```


---

# 四、B-tree 页结构：8KB 页里的精密机器（对照 InnoDB 16KB）

> PG 的 B-tree 是 Lehman-Yao 高并发 B-tree 变体（`src/backend/access/nbtree/`，函数前缀 `_bt_`）。本部分拆开 8KB 页，与 InnoDB 的 16KB B+ 树逐项对照。

<a id="q14"></a>

## Q14：一个 8KB 索引页里有什么？（PageHeader / ItemId / IndexTuple / special space）

**问题：** PG 的页固定 8KB（`BLCKSZ`），一个 B-tree 索引页的内部布局长什么样？

**答案：**

```text
偏移    ┌──────────────────────────────────────────────────────────────┐
0       │ PageHeaderData（24B）                                         │
        │   pd_lower / pd_upper（空闲区间的两端指针）、pd_flags 等        │
        ├──────────────────────────────────────────────────────────────┤
        │ ItemId 数组（每项 4B，从页头向页尾生长 ↓）                      │
        │   LP[1] → high key（非最右页才有）                             │
        │   LP[2] → 索引项 (key1, ctid)                                 │
        │   LP[3] → 索引项 (key2, ctid)                                 │
        │   ...（ItemId 数组本身按键有序，可直接二分——见 Q17）            │
        ├──────────────────────────────────────────────────────────────┤
        │                     空闲空间                                   │
        ├──────────────────────────────────────────────────────────────┤
        │ 索引元组数据区（从页尾向页头生长 ↑）                            │
        │   IndexTuple: 8B 头(t_info: 大小/是否NULL等) + 键值 + 6B ctid  │
        │   internal 页: 同款结构, ctid 字段装的是【子页块号】(下行指针)  │
        ├──────────────────────────────────────────────────────────────┤
8192-16 │ BTPageOpaqueData（special space，16B）                         │
        │   btpo_prev / btpo_next（左右兄弟页 → 双向链）                 │
        │   btpo（树高层级 level）/ btpo_flags（BTP_LEAF/BTP_META…）     │
        └──────────────────────────────────────────────────────────────┘
```

**与堆页的三个关键差异：**

1. 索引项**没有 xmin/xmax 等 MVCC 头**——索引不管版本，只管「key → ctid」映射（版本判断统一在堆里做，见 Q22/Q36）
2. ItemId 有状态位：`LP_NORMAL` / `LP_DEAD`（扫描期标记死项，见 Q35）——「索引项只标记不删」的物理载体
3. special space 放的是 B-tree 自己的导航数据（兄弟链 + 层级），对应 InnoDB 页头里的 FILE_PAGE_PREV/NEXT

**一个 int4 键的叶项 ≈ 4B ItemId + 8B 头 + 4B 键 + 6B ctid = 22B**，一页理论可容 ~360 项；叶页默认 fillfactor 90 → 实际 ~320 项/页。

<a id="q15"></a>

## Q15：metapage / internal / leaf：三种页各自存什么？high key 的作用？

**问题：** B-tree 的第 0 块为什么是 metapage？每页最右边的「high key」是干什么的？

**答案：**

**三种页，三种角色：**

```text
块 0: metapage（BTMetaPageData）
  btm_magic(0x053162) / btm_version(4, PG13 去重升级版) /
  btm_root(根块号) / btm_level(根的层级) / btm_fastroot(快速根缓存)

internal 页: 只存「键 + 下行指针」，纯路标
leaf 页:     存「键 + 堆 ctid」，数据入口
```

**high key（页的右边界路标）：**

```text
非最右叶子页的 ItemId[1] 永远是 high key（本页最大键的上界）
最右叶子页没有 high key（右边界 = +∞）

扫描 key=17:
  进入某叶页 → 与 high key 比较
    17 ≤ highkey → 键必在本页, 页内二分定位
    17 > highkey → 顺 btpo_next 跳右邻页再判   ← "move right" 协议
```

**对照 InnoDB**：InnoDB 每页内置 Infimum/Supremum 两条哨兵记录兜住边界；PG 用「最右页无 high key」表达 +∞，用 high key 表达每页上界，页间同样用 prev/next 双链（`btpo_prev/btpo_next`）——范围扫描时顺链滑行，两家一致。

**move right 还兼并发职责**：读扫描不长期锁页（只 buffer pin），下钻过程中目标页可能恰好被分裂——扫描者比较 high key 发现「键已越界」就右移重试，不需要重走树。这是 Lehman-Yao 设计「 latch coupling 最小化」的体现（对照 InnoDB 在树上层持 latch 下钻）。

**根与层级**：`_bt_getroot` 从 metapage 拿根块号（并缓存在 relcache），随后逐层下钻（`_bt_search`）；树高记在页的 `btpo` 字段里，叶子层 level=0。

<a id="q16"></a>

## Q16：单索引项为什么建不了超过约 2704 字节的键？超长文本怎么索引？

**问题：** 给 5000 字节的 text 列建 btree 直接报错——上限为什么是 2704 字节？InnoDB 是 3072，PG 为什么更小？超长内容怎么办？

**答案：**

```sql
CREATE INDEX ON t (big_text);   -- 列值 4000 字节
-- ERROR:  index row size 4008 exceeds btree version 4 maximum 2704 for index "t_big_text_idx"
```

**为什么是 2704：** B-tree 分裂时要求「任何一页至少能容纳一条完整项 + 导航结构」，因此单项上限约等于**页大小的 1/3**：`(8KB − 页头 − special) ÷ 3 ≈ 2704B`（16KB 块时约 5440B，随 `BLCKSZ` 缩放）。InnoDB 的 3072B 是 16KB 页下的另一套约束（约 1/4 页），数字不同、道理相同：**索引项必须永远放得进一页**。

**注意对比堆**：堆行超过 ~2KB 会走 TOAST 切片外存——但**索引项不能 TOAST**（索引要直接比较键值），所以列可 TOAST 不代表可建索引。

**超长文本的四种正统解法（对应 MySQL 前缀索引的生态位）：**

```sql
-- ① 表达式索引模拟前缀索引（PG 没有原生 INDEX(col(N)) 语法）
CREATE INDEX ON t (left(big_text, 64));
-- 查询必须写同款表达式: WHERE left(big_text,64) = 'xxxx...'
-- 语义同 MySQL 前缀索引: 候选集可能不精确 → 回行复核完整值

-- ② md5 哈希表达式索引（等值场景, 索引恒定 32 字符）
CREATE INDEX ON t (md5(big_text));
WHERE md5(big_text) = md5('原值')

-- ③ pg_trgm GIN（要的是模糊/包含查询, 不是等值）
CREATE INDEX ON t USING gin (big_text gin_trgm_ops);

-- ④ 换 Hash 索引（纯等值, 条目 = 定长哈希 + ctid）
CREATE INDEX ON t USING hash (big_text);
```

**多列上限顺带记**：单索引 ≤32 列（INCLUDE 列也计入，见 Q28）；多列合计超 2704B 同样报错——复合索引里别塞长字符串。

一句话：**2704 = 8KB÷3，是「项必须进得了页」的数学下界；超长键的正统出路是表达式索引——PG 用「精确表达式匹配」替代了 MySQL 的「前缀语法糖」。**


<a id="q17"></a>

## Q17：页内怎么找到目标键？PG 的 ItemId 二分 vs InnoDB 的稀疏目录

**问题：** InnoDB 页内靠 Page Directory（稀疏目录）二分 + next 指针短扫；PG 页内怎么找？

**答案：**

**PG 的答案更直接：ItemId 数组本身就是按键有序的，直接对数组二分。**

```text
PG (_bt_binsrch):
  LP[1](highkey) LP[2](key=12) LP[3](key=17) LP[4](key=23) ...
  └─ 数组下标即逻辑序 → 纯二分 O(log n), 命中 LP[3]

InnoDB:
  行记录用 next 指针单向串联(物理紧凑但逻辑链), 无法按下标跳
  → 页尾 Page Directory 每 4~8 行记一个槽 → 槽二分 O(log 槽数)
  → 组内顺 next 指针最多短扫 8 行
```

**为什么两家选了不同设计：**

| | PG | InnoDB |
|---|---|---|
| 数据组织 | 行数据随意摆放，**ItemId 数组有序** | 行物理按序紧凑摆放，next 链串联 |
| 查找 | 数组二分，无短扫 | 槽二分 + 组内短扫（≤8 行） |
| 插入 | 行数据头插到空闲区，ItemId 数组** memmove 挪位** | 物理位置插入 + 目录可能重组 |
| 页内紧凑性 | 有碎片（ItemId 与数据分离） | 物理紧凑，页满即分裂 |
| 删除 | 置 ItemId 状态位（LP_DEAD，见 Q35），空间延迟回收 | 打标记 + 后台 purge 物理删 |

**PG 方案的隐藏优势**：删除可以「只改 4 字节 ItemId 的状态位」而不动数据区——这正是 Q35/Q36「索引项只标记不删」的物理基础；InnoDB 的删除也打标记，但记录本体占据物理顺序位置，purge 要维护链。

一句话：**InnoDB 的页是「物理有序 + 逻辑链」，PG 的页是「逻辑有序（ItemId）+ 物理随意」——PG 用一点空间碎片换来了 O(log n) 纯二分和廉价的删除标记。**

<a id="q18"></a>

## Q18：页分裂怎么发生？fillfactor、右插入 fastpath、树高估算

**问题：** 顺序插入（自增主键）和随机插入（UUID）在 PG B-tree 里的分裂行为有什么不同？千万行表树多高？

**答案：**

**分裂的基本动作**：页满 → `_bt_split`：新页加入，旧页条目按分裂点一分为二，上层插入下行指针（必要时逐层向上分裂）。

**分裂点的选择（对照 InnoDB 的「中间分裂 vs 尾部追加」）：**

```text
① 右插入 fastpath: 新键 ≥ 当前页 high key 且本页是【最右叶页】
   → 按 ~100:0 分裂(旧页留原样, 新键几乎全进新页)
   → 自增主键/时间戳追加写: 永远填满旧页再开新页, 空间利用率最高, 无碎片
   ← 与 InnoDB "最右插入不分裂原地续写" 异曲同工

② 其余情况: 50:50 中点分裂, 新键插两边都可能 → 各留一半空间
   → UUID 随机写: 页利用率掉到 ~70%, 体积膨胀, 写放大明显

③ PG13+ 分裂点优化: 插入点靠右时选择更靠右的分裂点, 减少跨页来回
```

**fillfactor 的作用位置**：建索引时叶页装到 fillfactor%（默认 90）就分裂；fillfactor 越低，后续非 HOT 更新插入越有页内空间（Q34）。

**树高估算（对照 InnoDB「3 层查 2000 万行」）：**

```text
PG 8KB 页, int8 键:
  internal 项 ≈ 4B ItemId + 8B 元组头 + 8B 键 + 6B 下行指针 ≈ 26B → 每页 ~300 叉
  leaf 项     ≈ 同款 + ctid(本身就是行指针)                      → 每叶 ~300 行

  1000 万行: 300 × 300 × 111 ≈ 3 层(根+中间+叶) → 点查 3 次页访问(再乘回表 1 次)
  1 亿行:    300 × 300 × 300 × 3.7 ≈ 4 层
```

注意 PG 回堆那一步**不是树**（一次页访问），所以「索引树高 + 1 次堆访问」是点查的总账；InnoDB 是「二级树高 + 主键树高」两棵树的账。**宽度上 InnoDB 省一层，PG 用堆访问扳回——两家点查总 IO 量级相当。**

<a id="q19"></a>

## Q19：PG B-tree 与 InnoDB B+tree 全维度对照

**问题：** 把两家的 B 树放一张表里，从页到 MVCC 全面对照。

**答案：**

| 维度 | PostgreSQL B-tree | InnoDB B+tree |
|---|---|---|
| 页大小 | 8KB（BLCKSZ，编译期定） | 16KB（innodb_page_size） |
| 表数据组织 | 堆，与索引分离 | 主键聚簇，叶子=整行 |
| 叶子内容 | key + ctid（6B 物理地址） | 聚簇: 整行；二级: key + 主键值 |
| 回表路径 | 直接跳堆页（1 次访问） | 回主键树（再下 3~4 层） |
| 页内查找 | ItemId 数组直接二分 | 稀疏目录二分 + next 链短扫 |
| 页间导航 | btpo_prev/btpo_next 双链 | FileHeader 前/后页指针双链 |
| 边界哨兵 | high key（最右页无 high key） | Infimum / Supremum 哨兵行 |
| 右插入优化 | 最右叶 fastpath ~100:0 分裂 | 最右插入原地续写不分裂 |
| 随机写分裂 | 50:50（PG13+ 智能分裂点） | 随机插入中点分裂，利用率 ~70% |
| 索引项 MVCC | 无版本头；死项靠 LP_DEAD 标记 + VACUUM 清 | undo 版本链；二级索引项带 trx_id 回滚判断 |
| 更新索引维护 | 非 HOT: 全部索引重登记 | 仅 key 变的索引；change buffer 可缓交 |
| 并发控制 | Lehman-Yao：扫描基本无锁页，move right | 树 latch + MTR mini-transaction |
| 单项上限 | ~2704B（8KB÷3） | ~3072B（16KB÷4 相关） |
| 崩溃恢复 | WAL 全覆盖（hash 索引 PG10 起才写 WAL） | WAL + doublewrite |

**一张记忆图：**

```text
        InnoDB                       PG
   ┌───────────────┐         ┌───────────────┐
   │ 聚簇树(=表)    │         │ 堆(无序)       │ ← ctid 直接命中
   │  └ 二级树 ×N  │         │  └ 索引树 ×N   │ ← key+ctid
   │  回表=再下一棵树│         │  回表=跳一次页  │
   └───────────────┘         └───────────────┘
     写: 逻辑指针, 键不变不修    写: 物理指针, 搬家必登记
     读: 两棵树的账             读: 一棵树+1 页的账
```

## 速查卡

```text
问: PG 页多大? 里面有什么?        → 8KB; PageHeader(24B)+ItemId数组+元组区+special(16B 兄弟链/层级)
问: 索引项里存什么?               → 8B头+键+6B ctid; internal 页同结构但 ctid 字段是子页号
问: metapage 在哪? 存什么?        → 块0; magic/版本/根块号/层级/快速根
问: high key 是什么?              → 每页(非最右)右边界上界; 查询键超过它就 move right 跳下页
问: 页内怎么二分?                 → ItemId 数组本身有序, _bt_binsrch 直接二分; 无需 InnoDB 式稀疏目录
问: 自增键插入为什么友好?         → 最右叶 fastpath ~100:0 分裂; UUID 随机写 50:50 利用率掉到 70%
问: 单键上限多少? 为什么?         → ~2704B = 8KB/3; 保证最坏情况一页装得下一项; 超长用表达式索引
问: 千万行树多高?                 → int8 键每页 ~300 叉 → 3~4 层; 点查 = 树高 + 1 次堆页访问
问: 与 InnoDB 最核心的差异?       → 堆 vs 聚簇、物理指针 vs 逻辑指针; 由此派生回表/HOT/写放大全部差异
```


---

# 五、扫描方式与 EXPLAIN 详解（Index Scan / Index Only Scan / Bitmap Scan）

> 对应 MySQL 笔记的「EXPLAIN 详解 + 覆盖索引 + Index Merge + MRR」三合一。PG 的执行计划是**树形**的，节点即算子，读法与 MySQL 的表格截然不同。

<a id="q20"></a>

## Q20：EXPLAIN 怎么读？（cost / rows / width、EXPLAIN ANALYZE、BUFFERS）

**问题：** PG 的 EXPLAIN 输出为什么是一棵树？cost 两个数字、rows、width 各是什么？EXPLAIN ANALYZE 和 BUFFERS 加不加？

**答案：**

**普通 EXPLAIN（只估算，不执行）：**

```text
EXPLAIN SELECT * FROM orders WHERE user_id = 42;
                        QUERY PLAN
--------------------------------------------------------------
 Index Scan using idx_orders_user on orders
   (cost=0.43..8.45 rows=2 width=68)
   Index Cond: (user_id = 42)
```

| 字段 | 含义 | 类比 MySQL |
|---|---|---|
| 节点名（树缩进） | 算子类型，**最内层先执行**；缩进=嵌套 | select_type + Extra 合体 |
| `cost=0.43..8.45` | **startup cost（吐出第一行的代价）.. total cost（吐完全部的代价）** | cost 列 |
| `rows` | 预估返回行数（来自 pg_statistic，可能失真） | rows 列 |
| `width` | 平均每行字节数 | —（MySQL 无此列） |
| `Index Cond` | 用索引定位的条件（真正的下推） | key_len + type 的证据 |
| `Filter` | 取回后再过滤的条件（残留谓词） | Using where |

**cost 的口径**（对照 MySQL 的成本模型）：以 `seq_page_cost=1` 为单位，`random_page_cost=4`、`cpu_tuple_cost=0.01`、`cpu_index_tuple_cost=0.005`、`cpu_operator_cost=0.0025`。cost 只用于**计划间比较**，不是毫秒。

**EXPLAIN ANALYZE：真执行 + 每节点挂实际数据（对应 MySQL 同名特性）：**

```text
EXPLAIN ANALYZE SELECT * FROM orders WHERE user_id = 42;
Index Scan using idx_orders_user on orders
  (cost=0.43..8.45 rows=2 width=68)
  (actual time=0.031..0.048 rows=2 loops=1)
  Index Cond: (user_id = 42)
  Buffers: shared hit=4
```

```text
读法三步:
① actual time=首行耗时..全行耗时(ms); rows=真实行数; loops=本节点执行次数
   总行数 = rows × loops   ← loops>1 时最容易读错(嵌套循环内层)
② 预估 rows 与 actual rows 差几个数量级 = 统计过期 → ANALYZE
③ 瓶颈 = actual time 增量最大的节点
```

**BUFFERS：加 `EXPLAIN (ANALYZE, BUFFERS)` 显示每节点读页数**——`shared hit`（缓存命中）/ `read`（读盘）/ `written`（写盘/脏页），是判断「这计划贵在 IO 还是 CPU」的直接证据（对应 MySQL 世界的 Handler_* 计数器地位）。

**三条使用红线（与 MySQL 版一致）：**

1. EXPLAIN ANALYZE **真执行**——SELECT 随便跑；INSERT/UPDATE/DELETE 会被真执行，看 DML 计划用 `EXPLAIN` 或包在 `BEGIN; ... ROLLBACK;` 里
2. 一次跑一次真实查询，生产重查询慎用（可用 `ANALYZE false`… 即 `EXPLAIN (ANALYZE, TIMING OFF)` 省掉计时开销）
3. 报告不含网络传输与客户端开销

<a id="q21"></a>

## Q21：Index Scan：逐行回表的精确定位（代价构成）

**问题：** Index Scan 是怎么执行的？为什么「几千行」是它的天花板？对应 MySQL 的哪个 type？

**答案：**

**执行流程（对照 ICP 笔记的引擎走位）：**

```text
① 从根下钻到叶(_bt_search), 页内二分定位起点(_bt_binsrch)
② 逐项取出 (key, ctid), 逐项回堆取行(index_getnext)
   → 每行都过可见性判断(堆上的 MVCC 检查)
③ 需要时顺 btpo_next 滑到下一叶(范围扫描)
④ Index Cond 在索引层判掉; 不在索引里的列留在上层 Filter
```

**关键认知——PG 没有 ICP 这回事，因为条件过滤天然就在索引扫描层**：MySQL 5.6 之前要专门加 ICP 优化把条件下推到引擎层；PG 的执行器里「Index Cond」与「Filter」就是同一个扫描节点的两个过滤位置，不存在跨进程边界。EXPLAIN 里区分两者即可（对应关系：Index Cond ≈ 走 key_len 的定位条件，Filter ≈ Using where）。

**代价构成（优化器 `cost_index`，selfuncs.c）**：

```text
Index Scan 总代价 ≈ 索引页访问(顺序/混合) + 回表页访问 + CPU(每索引项/每行/每操作符)

回表是关键项:
  ctid 访问堆页的随机性由 correlation 决定(Q41):
    correlation ≈ ±1 → 按顺序页估(便宜)   → 大范围也敢走 Index Scan
    correlation ≈ 0  → 按随机页估(×random_page_cost=4) → 几千行就比全表扫贵
```

**适用边界**：返回行数少（点查/高选择性）→ Index Scan 王者；行数中等且分散 → 优化器转 Bitmap Scan；占比高（>5%~10%）→ 直接 Seq Scan。

对应 MySQL：`type = ref/range` + 高 `filtered` 的场景。

<a id="q22"></a>

## Q22：Index Only Scan：为什么依赖 visibility map？Heap Fetches 是什么？

**问题：** 查询列全在索引里就是 Index Only Scan 吗？为什么明明「只用索引」，统计里还有 Heap Fetches？

**答案：**

**条件有两个，缺一不可：**

```text
① SELECT/WHERE/ORDER BY 涉及的列 ⊆ 索引列(含 INCLUDE 列)
   ← 对应 MySQL 的覆盖索引; INCLUDE 是 PG11+ 的专门语法(Q28)

② 被访问的堆页在 visibility map 里标记为 all-visible
   ← PG 特有! MySQL 没有这一层依赖
```

**为什么需要 visibility map（VM）**：索引项没有版本信息（Q14），而 MVCC 的可见性判断依赖堆上的 xmin/xmax。「只用索引」出结果，必须先保证**该页所有行对所有事务可见**——这个标记存在堆的 `_vm` fork 里（每页 2 个位：all-visible、all-frozen），**只由 VACUUM/autovacuum 设置**。

```text
Index Only Scan 流程:
  页 all-visible → 直接吐索引里的值, 零堆访问        ← 理想态
  页 非 all-visible → 回堆逐行判可见性                ← 退化为"带缓存的回表"

EXPLAIN (ANALYZE) 里的证据:
  Index Only Scan using idx_user_created on orders
    (actual time=0.02..12.34 rows=5000 loops=1)
    Index Cond: (user_id = 42)
    Heap Fetches: 0        ← 实际回堆次数; 新写入多的表这个数字巨大
```

**工程含义（PG 特有的运维坑）：**

- 刚灌完数据/频繁更新的表：页几乎不可能 all-visible → Index Only Scan 名存实亡，Heap Fetches ≈ 全表
- **VM 的更新频率 = autovacuum 频率**：读多写少的表要防 autovacuum 被关掉/饿死，否则覆盖索引查询悄悄变慢
- 顺带：VM 还被 VACUUM 用来跳页（all-visible 的页不用再扫死元组）

对照 MySQL：覆盖索引只要求「列在索引里」一个条件；PG 多了「页都要被 VACUUM 盖过章」——**覆盖索引在 PG 的性能稳定性与 vacuum 策略绑定。**


<a id="q23"></a>

## Q23：Bitmap Scan：多索引 AND/OR 怎么合？lossy 位图与 work_mem

**问题：** Bitmap Scan 三件套（Bitmap Index Scan → BitmapAnd/BitmapOr → Bitmap Heap Scan）是怎么协作的？「lossy」是什么？

**答案：**

**执行模型：先扫索引攒行号，再按物理序批量回堆**——两阶段解耦：

```text
① Bitmap Index Scan:  扫索引, 把命中的 ctid 装进内存位图(每堆页 1 位/1 行)
② BitmapAnd / BitmapOr: 多个索引的位图做交/并       ← 对应 MySQL index_merge
③ Bitmap Heap Scan:   按块号升序访问堆页(顺序 IO!)
   → 页内逐行判断 Recheck Cond(位图粗筛后复核)
```

**EXPLAIN 实例（OR 双索引）：**

```text
EXPLAIN SELECT * FROM orders
WHERE user_id = 42 OR amount > 990;

Bitmap Heap Scan on orders  (cost=8.62..24.10 rows=6 width=68)
  Recheck Cond: ((user_id = 42) OR (amount > 990))
  Heap Blocks: exact=5
  ->  BitmapOr  (cost=8.62..8.62 rows=6 width=0)
        ->  Bitmap Index Scan on idx_orders_user
              (cost=0.00..4.31 rows=2)  Index Cond: (user_id = 42)
        ->  Bitmap Index Scan on idx_orders_amount
              (cost=0.00..4.31 rows=4)  Index Cond: (amount > 990)
```

**对照 MySQL**：OR 走两棵单列索引在 MySQL 是 index_merge/union（兜底，常不如复合索引）；在 PG 是**优化器的常规选项**，实现成熟、与随机 IO 成本模型整合——这是「OR 失效」话题在 PG 大幅弱化的原因（Q44/Q45）。AND 双条件同理用 BitmapAnd（两个索引各扫一遍求交）。

**lossy（有损位图）：位图装不下时的降级**

```text
位图两种形态:
  exact:  每行记 1 位 → 精确
  lossy:  每页只记 1 位("这页里可能有") → 回堆后必须逐行 Recheck

预算 = work_mem(每个位图节点独享)
超出 → 转 lossy: Heap Blocks: exact=1024 lossy=2048
   ↑ EXPLAIN ANALYZE 里看这个分布, lossy 占比高 = work_mem 不够
```

**Bitmap Scan vs Index Scan vs MySQL MRR：**

| | Index Scan | Bitmap Scan | MySQL MRR |
|---|---|---|---|
| 回表时机 | 每行立刻回 | 攒位图后统一回 | 攒 id 缓冲后统一回 |
| 回表顺序 | 索引序（随机跳页） | **堆物理序**（顺序页） | id 排序后回（≈物理序） |
| 输出顺序 | 索引序（可免 ORDER BY） | 无序（丢失索引序！） | 主键序 |
| 开关 | 默认 | 优化器自动选 | 需 optimizer_switch 且默认保守 |

注意 **Bitmap Scan 放弃了输出有序性**——`ORDER BY 索引列` 的查询优化器不会选它（排序是正确性需求）。这是它与 Index Scan 的核心分工。

一句话：**Bitmap Scan = 「索引负责选行，堆负责顺序读」：用一次位图内存开销，把中等规模随机回表变成物理顺序扫描，顺带免费获得了多索引 AND/OR 合并能力。**

<a id="q24"></a>

## Q24：三种扫描方式怎么选？优化器决策的直觉

**问题：** 一句话给不出「什么时候用什么扫描」，那优化器的决策直觉是什么？怎么人工复核？

**答案：**

**决策轴是「命中行数 × 行在堆里的分散度 × 是否要求输出序」：**

```text
命中行数(对数轴)
  几行        → Index Scan(定位+逐行回表, 随机 IO 少到可忽略)
  几十~几万   → 看分散度:
                ctid 集中(高 correlation) → Index Scan 仍优
                ctid 分散(correlation≈0)  → Bitmap Scan(顺序回堆扳回)
  全表大头    → Seq Scan(顺序读 + 并行, 没什么可优化)
要求输出按索引序(ORDER BY 索引列)
  → 只能 Index Scan(Bitmap 丢序, 要额外 Sort)
```

**复核工具箱：**

```sql
EXPLAIN (ANALYZE, BUFFERS) SELECT ...;   -- 实际耗时 + 页访问分布
-- Index Scan 偏贵: Buffers read 高 → correlation 低, 回表随机
-- Bitmap lossy 高:  work_mem 不够
-- 预估 rows 偏差大: 统计过期 → ANALYZE

-- 看列的物理相关性(选型依据)
SELECT correlation FROM pg_stats
WHERE tablename='orders' AND attname='created_at';

-- 强制实验: 关掉某种扫描做对照(会话级)
SET enable_bitmapscan = off;
SET enable_indexscan  = off;
-- (这些 GUC 只用于诊断, 生产不要全局关——它们不是禁令, 是把代价改大)
```

**对应 MySQL 访问类型速查：**

| PG 计划节点 | ≈ MySQL type/Extra |
|---|---|
| Index Scan | ref / range |
| Index Only Scan | ref/range + Using index |
| Bitmap Heap Scan（单索引） | range + Using MRR（常态版） |
| BitmapAnd/BitmapOr | index_merge( intersection/union ) |
| Seq Scan | ALL |
| TID Scan | const（按 ctid 点查） |
| Sort 节点 | Using filesort |

一句话：**优化器的直觉 = 少行精确走索引、中行分散走位图、大比例全表扫；输出序要求是「Index Scan 专属特权」。人工复核只看三样：预估 vs 实际行数、Buffers 分布、是否意外多了 Sort。**

## 速查卡

```text
问: EXPLAIN 不执行会怎样?          → 只估不跑; ANALYZE 版真执行, DML 慎用(包事务 ROLLBACK)
问: cost=0.43..8.45 什么意思?      → 吐第一行代价..吐完全部代价; 单位是 seq_page_cost=1, 只用于计划比较
问: Index Cond 和 Filter 区别?     → 前者索引层定位/下推; 后者取回后再过滤(≈Using where)
问: PG 有 ICP 吗?                  → 不需要; 单层执行器里条件下推是天然的
问: Index Only Scan 两个前提?      → 列全在索引里 + 页 all-visible(VM 由 VACUUM 盖章); 盯 Heap Fetches
问: 为什么覆盖索引还回堆?          → 索引无版本信息, 非 all-visible 页必须回堆判可见性
问: Bitmap Scan 三件套?            → Bitmap Index Scan → BitmapAnd/Or → Bitmap Heap Scan(物理序回堆)
问: lossy 是什么?                  → work_mem 不够时位图按页记; 回堆必须逐行 Recheck
问: OR 能走索引吗?                 → 通常能: BitmapOr 双索引求并; 对比 MySQL index_merge 是兜底
问: Bitmap Scan 的代价?            → 丢输出序; ORDER BY 索引列时不选它
问: 三种扫描怎么选?                → 少行 Index Scan; 中行分散 Bitmap; 大头 Seq; 要序只能 Index Scan
```


---

# 六、索引特性清单（唯一 / 部分 / 表达式 / INCLUDE / 并发创建与重建）

> 对应 MySQL 笔记的「函数索引、唯一索引、Online DDL、降序索引」四题合一。PG 这边特性更老、更细，版本号是考点。

<a id="q25"></a>

## Q25：唯一索引与 NULLS NOT DISTINCT（PG15）：NULL 到底允不允许重复？

**问题：** 唯一索引列里能插多个 NULL 吗？PG15 的 NULLS NOT DISTINCT 改了什么？与 MySQL 行为一致吗？

**答案：**

**SQL 标准与默认行为：NULL ≠ NULL，所以默认唯一索引对 NULL 不去重**——这一点 PG 与 MySQL 完全一致：

```sql
CREATE TABLE t (email text UNIQUE);
INSERT INTO t VALUES ('a@x.com'), (NULL), (NULL);   -- 三个 NULL 也能插进去
-- UNIQUE 约束等价于 CREATE UNIQUE INDEX ... (默认 NULLS DISTINCT)
```

**PG15 引入 `NULLS NOT DISTINCT`，让 NULL 也参与查重：**

```sql
-- PG15+: NULL 也算重复(业务上"邮箱必须全局唯一且不能有第二个空")
CREATE UNIQUE INDEX ON t (email) NULLS NOT DISTINCT;

-- 表约束写法同样支持
CREATE TABLE t (email text UNIQUE NULLS NOT DISTINCT);

-- 旧行为显式写法(默认值)
CREATE UNIQUE INDEX ON t (email) NULLS DISTINCT;
```

| | NULLS DISTINCT（默认，PG 全版本） | NULLS NOT DISTINCT（PG15+） |
|---|---|---|
| 语义 | NULL 之间互不相等 | NULL 视为相等 |
| 多个 NULL | 允许 | 只允许一个 |
| 典型场景 | 多租户「同租户内唯一」用部分索引实现（见 Q26） | 业务主键不允许空值重复 |
| MySQL 对照 | 唯一索引允许多 NULL（一致） | MySQL 无此语法（要靠触发器/应用层兜底） |

**其他唯一索引要点：**

- 唯一性由 B-tree 在插入时**查重保证**（`_bt_check_unique`）——这也是唯一索引只有 B-tree 能做的原因（需要有序定位）
- 复合唯一 `(a,b)` 就是一棵「先 a 后 b」的最左前缀树：`WHERE a=1` 可走，单查 b 不行（同 MySQL）
- 冲突处理：`INSERT ... ON CONFLICT (col) DO UPDATE`（UPSERT）依赖唯一索引判定冲突——这是 PG 生态里唯一索引的最高频用途

<a id="q26"></a>

## Q26：部分索引 partial index：只索引「关心的行」

**问题：** 什么是部分索引？为什么它是 PG 索引设计里性价比最高的武器？使用时最大的坑是什么？

**答案：**

`CREATE INDEX ... WHERE 谓词`：**只把满足谓词的行收进索引**。索引变小 → 树更矮、写入更少、膨胀更慢。

```sql
-- ① 状态类: 99% 的查询只关心"未完成"的行
CREATE INDEX idx_orders_active ON orders (created_at)
WHERE status NOT IN ('done', 'cancelled');
SELECT * FROM orders WHERE status = 'pending' AND created_at > now() - '1 day';

-- ② 软删除: 已删除的行永远不查
CREATE INDEX idx_users_email ON users (email) WHERE deleted_at IS NULL;

-- ③ 热数据: 只索引最近数据, 老数据走 BRIN/全表
CREATE INDEX idx_events_recent ON events (user_id) WHERE created_at > '2026-01-01';

-- ④ 部分唯一索引 = "条件唯一约束"(杀手级用法)
CREATE UNIQUE INDEX ON orders (tenant_id, order_no) WHERE tenant_id = 5;
-- 租户 5 内 order_no 唯一, 其他租户不受限 —— MySQL 只能靠应用层
```

**最大的坑：优化器要求「查询谓词必须蕴含索引谓词」**。索引谓词是建索引时的承诺——只有当优化器能**从查询条件数学上推出「要查的行一定满足索引谓词」**时才会用它：

```text
索引 WHERE status = 'pending'
  ✅ WHERE status = 'pending' AND ...        完全一致
  ❌ WHERE status IN ('pending','paid')      推不出(含 paid, 不在索引里)
  ❌ WHERE status = 'pending'::text          语义同但写法怪 → 计划器推理有限
  ⚠️ WHERE status <> 'done'                  推不出
实践: 查询里的谓词写得和索引谓词【一字不差】最稳; 部分索引失效是静默的(直接全表扫)
```

**评估工具**：建之前先看比例——

```sql
SELECT count(*) FILTER (WHERE status='pending')::float / count(*) AS active_ratio FROM orders;
-- 占比 <10% 时部分索引收益最大(体积与写入都省 90%)
```

一句话：**部分索引 = 「索引的世界里也做裁剪」：唯一约束的WHERE 版（条件唯一）是 MySQL 没有的能力；代价是谓词匹配的脆弱性——查询必须显式带上同样的条件。**

<a id="q27"></a>

## Q27：表达式索引：lower(col) 的正统解法（IMMUTABLE 红线、模拟前缀索引）

**问题：** `WHERE lower(email) = ...` 不走普通索引，怎么办？PG 的表达式索引与 MySQL 8.0 的函数索引有何异同？

**答案：**

```sql
-- 建法: 索引列位置直接写表达式(可多列混合)
CREATE INDEX idx_users_email_lower ON users (lower(email));

-- 查询必须写出【语法树等价】的表达式
WHERE lower(email) = 'a@x.com'      -- ✅ 走索引
WHERE email = 'a@x.com'             -- ❌ 不走(这是另一个索引该干的事)
WHERE lower(email) || '' = ...      -- ❌ 不走(表达式不等价)
```

**匹配规则的本质**：优化器做的是**表达式级精确匹配**——查询里的表达式解析后与索引定义的表达式逐字等价才认。所以「函数包裹列导致索引失效」在 PG 的正统解法就是把**同一个表达式**建成索引（MySQL 8.0.13 的函数索引是抄的这条路，PG 从 7.x 时代就有）。

**IMMUTABLE 红线（PG 特有考点）：** 索引存的是表达式输出，表达式必须对相同输入永远产出相同结果：

```sql
CREATE INDEX ON t (to_char(created_at, 'YYYY-MM'));
-- ERROR: functions in index expression must be marked IMMUTABLE
-- to_char 带时区/区域设置语义 → 非 IMMUTABLE

-- 正统替代: 按"月范围"建普通索引 + 范围查询
CREATE INDEX ON t (created_at);
WHERE created_at >= '2026-12-01' AND created_at < '2027-01-01'
-- (对应 MySQL DATE(col) 失效题的 PG 版答案: 永远优先改写为范围谓词)
```

**两个高频用途：**

1. **模拟前缀索引**（PG 无 `INDEX(col(N))` 语法，见 Q16）：`CREATE INDEX ON t (left(url, 64));`——查询写 `WHERE left(url,64) = '...'`，候选集近似后回行复核完整值，语义与 MySQL 前缀索引一致
2. **JSON 字段直查**：`CREATE INDEX ON t ((data->>'status'));`——查询 `WHERE data->>'status' = 'A'` 直接命中（不用 GIN 全家桶，适合只有一两个固定字段的场景）

一句话：**表达式索引的纪律 = 「建什么查什么、表达式 IMMUTABLE」；它是 PG 对「函数运算失效」的一等公民解法，比 MySQL 的函数索引早了十几年。**


<a id="q28"></a>

## Q28：INCLUDE 覆盖列（PG11+）：覆盖索引的正确姿势

**问题：** 想要覆盖索引（Index Only Scan），把列塞进索引键和放进 INCLUDE 有什么区别？

**答案：**

```sql
-- 旧姿势(PG11 前): 覆盖列混进键里
CREATE INDEX ON orders (user_id, created_at, status);

-- 新姿势(PG11+): 搜索列与覆盖列分开
CREATE INDEX idx_orders_user ON orders (user_id) INCLUDE (status, amount);
```

**三重区别（INCLUDE 的存在理由）：**

| | 列进键 `(user_id, status)` | 列进 INCLUDE `(user_id) INCLUDE (status)` |
|---|---|---|
| 可否用于定位/范围 | ✅ status 也参与最左前缀 | ❌ 只能按 user_id 定位 |
| 唯一约束语义 | 唯一性覆盖 status（往往不想要） | **唯一性只看键列**：`UNIQUE (tenant_id, order_no) INCLUDE (amount)` 保证 tenant+order_no 唯一，amount 只是搭车覆盖 |
| 叶项体积 | 同样存（两种都存全列） | 同样存 |
| B-tree 语义纯度 | 键=排序序，混入业务列后序被拉宽 | 键保持最小定位面，覆盖列纯存数据 |

```text
执行计划证据:
Index Only Scan using idx_orders_user on orders
  (cost=0.43..8.45 rows=2 width=68)
  Index Cond: (user_id = 42)
  → status/amount 不出现在 Cond 里(不可搜索), 但已被覆盖(可免回表)
  → 前提仍是页 all-visible(Heap Fetches, 见 Q22)
```

**与 MySQL 的对照**：InnoDB 二级索引叶子天然附赠主键——`SELECT id FROM t WHERE country='US'` 白拿覆盖；PG 索引叶子只有键 + ctid，**每个覆盖列都要显式声明**（键或 INCLUDE）。这是「逻辑指针自带覆盖」vs「物理指针需要声明覆盖」的又一分支。

**边界**：INCLUDE 列计入 32 列上限；只有 B-tree 支持 INCLUDE（GiST 有自己的 INCLUDE（PG14+）但语义不同，GIN/BRIN 无）。

一句话：**INCLUDE = 「定位面与覆盖面解耦」：键管查找与唯一性，INCLUDE 管免回表——覆盖索引从此不用再污染索引序。**

<a id="q29"></a>

## Q29：CREATE INDEX CONCURRENTLY：大表加索引不锁写的原理与坑

**问题：** 普通 CREATE INDEX 会拿 ACCESS EXCLUSIVE 锁堵死读写；CIC 怎么做到不阻塞 DML？它慢在哪、失败会怎样？

**答案：**

**先看普通建索引的锁**：需要 ACCESS EXCLUSIVE（表级最高锁）——读写全堵。大表几小时建不完 = 全站停摆，不可接受。

**CIC（CREATE INDEX CONCURRENTLY）的分阶段协议：**

```text
① 在 catalog 里登记索引(indisvalid=false), 从此刻起【写入开始双写】(维护它)
② 第一遍全表扫描: 用一个固定快照把已有数据建进索引
③ 等待: 等所有"可能引用旧快照"的事务结束(保证没人再看不见这个索引)
④ 第二遍全表扫描: 补建 ②~④ 期间新写入的条目(双写兜不住的部分)
⑤ 再次等待同类事务 → 置 indisvalid=true, 优化器开始可用

锁: SHARE UPDATE EXCLUSIVE —— 阻塞其他 DDL, 不阻塞 SELECT/DML
代价: 表扫两遍 + 建索引期间所有写操作顺带维护半成品索引(写入变慢)
限制: 不能在事务块/函数里执行
```

**三个必考的坑：**

1. **失败残留 INVALID 索引**：中途报错（唯一冲突、锁等待超时、被取消）→ 留下 `indisvalid=false` 的半成品——**它仍在被每次写入维护**（纯浪费），优化器却不使用。必须清理：
```sql
SELECT indexrelid::regclass FROM pg_index WHERE NOT indisvalid;
DROP INDEX CONCURRENTLY 半成品名;   -- 然后重试 CIC
```
2. **长事务卡死 CIC**（对应 MySQL 的 MDL 事故）：③/⑤ 的等待以「事务快照」为界——一个 `idle in transaction` 的连接能让 CIC 永远等下去。上线前先清查：`SELECT pid, state, xact_start FROM pg_stat_activity WHERE state='idle in transaction';`
3. **比普通建索引慢数倍**：两遍扫描 + 双写开销，且与写入负载互相拖累——它是「不堵业务」换「更久更重」，不是免费

一句话：**CIC 的本质是「两遍扫描 + 写入双维护 + 两次等快照」的乐观并发协议：用 2~3 倍时长和写入减速，换 DML 全程可用；失败要人工清 INVALID。**

<a id="q30"></a>

## Q30：REINDEX CONCURRENTLY（PG12+）与索引重建策略选型

**问题：** 索引膨胀了要重建，`REINDEX` 会拿排他锁——PG12 之后有哪些选择？各适合什么场景？

**答案：**

**四条重建路径对比：**

| 方式 | 锁 | 适用 | 备注 |
|---|---|---|---|
| `REINDEX INDEX idx;` | ACCESS EXCLUSIVE | 小表/维护窗口 | 最快最简单，生产大表别用 |
| `REINDEX INDEX CONCURRENTLY idx;`（PG12+） | 不阻塞 DML | 生产大表消膨胀 | 失败残留 `_ccold` 后缀旧索引需手工清 |
| `CREATE INDEX CONCURRENTLY 新名` + 原子换名 + 删旧 | 不阻塞 | 任意版本（PG12 前唯一选择） | 唯一索引换名瞬间有竞态窗口 |
| `pg_repack` 扩展 | 基本不阻塞 | 表+索引一起重排 | 触发器捕获增量，交换瞬间短暂锁 |

```sql
-- PG12+ 标准动作
REINDEX INDEX CONCURRENTLY idx_orders_user;
-- 过程: 建 _ccnew 临时索引 → 校验 → 原子换名 → 删旧索引
-- 失败残留: _ccnew(半成品) 或 _ccold(旧索引未删) → 查 pg_index/关系列表后清理
```

**重建时机判断（配合第 8 部分）：**

```text
① bloat 实测超标(pgstattuple, 见 Q38): 叶页密度远低于 fillfactor
② CIC 升级红利: 跨版本升级后老索引 btm_version 停在旧版
   (PG13 的 deduplication 需要 btree version 4 —— 老 REINDEX 一次才能享受, 见 Q32)
③ 大批量删除/更新后: 死项已回收但页仍稀疏
```

一句话：**重建策略一句话：PG12+ 优先 `REINDEX INDEX CONCURRENTLY`；PG12 前用「CIC 新索引 + 换名」；要表和索引一起治，上 pg_repack——排他锁版 REINDEX 只属于维护窗口。**

<a id="q31"></a>

## Q31：排序自由度：ASC/DESC/NULLS FIRST/LAST 与 pattern ops（LIKE 前缀）

**问题：** MySQL 8.0 才有降序索引，PG 呢？`ORDER BY a ASC, b DESC` 怎么免排序？LIKE 前缀查询对索引 collation 有什么要求？

**答案：**

**PG 的 B-tree 从远古就支持列级方向与 NULL 排布**（这是 B-tree 比较语义的一部分，不是语法糖）：

```sql
CREATE INDEX idx ON orders (score DESC, id DESC NULLS LAST);
-- 每列独立 ASC/DESC + NULLS FIRST/LAST 四选一

-- 排行榜场景(Q46 同款): 索引序 = 排序需求, 零 Sort 节点
SELECT * FROM orders ORDER BY score DESC, id DESC LIMIT 100;

-- MySQL 8.0 前只能 (score,id) 双升序 + filesort; PG 一直一步到位
-- 默认规则: ASC 时 NULLS LAST、DESC 时 NULLS FIRST —— 与 ORDER BY 默认一致, 通常无需显式
```

索引序与 ORDER BY 的匹配规则与 MySQL 一致（访问路径的有序性）：等值列截断后剩余前缀有序、方向必须逐列对齐、混合方向要靠列级 DESC。

**pattern ops：LIKE 前缀的 collation 陷阱（对应 MySQL 的 collation 隐式转换话题）：**

```text
LIKE 'abc%' 需要"按字节序"定位区间起点;
但默认 collation(zh_CN.UTF-8/en_US.UTF-8 等 libc 排序)不是字节序!
→ 普通 btree 索引无法直接服务 LIKE 前缀

三种解法:
① 建索引时指定 pattern 操作符类:
   CREATE INDEX ON t (name text_pattern_ops);      -- varchar 用 varchar_pattern_ops
② 列本身用 C collation: name text COLLATE "C"      (该列所有比较都按字节序)
③ 数据库级 COLLATE "C"(建库时定, 影响面大, 慎选)

LIKE '%abc' / '%abc%' 三种解法都救不了(后缀无序) → pg_trgm GIN(Q44)
```

一句话：**PG 的排序能力是「索引键定义的一部分」（列级方向 + NULL 排布），比 MySQL 的降序索引早十年；而 LIKE 前缀要看 collation 是否字节序——这是 PG 版的「字符集排序规则陷阱」。**

## 速查卡

```text
问: 唯一索引允许多个 NULL 吗?      → 默认允许(NULLS DISTINCT, 与 MySQL 一致); PG15+ 可 NULLS NOT DISTINCT
问: 部分索引是什么?                → CREATE INDEX ... WHERE 谓词; 只索引关心的行; 条件唯一约束的杀手锏
问: 部分索引最大的坑?              → 查询谓词必须蕴含索引谓词, 匹配是数学蕴含判断; 不匹配静默全表扫
问: 表达式索引要求?                → 表达式 IMMUTABLE; 查询表达式必须语法树等价; to_char 等非 IMMUTABLE 建不了
问: 模拟前缀索引怎么做?            → CREATE INDEX ON t (left(col,64)); 查询写同款 left(col,64)=...
问: INCLUDE 与进键的区别?          → INCLUDE 不可搜索、不参与唯一性, 只做覆盖(PG11+)
问: CIC 原理?                      → catalog登记→扫一遍→等快照→再扫一遍→再等→valid; 两遍扫描+双写
问: CIC 失败会怎样?                → 留 indisvalid=false 半成品(仍被写入维护!), DROP INDEX CONCURRENTLY 后重试
问: 谁会卡死 CIC?                  → 长事务 / idle in transaction 连接(CIC 要等所有旧快照消失)
问: 大索引在线重建?                → PG12+: REINDEX CONCURRENTLY; 更早: CIC+换名; 表+索引: pg_repack
问: 降序索引?                      → PG 一直支持列级 ASC/DESC/NULLS FIRST/LAST; 排行榜索引一步到位
问: LIKE 'x%' 走不上索引?          → collation 非字节序; 用 text_pattern_ops 或 COLLATE "C"
```


---

# 七、B-tree 工程优化：deduplication 与 bottom-up deletion（为频繁更新的表而生）

> PG13/PG14 连续两年给 B-tree 加了两个「自我瘦身」特性，目标都是同一个敌人：Q6 讲的非 HOT 更新写放大。这一部分是 PG 面试区分「用过」与「读过 release note」的分水岭。

<a id="q32"></a>

## Q32：deduplication 去重（PG13+）：posting list 怎么省空间

**问题：** 非 HOT 更新会往索引里塞大量「key 相同、ctid 不同」的重复项——PG13 怎么治？为什么说升级老版本后必须 REINDEX 才享受得到？

**答案：**

**问题形态**：高频更新表的索引里，同一个 key 会积累几十个版本项：

```text
去重前的叶页:
  (status='A' → ctid(1,7)) (status='A' → ctid(1,88)) (status='A' → ctid(2,3)) ...
  ← 三个条目 = 3 × (8B头+键+6B ctid), 键重复存了三遍

去重后(posting list, 发布列表):
  (status='A' → [ctid(1,7), ctid(1,88), ctid(2,3)])   ← 一个键挂一串行号
```

**机制**：

```text
开关: btree_deduplicate_items = on (PG13+ 默认开)
触发: 插入使页将满时执行 _bt_dedup_pass —— 同键项合并成 posting list 元组
边界: 单个 posting list 尺寸受页限制; 只合并"逻辑上未死"的项
版本: deduplication 需要 btm_version=4 (PG13 新格式)
      ← 跨大版本升级(pg_upgrade)的老索引仍是 version 3: 功能在, 格式不对, 白搭
      ← 必须 REINDEX 一次升级元页版本, 老表迁移清单必记一条
```

**收益与限制：**

| | 效果 |
|---|---|
| 体积 | 重复键多的索引显著变小（版本链场景可省 30%~60%） |
| 页分裂 | 页里能装更多逻辑项 → 分裂减少 → 树更稳 |
| 写放大 | 间接缓解（页不满就不用分裂/去重） |
| 唯一索引 | **基本无效**——唯一索引本来键就不重复（仅并发插入同键的瞬态场景可略沾光） |
| 全唯一键表 | 无效（每个键只有一个 ctid，无「重」可去） |
| 极限 | posting list 太长会拆分；极端重复场景不如「定期 VACUUM+REINDEX」 |

一句话：**deduplication 是「存储层压缩」：把『一个键的多个版本』叠成一个条目挂一串行号——它不减少写入次数，但让同样的写入占更小的树。**

<a id="q33"></a>

## Q33：bottom-up deletion 自底向上删除（PG14+）：插入时顺手清死项（fratricide）

**问题：** VACUUM 清索引是「自顶向下」定期大扫除；PG14 的 bottom-up deletion 为什么能「自底向上」？fratricide 是什么？

**答案：**

**传统清理路径（自顶向下）**：VACUUM 收集死元组 TID → 逐个索引执行 bulk delete（`btbulkdelete`）物理清除。缺点：清理节奏被 VACUUM 调度拖着走，高频更新表的索引在两次 VACUUM 之间就能膨胀出尖刺。

**bottom-up deletion（PG14，`_bt_bottomupdel_pass`）把清理嵌进插入路径：**

```text
触发点: INSERT 一个重复键时, 目标叶页又恰好快满
动作:   在找插入位置的同时, 顺手检查【同键的其他索引项】:
          那些 ctid 指向的堆版本若已死(或将被本事务取代) → 直接标 LP_DEAD/删除
        页没有分裂, 膨胀被掐死在萌芽里 —— "自底向上"指从叶页现场就地解决
代价:   每次重复键插入多做几次堆可见性检查, 换取"永不分裂级"的膨胀控制
```

**为什么这个特性聪明：它精确命中 PG 最疼的场景**——「同一批 key 被高频 UPDATE」（典型：`UPDATE orders SET status=... WHERE id=...` 且 status 有索引）。每个 key 的旧版本项，正是下一个同名 key 插入时最有把握判断生死的项——**垃圾产生的地方，恰是垃圾最好认领的地方**。

**fratricide（兄弟相残）**：开发者文档/邮件列表里对这一动作的戏称——插入 key='A' 时把页上其他 key='A' 的「兄弟」死项一并清掉，一次清理灭掉一窝。与其对应的传统路径叫 **simple deletion**（扫描/清理时顺手标死项，`_bt_simpledel_pass`）。

**两个特性的分工对照（PG13+PG14 组合拳）：**

| | deduplication（PG13） | bottom-up deletion（PG14） |
|---|---|---|
| 手段 | 同键项**合并**（posting list） | 同键死项**清除** |
| 时机 | 页将满时去重 | 重复键插入时顺手 |
| 空间 | 压缩存量 | 阻断增量 |
| 最佳场景 | 键重复但版本还活着的过渡期 | 版本快速生灭的高频更新键 |
| 关系 | 兜底 | 首选（清得掉就不必压缩） |

一句话：**PG14 让 B-tree 学会了「自己扔垃圾」：重复键插入的瞬间，把同键兄弟里的死项就地消灭（fratricide）——高频更新表的索引第一次有了「不靠 VACUUM 也稳住体积」的能力。**

<a id="q34"></a>

## Q34：「版本频繁更新的表」怎么配索引？（组合拳总纲）

**问题：** 一张 5000 万行、每行每天被 UPDATE 数十次的任务表，索引该怎么设计、配置、维护？

**答案：**

**按「预防 → 自愈 → 兜底」三层组合：**

```text
第一层 预防(设计期):
  ① 索引最小化: 只索引真正参与查询/约束的列 —— 每个索引都是非 HOT 更新的一份税(Q6)
  ② 更新列与索引列解耦: 让高频 UPDATE 尽量触发 HOT(Q5)
  ③ fillfactor 预留: CREATE TABLE ... WITH (fillfactor=80) + 索引 WITH (fillfactor=85)
     给页内版本链留位, HOT 成功率与索引分裂都受益
  ④ 大表考虑部分索引(Q26): 只索引活跃行, 冻结行不进树

第二层 自愈(内核特性, PG13+):
  ⑤ deduplication: btree_deduplicate_items=on(默认), 老索引 REINDEX 升 version 4
  ⑥ bottom-up deletion: PG14+ 自动生效(重复键插入触发) —— 这就是它俩的用武之地
  ⑦ autovacuum 调参: 高频更新表收紧触发阈值(单表 override):
     ALTER TABLE t SET (autovacuum_vacuum_scale_factor = 0.02,
                        autovacuum_analyze_scale_factor = 0.02);

第三层 兜底(运维期):
  ⑧ 监控: pgstattuple 看膨胀率(Q38), n_tup_hot_upd/n_tup_upd 看 HOT 比例(Q5)
  ⑨ 定期 REINDEX CONCURRENTLY / pg_repack(Q30)
```

**反模式清单：**

- 给自增主键之外再加一堆「看起来可能有用」的单列索引——PG 更新写放大直接翻倍
- fillfactor=100 的高频更新表——HOT 全灭
- 只升级版本不 REINDEX——PG13 特性全空转
- 用 VACUUM FULL 当日常维护——排他锁事故（用 pg_repack）

一句话：**高频更新表的索引治理 = 「让 HOT 成立」优先，「内核自愈」保底，「定期重建」兜尾——三层里任何一层单独上都治标。**

<a id="q35"></a>

## Q35：kill_prior_tuple：扫描期的 LP_DEAD 标记（索引项「只标记」的另一面）

**问题：** 「索引项删除只是标记不真删」——除了 VACUUM，扫描本身也能标记死项？kill_prior_tuple 是什么？

**答案：**

**索引扫描的顺手机会**：Index Scan 取索引项 → 回堆 → 发现该堆元组已是死元组（对本事务不可见且已过期）。此时执行器通过 `kill_prior_tuple` 通知索引层：**把刚才那个索引项标成 LP_DEAD**（改 ItemId 状态位，4 字节的事，见 Q14/Q17）。

```text
标 LP_DEAD 后:
  本扫描/后续扫描 → 直接跳过该索引项, 不再回堆        ← 立即的查询收益
  空间回收 → 等 VACUUM 的 bulk delete 物理清除         ← 延迟的空间收益
  (PG14 的 simple deletion: VACUUM 之外, 一些插入/清理
   路径也会顺手把页上 LP_DEAD 项物理删除)

局限:
  只对"刚被自己扫过且确认死掉"的项生效 → 对热点死键有效
  位图扫描不标记(批量路径不逐项回堆); 只读备机上不标记
```

**把它放进完整的「索引项生命周期」图（Q36 的预告）：**

```text
DELETE/UPDATE:            索引项原地不动(指向旧版本)
扫描期:                   发现指向死元组 → 标 LP_DEAD (kill_prior_tuple)
VACUUM bulk delete:       物理移除死项, 空间还回索引内部复用
PG14 bottom-up deletion:  插入路径就地清同键死项(Q33)
REINDEX:                  一切归零重来
```

一句话：**kill_prior_tuple 是「查询顺手做 GC」：扫描发现死项就贴条（LP_DEAD），让同一条索引路径上的后来者免付回表学费——VACUUM 负责收尸，扫描负责贴封条。**

## 速查卡

```text
问: deduplication 是什么?          → PG13+: 同键多版本项合并成 posting list(一键挂多 ctid)
问: 怎么让老索引享受去重?          → 必须 REINDEX 升级到 btree version 4(pg_upgrade 不改格式)
问: deduplication 对唯一索引有效吗? → 基本无效(键本就不重复)
问: bottom-up deletion 是什么?     → PG14+: 重复键插入+页将满时, 就地清除同键死项
问: fratricide 指什么?             → 戏称: 清理同键兄弟死项"一窝端"
问: 两个特性怎么分工?              → dedup 压缩存量(页将满时); bottom-up 阻断增量(插入时)
问: 高频更新表第一优先做什么?      → 让 HOT 成立(更新列与索引列解耦 + fillfactor 留白)
问: kill_prior_tuple 是什么?       → 扫描发现索引项指向死元组 → 标 LP_DEAD, 后续跳过
问: LP_DEAD 谁来物理清?            → VACUUM bulk delete(及 PG14 simple deletion)
问: 高频更新表 autovacuum 要调吗?  → 要: 单表收紧 scale_factor(如 0.02), 让清理跟上写入
```


---

# 八、可见性、垃圾与统计信息（VACUUM / 索引膨胀 / pg_statistic / correlation）

> PG 的索引世界有一半的运维话题来自同一件事：MVCC 垃圾。这一部分把「索引项 → 死元组 → VACUUM → 膨胀 → 重建」的完整闭环讲透，再接上优化器的「统计档案」。

<a id="q36"></a>

## Q36：DELETE/UPDATE 时索引项去哪了？—— 索引项不删只标记、指向 dead tuple

**问题：** MySQL InnoDB 删除行时会同步删二级索引项；PG 的 DELETE/UPDATE 对索引做了什么？为什么说「索引项不删、只标记、指向 dead tuple」？

**答案：**

**DELETE 的走位**：

```text
DELETE FROM t WHERE id = 100;
① 堆:  id=100 的行没有物理消失 —— xmax 被打上"删除事务号", 变成 dead tuple(死元组)
② 索引: idx_xxx 里 (100 → ctid) 这一项【原样保留】—— 不删、不标记、什么都不知道
③ 可见性: 后来者走索引 → 回堆 → 看 xmin/xmax 判断"这行已死" → 跳过
④ 回收:  等 VACUUM 确认没有事务再需要这个旧版本后:
         bulk delete 阶段逐个索引物理移除指向它的索引项 + 回收堆空间
```

**UPDATE 的走位**（= DELETE + INSERT 的 MVCC 演绎）：

```text
UPDATE t SET status='B' WHERE id=100;
① 堆: 旧版本(xmax=本事务)原地过期 + 新版本(status='B')插入某页
② 索引: 两种情况(Q6):
   HOT: 新版本同页 → 索引一个不写(旧项经版本链可达新版本)
   非 HOT: 所有索引各插一条 (同 key → 新 ctid)
   —— 无论哪种, 指向旧版本的索引项都留着(除非页清理重定向)
```

**为什么这么设计？** 索引项没有版本信息（Q14），它无法自己判断「指向的版本还有没有人在读」——判断需要全库快照状态，成本太高。于是 PG 的分工是：**索引只管「key → 位置」的映射，生死判定与回收全部推给 VACUUM**。这是「堆内 MVCC」总设计的一部分（对照 InnoDB：二级索引项带事务 ID，purge 时顺手删，undo 负责旧版本）。

**连锁后果（本部分主线）：**

```text
死元组堆积 → 指向它的索引项全部滞留 → 索引膨胀(bloat)
→ 树变高/页变稀 → IO 上升、缓存命中率下降
→ VACUUM 跟不上就是事故源(事务 ID 回卷是另一条线, 见上游 MVCC 篇)
```

一句话：**PG 的索引是「无感知的地址簿」：行死了它不知道，行搬家它重登记——一切垃圾问题最终都是 VACUUM 的节奏问题。**

<a id="q37"></a>

## Q37：VACUUM 与索引：空间复用为什么不缩文件？膨胀修复的三条路

**问题：** VACUUM 之后表和索引的磁盘占用为什么不变小？索引的膨胀到底怎么才能真缩下去？

**答案：**

**VACUUM 的索引相关动作（bulk delete 阶段，`btbulkdelete`）：**

```text
① 收集死元组 TID 集合(PG14 起用内存 TidStore, 容量大幅提升)
② 逐个索引扫描: 发现指向死 TID 的索引项 → 物理移除(ItemId 置空)
③ 死项占的空间 → 还给索引内部的空闲空间管理(FSM), 下次插入复用
④ 全空页 → 解链挂到空闲页列表(FBSC), 索引内部复用
```

**关键认知：VACUUM 是「内部整理」，不是「还给操作系统」。** 文件不缩、磁盘不还；它只是让**新数据复用**这些空间。对「只删不增」的表（批量清历史数据），内部空间永远用不完，文件就永远瘦不下来——这就是「膨胀」。

**修复三路（对应 Q30 的重建策略）：**

| 路径 | 命令/工具 | 锁 | 适用 |
|---|---|---|---|
| 排他重建 | `VACUUM FULL` / `REINDEX` | ACCESS EXCLUSIVE | 维护窗口、小表；VACUUM FULL 连堆一起压 |
| 在线重建 | `REINDEX CONCURRENTLY` / CIC+换名 | 不阻塞 DML | 生产标准动作（Q30） |
| 在线重排 | `pg_repack` | 基本不阻塞 | 表+全部索引一起治（堆膨胀也顺带解决） |

**预防侧**：调 autovacuum 节奏让回收跟上生产（Q34 第 ⑦ 条）；监控 `pg_stat_user_tables.n_dead_tup` / `last_autovacuum`。

一句话：**VACUUM 负责「腾出空间」，REINDEX/pg_repack 负责「缩回空间」——前者是日常，后者是手术，别拿手术当日常（VACUUM FULL 排他锁）。**

<a id="q38"></a>

## Q38：索引膨胀怎么量化？pgstattuple / pgstatindex

**问题：** 怀疑索引膨胀，怎么用数字证明？看哪些指标？

**答案：**

```sql
-- 扩展: CREATE EXTENSION pgstattuple;

-- ① B-tree 内部结构体检(pgstatindex)
SELECT * FROM pgstatindex('idx_orders_user');
--  key 字段(节选):
--  leaf_fragmentation | ...        叶页碎片
--  avg_leaf_density   | 37.2%      ← 核心! 叶页平均装载率
--      对比索引 fillfactor(默认90): 90→40 意味着近半空间是死项/空洞
--  leaf_page_count / internal_page_count / deleted_page_count

-- ② 堆的膨胀体检(pgstattuple, 对照用)
SELECT table_len, dead_tuple_percent, free_percent
FROM pgstattuple('orders');

-- ③ 快速巡检: 按大小列出最大的索引
SELECT relname AS index,
       pg_size_pretty(pg_relation_size(indexrelid)) AS size,
       idx_scan
FROM pg_stat_user_indexes
ORDER BY pg_relation_size(indexrelid) DESC LIMIT 20;
```

**判断口径**：

```text
avg_leaf_density 明显低于 fillfactor 且持续走低 → 膨胀实锤
  (注意: 刚做完 dedup/bottom-up 清理后短期波动正常; 看趋势不看单点)
辅助佐证: 索引体积远大于"行数 × 单项估算" ; 计划里 Bitmap/IOS 的成本莫名劣化
```

一句话：**膨胀量化就看 pgstatindex 的 `avg_leaf_density`（叶页装载率 vs fillfactor）——一个数字，比任何「感觉变慢了」都硬。**

<a id="q39"></a>

## Q39：无用索引怎么发现与下线？pg_stat_user_indexes（对比 MySQL INVISIBLE）

**问题：** `idx_scan = 0` 就能下线索引吗？PG 没有 MySQL 8.0 的 INVISIBLE INDEX，怎么安全下线？

**答案：**

**发现：**

```sql
SELECT schemaname, relname AS table, indexrelname AS index,
       idx_scan,                     -- 索引被用过的次数(启动以来/统计重置以来)
       idx_tup_read, idx_tup_fetch,  -- 走它读的索引项数 / 回表行数
       pg_size_pretty(pg_relation_size(indexrelid)) AS size
FROM pg_stat_user_indexes
JOIN pg_index ON indexrelid = pg_index.indexrelid
WHERE NOT pg_index.indisunique        -- 唯一索引/PK 是约束, 别碰
  AND idx_scan = 0
ORDER BY pg_relation_size(indexrelid) DESC;
```

**三条纪律（对应 MySQL 笔记的 unused index 纪律）：**

1. **覆盖完整业务周期**：月报、季末结算、年度任务的索引一年只用一次；统计计数崩溃后可能清零（PG15 起统计改共享内存持久化，正常重启保留），至少观察一个完整周期再下结论
2. **排除约束索引**：PK/UNIQUE 是数据完整性的一部分，`idx_scan=0` 不代表可删（冲突检查、外键联动都在用）
3. **语义冗余单独判断**：`(a)` 是 `(a,b)` 的最左前缀 → `(a)` 纯冗余，与「无人使用」是两回事，可静态判定直接删

**下线与回退（对比 MySQL INVISIBLE）：**

| | MySQL 8.0 | PG |
|---|---|---|
| 预演 | `ALTER INDEX ... INVISIBLE`：优化器忽略、照常维护 | **没有等价物** |
| 下线 | DROP | `DROP INDEX CONCURRENTLY`（不阻塞查询，但立即生效） |
| 回退 | 秒级 VISIBLE | `CREATE INDEX CONCURRENTLY`（分钟级~小时级重扫全表） |

```text
PG 的替代姿势:
① 观察期拉长到完整业务周期 + 结合 pg_stat_statements 复核关键查询
② 下线窗口选业务低谷(回退成本高, 不像 MySQL 能秒回)
③ 果断删: 非 HOT 写放大下, 每个无用索引都在给每次 UPDATE 加税(Q6) —— PG 侧下线索引的收益比 MySQL 更大
```

一句话：**PG 没有「隐身」只有「删除」——观察期要更长、回退要靠重建，所以 idx_scan 证据必须更硬；但也正因为写放大，PG 删无用索引的收益也更立竿见影。**


<a id="q40"></a>

## Q40：pg_statistic 与 ANALYZE：MCV / 直方图 / n_distinct / 采样

**问题：** PG 优化器的「统计档案」里存了什么？ANALYZE 怎么采样？default_statistics_target 调多大合适？

**答案：**

**档案本体：`pg_statistic`（超级用户表），日常通过 `pg_stats` 视图读：**

```sql
SELECT attname, n_distinct, correlation, null_frac,
       most_common_vals,   most_common_freqs,    -- MCV
       histogram_bounds                          -- 等频直方图
FROM pg_stats WHERE tablename='orders' AND attname='status';
```

| 字段 | 内容 | 用途 |
|---|---|---|
| `n_distinct` | 不同值数：正数=估计个数；**负数=占总行比例**（-0.5 ≈ 一半行各不相同） | 等值选择率 `1/n_distinct` |
| `most_common_vals` / `_freqs` | MCV：最常见的值及其频率 | `status='pending'` 这类高频值的精确选择率 |
| `histogram_bounds` | 等频直方图边界（**排除 MCV 后**的值域切 target-1 桶） | 范围查询选择率（桶内线性插值） |
| `correlation` | 列的逻辑序与堆物理序的相关系数（-1~1） | Index Scan 回表 IO 代价（Q41） |
| `null_frac` | NULL 占比 | IS NULL / 过滤估计 |

**ANALYZE 怎么采（对应 MySQL 的「抽 20 页」）：**

```text
采样量 = 300 × default_statistics_target (默认 100 → 抽 3 万行, 随机抽样 Vitter 算法, acquire_sample_rows)
产出   → 写入 pg_statistic → 计划期自联查询
代价   → 只读样本, 毫秒~秒级, 不锁业务(与 MySQL ANALYZE 同级)
触发   → 手动 ANALYZE / autovacuum 自动(analyze 阈值见下) / 无索引 DDL 触发(MySQL 特有, PG 无)
```

**default_statistics_target 调法：**

```text
太小(默认100): 值分布复杂/倾斜的列 MCV 覆盖不全, 直方图太粗 → 选择率失真
太大:         ANALYZE 变慢, pg_statistic 变大, 计划期开销增加
单列精调(推荐): ALTER TABLE t ALTER COLUMN status SET STATISTICS 500;
全局调:       仅在普遍失真时, 100 → 200~500 量级起步
```

**autovacuum 的 ANALYZE 触发（对应 MySQL 的 10% 计数器）**：

```text
autovacuum_analyze_threshold = 50        (绝对行数)
autovacuum_analyze_scale_factor = 0.1    (表行数的 10%)
触发条件: 死元组/变更行数 > threshold + scale_factor × 行数
高频大表: 单表收紧 —— ALTER TABLE t SET (autovacuum_analyze_scale_factor = 0.02);
```

一句话：**PG 的档案比 MySQL 丰富一档（MCV + 直方图 + n_distinct + correlation 四件套），但哲学相同：抽样估算、异步更新、会过期——「预估离谱先 ANALYZE」在 PG 同样是第一反应。**

<a id="q41"></a>

## Q41：correlation 与随机 IO 代价：random_page_cost、为什么 CLUSTER 后计划突变

**问题：** 统计里的 correlation 怎么影响计划？random_page_cost / effective_cache_size 该怎么调？为什么 CLUSTER 一次，慢查询全好了？

**答案：**

**correlation 的作用点**：`cost_index`（selfuncs.c）估算「走索引要访问多少堆页、多贵」：

```text
correlation ≈ ±1 (按索引序写的数据, 如追加的时间列):
  ctid 访问顺序与堆物理序一致 → 按顺序页估 → 便宜 → 大范围也敢走 Index Scan

correlation ≈ 0 (随机写/频繁更新打乱):
  每行回表都是随机跳页 → 乘 random_page_cost(默认4) → 贵 → 优化器转 Bitmap/Seq
```

**成本参数速查表（对照 MySQL 的成本体系）：**

| 参数 | 默认 | 含义 | 调法 |
|---|---|---|---|
| `seq_page_cost` | 1.0 | 顺序读一页的代价（基准单位） | 一般不动 |
| `random_page_cost` | 4.0 | 随机读一页 vs 顺序的倍数 | **SSD/NVMe 调 1.1~1.5**（机械盘 4 合理）——最影响「走不走索引」的旋钮 |
| `cpu_tuple_cost` | 0.01 | 处理一行的 CPU 代价 | 一般不动 |
| `cpu_index_tuple_cost` | 0.005 | 每个索引项 | 一般不动 |
| `cpu_operator_cost` | 0.0025 | 每个表达式求值 | 一般不动 |
| `effective_cache_size` | 4GB | 「OS+共享缓存能装多少页」的告知值 | 设为内存的 50%~75%（不分配内存，只影响估计） |

**「CLUSTER 一次，全好了」的机制链**（接 Q4）：

```text
CLUSTER orders USING idx_created
  → 堆物理序 = created_at 索引序
  → ANALYZE 后 correlation: 0 → ≈1
  → 大范围时间查询的回表从"随机页×4"改按"顺序页×1"
  → 同一查询的 Index Scan 成本暴跌 → 计划从 Seq/Bitmap 切换回 Index Scan
反向同理: 高频更新让 correlation 衰减 → 同一查询某天突然全表扫 → "计划突变"事故的经典根因
```

一句话：**correlation 是「数据物理序」的市场价，random_page_cost 是「存储介质」的市场价——两个价一起决定回表贵不贵，回表贵不贵决定走不走索引。**

<a id="q42"></a>

## Q42：IN 估算与统计过期：PG 没有「索引潜水」吗？CREATE STATISTICS 扩展统计

**问题：** MySQL 的 `=走索引、IN不走` 案例（index dive vs 统计档案），PG 有同样的不对称吗？多列相关导致估算失真怎么办？

**答案：**

**PG 没有 index dive（潜水）**：优化器从不「下树实地数行数」，**一切选择率都查 pg_statistic 档案**——`= / IN / ANY / 范围` 统一走「MCV + 直方图插值」：

```text
IN 少量元素:      scalararraysel 逐元素查档案后合并     ← 每个元素独立估算, 精度尚可
IN 超长列表:      超过内部阈值后退化为"平均选择率"       ← 与 MySQL 超过 dive_limit 降级查档案神似
含义:            PG 没有"潜水免疫"这一说 → 统计新鲜度在 PG 更重要
缓冲:            autovacuum 默认 10% 自动 ANALYZE 兜底(Q40)
                 "IN 不走索引"在 PG 的第一响应: ANALYZE + 看预估 rows 是否离谱
```

（对应 MySQL 笔记第 7 部分的结论改写：PG 侧「= 与 IN 都查档案」，无潜水不对称；但「档案过期只坑依赖档案的查询」这一总规律完全一致。）

**统计过期的经典场景（PG 版 TRUNCATE 重灌案）：**

```text
① 大批量 COPY/ETL 灌入后: 行数翻倍、分布全新, 档案全废
   标准动作: 灌完最后一步 ANALYZE (写进调度脚本, 与 MySQL 版纪律相同)
② 计划突变: 预估 rows 与 EXPLAIN ANALYZE 实际差几个数量级 → ANALYZE
③ 长事务叠加: vacuum/analyze 被长事务拖住, 档案与清理双双过期
```

**列间相关：扩展统计 CREATE STATISTICS（PG10+）**

```text
病: WHERE a=1 AND b=2 —— 单列档案各自估 1%, 实际 a=1 时 b=2 概率 90%(强相关)
   → 乘法假设低估 10 倍 → 行数估太少 → 错选嵌套循环/索引
药: CREATE STATISTICS st_ab (dependencies, ndistinct, mcv) ON a, b FROM t;
   ANALYZE t;   -- 之后多列条件用联合分布估, 不再瞎乘
   (dependencies=函数依赖; ndistinct=组合去重数; mcv=组合 MCV; PG14 再加 expressions 表达式统计)
```

一句话：**PG 把「潜水」省了、把档案做厚了，代价是档案责任更重——「ANALYZE 是 ETL 的标点符号」+「相关列上扩展统计」是 PG 版统计信息的两大纪律。**

## 速查卡

```text
问: DELETE 时索引项删吗?          → 不删; 堆行标 xmax 变死元组, 索引项原地滞留
问: 谁回收索引死项?               → VACUUM bulk delete(btbulkdelete 逐索引物理移除)
问: VACUUM 会缩索引文件吗?        → 不会; 空间只供内部复用; 缩文件要 REINDEX/pg_repack
问: 膨胀怎么量化?                 → pgstatindex 的 avg_leaf_density vs fillfactor
问: 无用索引怎么看?               → pg_stat_user_indexes.idx_scan=0; 排除唯一/约束索引; 观察完整业务周期
问: PG 有 INVISIBLE INDEX 吗?     → 没有; 下线=DROP INDEX CONCURRENTLY, 回退=CIC 重建(成本高)
问: 优化器档案存哪?               → pg_statistic(pg_stats 视图): MCV/直方图/n_distinct/correlation
问: ANALYZE 采多少样?             → 300 × default_statistics_target(默认100 → 3万行)
问: PG 有 index dive 吗?          → 没有; 全查档案; IN 超长列表退化为平均选择率
问: correlation 影响什么?         → 回表按顺序还是随机页估价 → 决定 Index Scan vs Bitmap/Seq
问: 随机 IO 参数怎么调?           → SSD 上 random_page_cost 1.1~1.5; effective_cache_size = 内存 50~75%
问: 多列相关估算失真怎么办?       → CREATE STATISTICS (dependencies/ndistinct/mcv) + ANALYZE
```


---

# 九、索引失效场景全盘点（附速查总卡）

> 对应 MySQL 笔记的「索引失效场景全盘点」。总原则与 MySQL 一致：**失效的本质是「无法定位有序区间 / 优化器判定不划算」**——但 PG 的严格类型系统、表达式索引与 BitmapOr，让这份清单的杀伤力比 MySQL 小得多。

<a id="q43"></a>

## Q43：失效清单①：函数 / 列运算 / 类型转换 / collation —— 逐一为什么

**问题：** 逐条过一遍「经典失效场景」，在 PG 里哪些还成立？

**答案：**

**① 函数包裹列 / 列参与运算 —— 仍然失效，但有一等公民解法：**

```sql
WHERE lower(email) = 'a@x.com'        -- ❌ 普通索引失效(表达式不匹配)
WHERE date(created_at) = '2026-12-01' -- ❌ 同上; 且 PG 里 date() 语义不如范围谓词
WHERE col + 1 = 10                    -- ❌ 列参与运算 = 对列套函数

-- PG 正统解法(比 MySQL 函数索引早十多年):
CREATE INDEX ON users (lower(email));          -- 表达式索引(Q27)
WHERE created_at >= '2026-12-01'
  AND created_at < '2026-12-02'                -- 范围改写(最优先)
```

原理：优化器按**表达式级精确匹配**认领索引——查询表达式与索引定义必须语法树等价。失效的不是「能力」而是「匹配」。

**② 隐式类型转换 —— PG 的剧本完全不同：直接报错或常量侧转换：**

```sql
-- PG 没有隐式 text↔数字 转换(8.3 起移除):
WHERE varchar_col = 123
-- ERROR: operator does not exist: character varying = integer
--        ↑ MySQL: 字符列传数字 → 全表扫; PG: 直接报错, 不会"悄悄失效"

-- 能发生的转换几乎都在【常量/参数侧】, 列侧毫发无损:
WHERE int_col = '5'          -- ✅ '5' 是 unknown 字面量, 解析为 int → 走索引
WHERE ts_col = now()         -- ✅ now()(timestamptz) 转到列类型一侧 → 走索引

-- 真正的坑是【人肉把列转了】:
WHERE (data->>'age')::int = 21      -- ❌ 列被 cast 包裹 → 表达式索引救
WHERE col::text = 'abc'             -- ❌ 同上
-- 以及驱动层参数类型声明不当(如按 text 发 int 参数) → 列侧被迫 cast
--   解法: 显式标注 $1::int
```

**③ collation / 排序规则不一致 —— 对应 MySQL 的字符集转换：**

```sql
-- JOIN 两列 collation 不同 → 一侧被包上 COLLATE → 该侧索引失效
SELECT ... FROM a JOIN b ON a.name = b.name;   -- a.name COLLATE "C", b.name 默认 libc
-- ERROR: could not determine which collation to use  (或一侧索引用不上)
-- 解法: 建库/建列时统一 collation; 或表达式侧显式 COLLATE 对齐
-- 关联: LIKE 'x%' 需要字节序 collation 或 pattern ops(Q31)
```

一句话：**「列被包起来」（函数/cast/collate）在 PG 与 MySQL 是同一条病根；差异在 PG 类型系统更严——数值/文本混比直接报错，把「静默失效」变成了「当场暴露」。**

<a id="q44"></a>

## Q44：失效清单②：LIKE / OR / != / 统计过期 / generic plan —— 哪些真失效哪些有救

**问题：** 模糊查询、OR、不等号、统计过期、执行计划缓存——PG 的表现分别如何？

**答案：**

**① LIKE —— 前缀有条件、中缀有插件：**

```sql
LIKE 'abc%'   → collation 为 C 或建了 text_pattern_ops 才走索引(Q31)
LIKE '%abc'   → btree 无解(后缀无序)
'%abc%'       → pg_trgm GIN 全救(含 ILIKE):
CREATE EXTENSION pg_trgm;
CREATE INDEX idx ON t USING gin (name gin_trgm_ops);
WHERE name LIKE '%abc%' OR name ILIKE '%A%' OR name % 'abc';   -- ✅✅
```

**② OR —— 大幅弱化的「失效」（对比 MySQL index_merge）：**

```sql
WHERE user_id = 42 OR amount > 990
-- ✅ BitmapOr: 两个单列索引各扫一遍, 位图求并(Q23)
-- 仍可能不走: 两条件选择性都差 → 优化器判全表扫更便宜 —— 这是"成本判断", 不是"能力失效"
-- 手工替代: UNION 去重改写(等价于强制两个索引分别跑)
```

**③ != / NOT IN —— 无硬规则，纯成本估算：**

```text
col <> 5 可能: 全索引扫+Filter(要的列都在索引时) / Bitmap+recheck / 全表扫
行数占比是唯一决定因素 —— 与 MySQL 的"!= 不走索引"口诀相比, PG 侧是"看占比"
IS NULL / IS NOT NULL: ✅ 走 btree(NULL 是树里的合法键值, 可定位)
```

**④ 统计过期 —— PG 版「IN 不走索引」：**

```text
无 index dive, 全查档案(Q42) → 档案过期对 = / IN / 范围 / join 一视同仁地误导
响应链: EXPLAIN 预估 rows 离谱 → ANALYZE → 复跑; ETL 后 ANALYZE 写进脚本
```

**⑤ generic plan —— PG 特有的「计划缓存失效」题：**

```text
prepared statement 执行 5 次后, 从 custom plan(按参数值定制)切到 generic plan(通用参数化)
→ 参数分布倾斜时 generic plan 可能选错索引(如 id=1 返回 100 万行, 其余 1 行)
诊断: EXPLAIN 看计划;plan_cache_mode = force_custom_plan / auto 兜底
对应 MySQL: prepared statement 也有计划缓存问题, 但 PG 的 5 次切换阈值是必考点
```

一句话：**PG 的失效清单比 MySQL 短一截：类型转换报错不埋雷、OR 有 BitmapOr、不等号看占比、模糊有 pg_trgm——剩下的「函数包裹列」与「统计过期」两条，与 MySQL 共用同一副药方。**

<a id="q45"></a>

## Q45：在 PG 反而能用上的：BitmapOr / 表达式索引 / BRIN / 部分索引

**问题：** 有哪些「MySQL 做不到或很难做」的索引玩法，在 PG 是一等公民？面试怎么展示这层认知差？

**答案：**

| 能力 | MySQL 现状 | PG 现状 | 用法 |
|---|---|---|---|
| OR 多索引 | index_merge 兜底，常退化 sort_union | BitmapOr 常规选项（Q23） | 直接写 OR |
| 函数索引 | 8.0.13+ 才有，限制多 | 远古即有 + IMMUTABLE 纪律（Q27） | `lower(col)`、`(data->>'k')` |
| 前缀/超长文本 | 原生 `INDEX(col(10))` | 表达式索引模拟 + trgm/hash（Q16） | `left(col,64)` |
| 条件唯一约束 | 无（触发器/应用层） | **部分唯一索引**（Q26） | `UNIQUE WHERE deleted_at IS NULL` |
| 覆盖列不污染键 | 无 INCLUDE 概念（靠二级索引自带 PK） | INCLUDE（PG11+，Q28） | `UNIQUE(a) INCLUDE (b)` |
| 混合方向排序 | 8.0 降序索引（列级） | 列级 ASC/DESC/NULLS FIRST/LAST 远古即有（Q31） | 排行榜索引一步到位 |
| 时序大表超小索引 | 无 | BRIN（Q13） | 日志/流水表时间列 |
| 全文/模糊检索 | FULLTEXT + ngram，边界明显 | GIN + pg_trgm + tsvector，中文可接扩展分词（Q10） | `LIKE '%x%'`、`@@` |
| 跳跃扫描 | 8.0.13+ Skip Scan | 15/16 无（PG 18 才引入） | 首列仍需设计进查询 |
| 向量/第三方 AM | 无 | Index AM 扩展点：pgvector(HNSW/IVFFlat)、rum、bloom（Q7） | `CREATE INDEX USING hnsw` |

```text
面试表达模板:
"这题在 MySQL 里是失效陷阱, 在 PG 里是设计选项 ——
 例如 OR 在 PG 会走 BitmapOr, 函数列直接建表达式索引,
 真正要防的只剩: 函数表达式必须与索引定义逐字匹配 + 统计信息过期。"
```

一句话：**PG 的失效题一半是「设计题」：把 WHERE 的真实形态翻译成对应的索引（表达式/部分/INCLUDE/BRIN），比背失效口诀高一个段位。**

<a id="q46"></a>

## Q46：排序/分组失效与索引序利用；外键无索引的隐藏坑；订单表设计题

**问题：** 最后一组实战题：ORDER BY/GROUP BY 怎么消费索引序？外键为什么不自动建索引？5000 万订单表怎么设计索引？

**答案：**

**① 排序/分组与索引序（对应 filesort 笔记）：**

```text
可免 Sort 的条件 = 「查询实际访问路径的输出序」满足 ORDER BY:
  WHERE user_id = 1 ORDER BY created_at DESC   + 索引 (user_id, created_at DESC) → 零 Sort
  ORDER BY a ASC, b DESC                       + 列级方向索引 → 零 Sort(Q31)
  WHERE user_id = 1 ORDER BY amount            + amount 不在索引 → Sort 节点(filesort 对应物)

Sort 的实现: work_mem(每次排序/哈希独享)放得下→内存快排; 放不下→外部归并(临时文件)
观测: EXPLAIN ANALYZE 看 Sort Method: quicksort / external merge Disk: xxMB
对应 MySQL: Sort 节点 = filesort; HashAggregate/materialize = Using temporary
```

**② 外键不自动建索引（PG 最著名的隐藏坑）：**

```sql
CREATE TABLE orders (id bigint, user_id bigint REFERENCES users(id));
-- PG: user_id 上没有任何索引!
-- 后果: DELETE/UPDATE users 主键时 → 每删一行全表扫 orders 校验引用 → 事故级慢
--      (MySQL InnoDB 会自动给外键列建索引, 这是两家的行为差异)
-- 规则: 【每个外键列手动建索引】, 除非确认父表永不删改主键
CREATE INDEX ON orders (user_id);
```

**③ 5000 万行订单表设计题（PG 版答案）：**

```text
业务: 按用户查(高频) / 按商家查 / 时间区间报表 / 状态过滤 / 订单号点查

索引设计:
① orders_pkey (id)                          主键点查
② (user_id, created_at DESC)                用户维度: 等值在前范围在后
   + INCLUDE (status, amount)               覆盖高频列 → Index Only Scan(Q28)
③ (merchant_id, created_at)                 商家维度
④ (order_no) UNIQUE NULLS NOT DISTINCT      单号全局唯一(PG15+ 语义加固)
⑤ (user_id) 已被②覆盖(最左前缀) —— 不重复建(Q39 冗余判定)
⑥ 若 done 状态占 95%: status 相关查询用部分索引
   CREATE INDEX ... ON orders (created_at) WHERE status = 'pending';
⑦ 报表时间范围若扫跨度大: created_at 加 BRIN(B-tree 之外的廉价补充, Q13)

PG 特有注意:
- user_id 外键列必须显式建索引(②已含)
- 高频状态更新表 → 让 status 不在索引键里的更新走 HOT; 走不了的靠 dedup/bottom-up(第7部分)
- 订单流为追加写 → created_at correlation≈1, 大范围 Index Scan 也便宜(Q41)
```

一句话：**设计题的 PG 版增量答案 = 外键手动补索引 + INCLUDE 做覆盖 + 部分索引裁剪状态 + BRIN 补大范围 —— 每一条都是「MySQL 没有的选项」。**

## 速查总卡（全合集收束）

```text
问: PG 索引与 MySQL 最大的三个差异?  → 堆表无聚簇(全存ctid) / 六种可插拔AM / MVCC垃圾催生的膨胀与VACUUM闭环
问: 索引类型口诀?                    → 序btree 值内GIN 空间GiST 划分SPGiST 时序BRIN 等值hash
问: B-tree 单键上限?                 → ~2704B(8KB/3); 超长用表达式索引/_hash/trgm
问: 三种扫描?                        → IndexScan逐行回 / IndexOnlyScan免回(要VM) / BitmapScan顺序回+多索引合并
问: OR 失效吗?                       → 不; BitmapOr 是常规选项; 选择性差时优化器选全表扫是成本判断
问: 函数包裹列失效吗?                → 普通索引失效; 表达式索引是正统解(表达式逐字匹配+IMMUTABLE)
问: 隐式转换失效吗?                  → PG 直接报错(text=int无操作符); 列侧cast是主要坑; 常量侧转换无损
问: LIKE 怎么救?                     → 'x%'靠pattern ops/C collation; '%x%'靠pg_trgm GIN
问: 加索引怎么不锁表?                → CREATE INDEX CONCURRENTLY(两遍扫描+INVALID残留+长事务坑)
问: 重建怎么不锁表?                  → REINDEX CONCURRENTLY(PG12+)/pg_repack
问: 膨胀怎么形成怎么治?              → 索引项滞留指向死元组→VACUUM只复用不缩文件→REINDEX/pg_repack缩
问: 无用索引怎么下线?                → idx_scan观察完整周期→DROP INDEX CONCURRENTLY(无INVISIBLE, 回退靠重建)
问: 优化器靠什么?                    → pg_statistic(MCV/直方图/correlation), 无index dive, 档案过期先ANALYZE
问: 高频更新表四板斧?                → HOT成立+fillfactor留白+dedup/bottom-up自愈+定期在线重建
问: 外键要建索引吗?                  → 必须(PG不自动建); 否则父表删改触发子表全表扫
```

**面试收束：** 这份合集的心法——**「PG 把索引当插槽（六种 AM），把数据当堆（ctid 一切），把垃圾交给 VACUUM（膨胀闭环），把秩序交给统计（correlation 定价）」**。对比 MySQL 回答任何索引问题时的分寸感：MySQL 的失效题是「背口诀」，PG 的失效题是「翻译题」——把查询的真实形态翻译成表达式索引、部分索引、INCLUDE、BRIN；MySQL 的写入优化靠 change buffer 缓交，PG 靠 HOT 免交；MySQL 的 Online DDL 卡 MDL，PG 的 CIC 卡长事务——**两套内核，同一个工程学：让读路径少跳、让写路径少登记、让垃圾别过夜。**
