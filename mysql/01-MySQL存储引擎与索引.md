# MySQL 面试题 —— 存储引擎、索引与查询

## 二、索引（必考，区分度最高）

5. B+ 树索引追问链：
   - 为什么 MySQL 选 B+ 树而不是 B 树、红黑树、哈希、跳表（写一个对比表）？
   - 树高怎么算：主键 bigint 8 字节 + 页指针 6 字节，一个 16KB 页能存多少索引项？2000 万行要几次 IO？
   - 为什么建议用自增主键而不是 UUID（页分裂、碎片、随机 IO）？
   - 追问深化：自增 vs UUID vs 雪花 ID 完整对比——页分裂只是表层，分布式唯一性、安全性、趋势有序的物理含义各是什么？
   - 架构视野：B+ 树 vs LSM-Tree（RocksDB/TiKV 为什么选 LSM——写放大/读放大/空间放大的三角权衡）？
   - 补充索引类型：FULLTEXT 全文（倒排索引）、SPATIAL 空间索引的适用边界？
   - 分区表：为什么 MySQL 分区表没有全局索引？跨分区查询的代价（分区裁剪 pruning 失效时全分区扫）？
6. 聚簇索引与二级索引追问链：
   - 聚簇索引的叶子节点存什么；二级索引叶子节点存什么（主键值）？
   - 回表是什么，为什么要有覆盖索引？索引下推（ICP）优化了什么（条件在索引层过滤，减少回表）？
   - 联合索引（a, b, c）的完整分析：最左前缀、范围查询后失效、`ORDER BY`/`GROUP BY` 的排序利用、`a = 1 AND c = 3` 能用到几个索引列？
7. 索引失效场景全盘点（常考陷阱题）：
   - 函数运算（`DATE(col)`）、隐式类型转换（字符串列传数字）、`%前缀%` 模糊、`OR` 连接、`!=`/`NOT IN`、列参与运算——逐一说清为什么失效（无法定位索引区间）。
   - 追问：`a LIKE 'abc%'` 能用索引吗？`a IN (1,2,3)` 能吗？
   - 例外与展开：OR 连接的例外——Index Merge（index_merge/union/sort_union）什么时候让两个单列索引都可用？为什么它通常仍不如一个复合索引？
   - 函数运算的正统解法：8.0.13 函数索引（`DATE(col)` 失效除了改写 SQL 还能怎么治？）
   - NULL：`IS NULL` / `IS NOT NULL` 能走索引吗？NULL 在 cardinality 统计里算不算一个值？
   - 字符集/排序规则的隐式转换：utf8 列 join utf8mb4 列为什么失效？collation 不同对 join 与排序的影响？
8. 索引设计与优化实战：
   - 一张 5000 万行的订单表，常见查询：按用户查、按商家查、按时间区间查、按状态过滤——你的索引设计（联合索引列序怎么定：区分度、排序、覆盖）？
   - 冗余索引与无用索引怎么发现（`sys.schema_unused_indexes`）？索引维护的代价（写入放大）怎么评估？下线索引更稳妥的做法（8.0 不可见索引 INVISIBLE）？
   - 语义重复的冗余索引怎么判别（`idx_a` vs `idx_a_b` 的最左前缀包含关系）——与"无人使用"的无用索引是两回事
   - 大表怎么安全加索引：Online DDL（`ALGORITHM=INPLACE/INSTANT`，`LOCK=NONE`）原理与限制；gh-ost / pt-osc 影子表方案（建影子表 + 增量 binlog 回放 + 原子改名）什么时候必须上？
   - 为什么区分度低的列（性别/状态）不适合单独建索引？什么时候反而有用（放在联合索引首位可被跳跃扫描 Skip Scan 利用）？
9. 慢 SQL 分析（必考实操）：
   - `EXPLAIN` 每个关键列怎么读：`type`（const → eq_ref → ref → range → index → ALL 的成本排序）、`key_len` 怎么计算（varchar 变长 + 字符集 + NULL）、`rows` 与 `filtered`、`Extra`（Using filesort / Using temporary / Using index / Using where）？
   - `Using filesort` 什么时候出现、怎么消除？`Using temporary` 什么时候出现（distinct、union、group by）？
   - 优化器没走你预期的索引怎么办：`FORCE INDEX` vs `IGNORE INDEX` vs 直方图（`ANALYZE TABLE` 更新统计信息）？
10. 优化器与统计信息：`cardinality` 怎么来（采样）、统计信息过期导致走错索引的案例；`EXPLAIN FORMAT=JSON` / `optimizer trace` 怎么用？
    - 直方图（histogram）展开：不等值查询、严重 skew 的列上为什么比 cardinality 准？`ANALYZE TABLE ... UPDATE HISTOGRAM` 怎么用？
    - 案例复盘：`= 走索引、IN 不走`——潜水（index dive）与查档案两条估算路径、`eq_range_index_dive_limit` 阈值（已展开：见 [08-统计信息与EXPLAIN-ANALYZE实战](08-统计信息与EXPLAIN-ANALYZE实战.md)）

### 跨域追问：索引 × 锁（与 02 文档联动，事故与面试双高频）

- `UPDATE ... WHERE 非索引列` 会锁全表吗？——RR 下 next-key lock 锁住扫描过的全部记录 + 间隙（锁放大事故榜首）；RC 下只锁命中行但仍需全扫
- 加锁范围与索引类型：唯一索引等值命中只加记录锁，普通索引等值要加间隙锁（锁住两侧区间）——为什么？
- 死锁案例中的索引角色：二级索引加锁后还要回聚簇索引加锁，两个事务以相反顺序访问两级索引 → 经典死锁链（详见 [02-MySQL事务与锁.md](02-MySQL事务与锁.md)）

## 三、查询优化与设计

11. 分页优化追问链：
    - 深分页 `LIMIT 1000000, 20` 为什么慢（扫描 100 万行丢弃）？
    - 优化方案对比：延迟关联（先查索引列再 join）、游标分页（`WHERE id > ?`）、覆盖索引分页——各适用什么场景？为什么"记住上页最后一条"的方案在跳页场景不行？
12. JOIN 的实现与优化：
    - Nested Loop / Block Nested Loop / Batched Key Access 的执行方式与成本；8.0.18+ 的 hash join 在什么条件下取代 BNL（无索引等值 join）、`join_buffer_size` 与它的关系；
    - join 驱动表选择原则（小表驱动大表、内连接优化器自选）；`join_buffer_size` 的作用；
    - 为什么大表 join 慢的根因是"无法下推的逐行扫描"——什么场景该拆成应用层多次查询？
13. 子查询与派生表：为什么有的子查询会被物化（materialization），物化的代价；`EXISTS` vs `IN` 的正确用法场景。
14. 场景题：
    - 排行榜需求（按分数倒序取 Top 100）怎么用索引与 SQL 写？
    - 相邻记录（上一页/下一页）取数、`LEAD/LAG` 窗口函数替代方案？
    - 全表扫 `COUNT(*)` 从 5 秒优化到 100ms 的方案清单（覆盖索引计数、缓存计数、预聚合表）——哪些可行哪些不可行？
15. 数据类型设计决策：
    - int/bigint/varchar/decimal/datetime 的存储与选择陷阱（隐式转换、精度丢失）；
    - 金额为什么用 decimal 而不是 float（浮点误差）？或考虑用分存储的取舍；
    - 字符集：utf8（实为 utf8mb3，8.4 已弃用）vs utf8mb4（emoji、索引长度上限 767/3072 字节）、排序规则 collation 的影响。

---

