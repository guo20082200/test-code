# PostgreSQL 分库分表面试题（含答案）

> 对照 MySQL 侧《06-MySQL分库分表》；分区与 TOAST/VACUUM 见《02-PostgreSQL存储引擎》；跨库数据同步用逻辑复制（见《04-PostgreSQL的主从复制》Q8）；高可用与扩展架构见《05-PostgreSQL高可用》。

## 目录

1. PG 的立场：为什么分库分表需求天然比 MySQL 少
2. 声明式分区全家桶：语法/剪枝/约束/在线演进
3. 何时 PG 也需要水平拆分与分片键选择
4. 分布式方案：Citus 深入与中间件生态对比
5. 跨分片 JOIN/事务、热点与扩容
6. 迁移场景对照表与选型决策树
7. 全局唯一 ID：sequence / 雪花 / 号段 / UUID 的取舍

## 问题索引

| 编号 | 问题 | 关键词 |
|---|---|---|
| [Q1](#q1-pg-的立场) | PG 为什么对分库分表需求更少？单表多大才真有瓶颈？分之前先做什么？ | 分区表/MVCC/FDW、表膨胀、台阶清单 |
| [Q2](#q2-声明式分区) | RANGE/LIST/HASH 怎么用？分区剪枝原理？分区键为什么必须含在主键里？ | runtime pruning、默认分区、attach/detach、pg_partman |
| [Q3](#q3-何时水平拆分) | 什么信号说明 PG 也扛不住了？分片键怎么选？基因法在 PG 还用吗？ | 单机写瓶颈、多写多活、colocation |
| [Q4](#q4-citus-与生态) | Citus 的架构与表类型？分布式事务怎么做？为什么 PG 没有 Vitess 级中间件？ | coordinator/worker、引用表、2PC、MX、PL/Proxy |
| [Q5](#q5-跨分片-热点与扩容) | 跨分片 JOIN 分几类？热点分片怎么办？Citus 怎么在线扩容？ | 广播/重分布、超级租户、rebalance、分区+分片组合 |
| [Q6](#q6-迁移对照与决策树) | MySQL 分库分表的一套在 PG 怎么对应？新库怎么做选型决策？ | 对照表、决策树、逻辑复制迁移 |
| [Q7](#q7-全局唯一-id) | 单机用 sequence 够吗？拆分后雪花/号段/UUID 怎么选？时钟回拨怎么办？ | identity、seq cache、Snowflake、UUID v7 |

## 考点导览（追问链 → 题目）

1. 立场追问链：PG 少拆分的三个结构性原因 → Q1；单表瓶颈的真实信号（排除法）→ Q1；分前台阶 → Q1。
2. 分区追问链（必考）：三种分区语法与剪枝 → Q2；分区键进主键的约束 → Q2；attach/detach 在线迁移与 pg_partman → Q2；每分区独立索引的坑 → Q2。
3. 分布式追问链：拆分信号与分片键 → Q3；Citus 架构/事务/扩容 → Q4、Q5；为什么缺通用中间件 → Q4。
4. 综合落地：迁移对照表与决策树 → Q6。
5. ID 追问链：单机 sequence/identity 的非事务性与空洞 → Q7；拆分后四类发号方案（号段/雪花/UUID/Redis）的取舍与时钟回拨 → Q7；ID 里埋分片基因做路由（呼应 Q3 基因法）→ Q7。

---

## Q1. PG 的立场：为什么分库分表需求天然比 MySQL 少

**问题：** 同样是单表几十亿行的业务，为什么 PG 团队常说"先分区再说，别急着分库分表"？PG 单表的真实瓶颈信号是什么？分之前应该先做哪些低代价优化？

**答案：**

### 一、三个结构性原因（PG 少拆分的底气）

```text
① 分区表成熟:  10+ 版本声明式分区是内核原生能力 (不是 MySQL 那种半吊子分区),
   按时间/哈希切片后, 老分区可 DETACH 直接归档删除 —— "删一个月数据"从
   DELETE 百万行 +膨胀 变成 DROP 一个文件, 运维收益巨大
② MVCC+堆表:  没有聚簇索引, 不存在"InnoDB 主键乱序毁性能/UUID 毁表"的约束,
   B-tree 行数上限远高于"2000 万层高"的经验线; 慢了更多是索引/膨胀/统计问题
③ FDW+逻辑复制生态:  postgres_fdw 跨库查询、逻辑复制选择性同步是内核原生,
   "读拆分/归档库/异构迁移"有官方通道, 不必靠 binlog 黑客 (Canal 类) 修补
```

### 二、单表真实瓶颈信号（排除法确认）

| 信号 | 本质 | 与 MySQL"2000 万"对比 |
|---|---|---|
| vacuum/analyze 时长不可接受、死元组清理追不上 | 表膨胀（见《02》），不是行数本身 | PG 特有：膨胀先于容量成为瓶颈 |
| 索引膨胀、索引重建窗口放不下 | 维护窗口问题 | 窄表几十亿行在 PG 常见且健康 |
| 备份/PITR 窗口超 SLA、DDL（加列）锁等待 | 运维性而非查询性 | 换库不如先分区（分区让 DDL/备份按片走） |
| autovacuum 调优后仍写放大严重、WAL 带宽打满 | 单机写入瓶颈 → 才轮到水平拆分（Q3） | 与 MySQL"写入扛不住"信号同构 |

一句话：**PG 单表瓶颈大多是"维护性"的（膨胀/窗口/DDL 锁），分区表就能解；"写入吞吐"瓶颈才是水平拆分的正当理由。**

### 三、分之前的低代价台阶（对应 MySQL 五级台阶）

```text
① 膨胀治理:  autovacuum 调参 (autovacuum_vacuum_scale_factor 默认 0.2,
             大表调低) + pg_repack 在线重建 —— 常常一招找回 30%+ 性能
② 索引优化:  BRIN(时序大表) / 部分索引(热数据) / 覆盖索引(INCLUDE)
③ 读写分离:  流复制 + HAProxy 读扩展 (见《05》Q5), 读扛不住先加备库
④ 缓存/物化: 热点读 Redis; 复杂聚合物化视图 (REFRESH CONCURRENTLY)
⑤ 分区表:   单机内水平切分, 管理成本最低 (Q2)
以上都不够 → 才谈 Citus/拆实例 (Q3)
```

**面试收束：** 一句话——**PG 对分库分表的立场是"结构性缓刑"：分区表管单表维护性、MVCC 管行数上限、FDW/逻辑复制管拆读与归档，剩下的单机写瓶颈才轮到分布式**；单表没有"2000 万"式的行数铁律，瓶颈信号必须排除法确认（先杀膨胀与索引嫌疑犯）——面试官问"PG 要不要分库分表"，标准答案是"先问瓶颈是查询性、维护性还是写入性，前两者都不该拆"。

---

## Q2. 声明式分区全家桶

**问题：** 声明式分区的三种方式怎么用？分区剪枝（含 runtime pruning）的原理？为什么分区键必须包含在主键/唯一键里？在线迁移怎么做？每分区独立索引有什么坑？

**答案：**

### 一、三种分区语法

```sql
-- RANGE (时序业务默认选择)
CREATE TABLE measurement (
    city_id  int,
    logdate  date not null,
    peaktemp int,
    PRIMARY KEY (city_id, logdate)          -- 分区键 logdate 必须在主键里!
) PARTITION BY RANGE (logdate);
CREATE TABLE measurement_2026_12 PARTITION OF measurement
    FOR VALUES FROM ('2026-12-01') TO ('2027-01-01');
-- LIST (枚举): FOR VALUES IN ('bj','sh')    -- HASH (均匀打散): MODULUS 8 REMAINDER n
CREATE TABLE measurement_default PARTITION OF measurement DEFAULT;  -- PG11+ 兜底分区
```

### 二、分区剪枝：静态 + runtime 两级

```text
静态剪枝 (计划期):  WHERE logdate = '常量' → 计划阶段直接排除无关分区
runtime pruning (PG11+, 执行期):  WHERE logdate = $1 (预处理参数/子查询结果)
  → 计划不知道值, 执行时才知道 → 启动时/每轮扫描时动态裁剪
  EXPLAIN 看到 "Subplans Removed: N" 就是它在工作
  (MySQL 分区只对常量剪枝, 参数化查询剪不动 —— PG 的 runtime pruning 是代差优势)
```

### 三、分区键约束与在线演进

```text
分区键必须包含在主键/唯一键的所有列里 (否则唯一性无法按分区局部保证):
  → 联合主键 (city_id, logdate) 是常态代价; 跨分区全局唯一只能靠应用侧或排除分区键外的诉求
ATTACH/DETACH 在线迁移 (老表无痛入伙):
  ALTER TABLE measurement ATTACH PARTITION old_table FOR VALUES ...;
  校验约束(CHECK)先建好 → 秒级元数据操作; PG14+ DETACH PARTITION ... CONCURRENTLY 减锁
  典型用法: 存量大表建 CHECK 约束 → ATTACH 进分区家族 → 应用无感 (对应 MySQL 分区演进难)
pg_partman: 预建未来分区(cron) + 保留策略滚动 DROP + 存量数据批量迁入(partition_data_proc)
  —— 分区运维自动化的事实标准扩展
```

### 四、分区索引与"矿化坑"（每分区独立索引）

```text
PG11+ 在分区父表上 CREATE INDEX 会级联到所有分区, 新分区自动补建 —— 但本质仍是
"每分区一个本地索引", PG 没有全局索引 (MySQL 分区同样只有本地索引):
  坑① 跨分区查询 = N 个索引分别扫 + Append 合并 → 分区数别贪多
  坑② 分区数上千 → 计划时间/元数据锁暴涨; PG16 大幅优化缓存后千级分区才可用
      (生产经验: 单表 100~几百个分区是舒适区, 时序按月/周切)
  坑③ 每分区独立 TOAST 表、独立统计信息 → ANALYZE 成本随分区数线性涨
```

**面试收束：** 一句话——**声明式分区是 PG 对付大表的主武器：RANGE 管时序、HASH 管打散、DEFAULT 管兜底；剪枝有 runtime 级（Subplans Removed 是面试亮词）；分区键必须进主键是"用联合主键换分区能力"的固定代价**；运维三件套：**ATTACH/DETACH 在线迁移、pg_partman 自动维护、警惕每分区独立索引的规划时间坑**。

---

## Q3. 何时 PG 也需要水平拆分

**问题：** 做完分区和读写分离后，什么信号说明 PG 也必须水平拆分了？分片键怎么选？"基因法"这类 MySQL 技巧在 PG 生态还适用吗？

**答案：**

### 一、三个硬信号（Q1 台阶走完仍不达标）

```text
① 单机写瓶颈:  WAL 带宽/CPU/checkpoint 抖动持续顶格, 写入是物理天花板
   (PG 只有单主写入, 没有原生多主 —— 读可以无限加备库, 写不行, 见《04》Q1)
② 容量上限:    数据规模超出单机可运维范围 (备份窗口/内存热数据比例/云盘上限)
③ 多写多活:    地域分布式写入诉求 (上海/深圳都要本地写) —— 分区表和单主复制都给不了
```

### 二、分片键选择：与 MySQL 同构，多一个 colocation 维度

```text
原则不变: 让尽可能多的查询"带上分片键"精确路由, 免广播 (跟流量画像走)
PG 特有增量: 选键时同时考虑 colocation (Q4) —— 业务上常一起 JOIN/同事务的表
  必须选同一个分片键 → 它们的分片一一对应落在同一台 worker, JOIN/事务本地完成
  例: orders / order_items 都按 user_id 分布 → 按 user_id 查询整条链路单分片搞定
```

### 三、MySQL 技巧的适用性

```text
基因法 (把 hash(user_id) 埋进订单号): 应用层技巧, PG 同样适用 (分片键仍由应用/中间层算)
但 Citus 生态里优先级下降:  引用表(小表广播) + colocation 已把大多数非分片键查询
  变成"单分片或本地广播", 只有极高频的第三方维度查询才需要基因法/异构索引
```

**面试收束：** 一句话——**PG 水平拆分的触发条件收敛为三件事：单机写瓶颈、容量上限、多写多活**；分片键原则与 MySQL 一致（跟流量画像走），但多问一句"相关表能不能同键 colocation"——这是 Citus 体系下比基因法更高杠杆的决策。

---

## Q4. Citus 与分布式生态

**问题：** Citus 的架构和三种表类型是什么？分布式事务怎么保证？MX/任意节点查询是什么？PL/Proxy、postgres_fdw 自研路线各自定位？为什么 PG 没有 Vitess/ShardingSphere 级通用中间件？

**答案：**

### 一、Citus：以扩展形态存在的分布式 PG（非独立分支）

```text
形态: 普通扩展 (CREATE EXTENSION citus) —— coordinator 与 worker 都是标准 PG
      升级/工具链/扩展生态与单机 PG 完全兼容, 这是它与"MySQL 分支类产品"的本质区别
拓扑: 应用 → coordinator(解析/规划/汇聚) → worker×N(持有分片, 分片=普通 PG 表)
表类型:
  distributed  哈希分片大表: SELECT create_distributed_table('orders','user_id')
               (分片数 citus.shard_count 可配, 生产常见 16~32, 再配 colocation)
  reference    全量广播小表: create_reference_table('cities') → JOIN/约束随时可用
  local        未改造的普通表 (与分布式表 JOIN 走 coordinator 协调)
```

### 二、事务、DDL 与 MX

```text
事务:  单分片写 = 本地 ACID (走 router, 最快路径)
       跨分片写 = 2PC (citus.multi_shard_commit_protocol, 生产建议 '2pc',
       需开启 max_prepared_transactions); 协调器记录 pg_dist_transaction,
       宕机恢复后自动处理 in-doubt 事务
JOIN:  colocated(同键同片, 下推) / reference 广播 / 其余重分布到 coordinator 或 worker 汇聚
MX/任意节点: Citus 11 起表元数据同步到所有节点 → 任意 worker 都能直连执行查询与 DDL,
       coordinator 不再是唯一入口 (消除单点, 多 coordinator 挂 HA)
DDL:   citus.enable_ddl_propagation 把 DDL 传播到所有分片 —— 逻辑复制不复制 DDL
       (《04》Q8) 的坑在 Citus 体系被框架性解决
```

### 三、其他路线与"为什么没有通用中间件"

```text
PL/Proxy:    语言扩展(函数级路由, Skype 血统), 在 PL/Proxy 函数里声明分区配置,
             调用即路由 —— 轻量但侵入式, 社区基本停滞, 存量为主
postgres_fdw: 跨实例外部表 + PG14 async Append 并行扫多 FDW —— 自研 sharding 的底料;
             适合读多写少/超定制场景, 路由/容错/事务全要自己搭, 别低估工作量
为什么 PG 没有 Vitess/ShardingSphere 级通用中间件 (高频追问):
  ① 文化相反: MySQL 代理生态繁荣因为内核扩展难; PG 扩展点/hooks/custom WAL 丰富,
     Citus 走"进内核"路线, 事务/DDL/统计完整性远超代理层拼 SQL 改写
  ② CDC 时间线: 逻辑解码成熟得晚, 代理层缺少通用 binlog 等价物支撑异构同步
  ③ 上游收编: 分区表等需求被内核快速吸收, 通用中间件的生存空间被两头挤压
  → 结论: PG 世界的答案是"需要分布式就直接上 Citus, 而不是拼中间件"
```

**面试收束：** 一句话——**Citus 是"扩展形态的分布式 PG"：三表类型（分布式/引用/本地）+ colocation 让多数查询退化为单分片事务，跨分片写走 2PC，Citus 11 的任意节点访问消掉 coordinator 单点**；"为什么没有 Vitess"的标准答案：**内核可扩展 + 上游收编 + 逻辑解码生态，三股力量把 PG 推向"数据库内分布式"而不是"代理层分布式"**。

---

## Q5. 跨分片、热点与扩容

**问题：** 跨分片 JOIN/事务有哪几种代价档位？热点分片（超级租户）怎么办？Citus 怎么在线扩容？分区表和分片怎么组合？

**答案：**

### 一、代价档位表（能用便宜的就别用贵的）

| 档位 | 场景 | 机制 | 代价 |
|---|---|---|---|
| 单分片（router） | WHERE 分片键=? 且相关表同键 colocation | 路由到一台 worker 本地执行 | 最低，≈单机 |
| 引用表广播 | 小表与任意分片表 JOIN | reference 表每个节点一份 | 低（小表冗余） |
| 多分片并行 | 无分片键的聚合/扫描 | 各 worker 并行执行 + 汇聚 | 中（汇聚开销） |
| 重分布 JOIN | 两张分布键不同的大表 JOIN | 数据按 JOIN 键 shuffle | 高，设计期就该避免（改 colocation） |

```text
事务同构: 单分片=一阶段; 跨分片=2PC —— "把事务压进单分片"是设计第一原则,
手段就是 Q3 的 colocation (同键) + reference (字典表)
深分页/全局排序: 各分片 LIMIT N 汇总再归并 (Citus 对 ORDER BY+LIMIT 有偏序优化)
```

### 二、热点与扩容

```text
热点: 哈希分片本身均匀, 热点来自"超级租户"(某个大客户的 user_id 数据量/流量独大)
  缓解: 组合键加盐 (user_id, salt) 打散超大租户 / 大客户隔离到专属 shard 组
  (Citus 的 tenant isolation: isolate_tenant_to_new_shard 把单个租户迁到独立分片)
扩容 (对应 MySQL 翻倍扩容/一致性哈希):
  rebalance_table_shards(): 在线把分片在 worker 间重新搬移, 后台复制+原子切换,
  限速可配 → 应用无感, 不需要 MySQL 那套"双写+对账+灰度切流"人工流程
  原因: 路由信息在 Citus 元数据表里, 搬完改元数据即完成切换
  新增 worker: 节点加入集群 → rebalance 即摊匀; 分片数固定(哈希取模), 只动"分片放哪"
分区+分片组合 (先分区后分片):
  Citus 支持分布式分区表 —— 先按时间 RANGE 分区, 整体再按 user_id 哈希分布
  → 查询双重裁剪(时间+分片键), 旧分区 DETACH 归档时对分布式表同样成立
  (时空双维管理, 时序大表在分布式下的标准姿势)
```

**面试收束：** 一句话——**跨分片代价四档记"router → 广播 → 并行汇聚 → 重分布"，设计目标是把 90% 流量压进第一档（colocation+引用表）**；热点用"加盐/租户隔离"，扩容用 **rebalance_table_shards 在线搬分片（元数据切换，无需 MySQL 式双写迁移）**；时序大表的终极姿势是**先分区后分片的双重裁剪**。

---

## Q6. 迁移场景对照与选型决策树

**问题：** MySQL 分库分表体系的一套概念在 PG 里怎么对应？存量单机 PG/MySQL 怎么迁移到分区/分布式架构？新项目怎么做选型决策？

**答案：**

### 一、概念对照表

| MySQL 生态 | PostgreSQL 对应 | 关键差异 |
|---|---|---|
| 单表 2000 万经验线 | 无行数铁律，看膨胀/维护窗口（Q1） | 瓶颈类型不同 |
| 分区表（常量剪枝） | 声明式分区 + runtime pruning（Q2） | PG 剪枝能力代差领先 |
| ShardingSphere / Vitess | **Citus**（内核扩展路线） | 代理层 vs 数据库内 |
| 基因法/异构索引 | colocation + 引用表优先，基因法保底（Q3） | 中间件能力更强 |
| 翻倍扩容/再哈希 + 双写迁移 | rebalance_table_shards 在线搬移（Q5） | 元数据切换，免人工流程 |
| Canal/binlog 异构同步 | 逻辑解码/逻辑复制 + Debezium（Q4 通道） | 内核原生 |
| pt-osc/gh-ost 变更 | ATTACH/DETACH、事务性 DDL、pg_repack | DDL 生态更从容 |
| 全局唯一 ID（雪花/号段） | 单机仍用 sequence/identity；拆分后仍需雪花类方案（Q7） | 拆分后问题不变 |

### 二、存量迁移路径（对应 MySQL 双写迁移，但通道不同）

```text
单机 PG → 分区表:   建分区父表 + CHECK 约束 → ATTACH 存量表为分区 (秒级元数据操作)
单机 → Citus:       coordinator 装 citus 扩展 → create_distributed_table 自动建分片
                    → 存量数据后台搬移 → 应用改连 coordinator, SQL 基本不改
MySQL → PG 混合期:  逻辑复制/FDW + CDC(Debezium) 双跑 → 对账 → 灰度切读切写
                    (双写/对账/灰度三件套与 MySQL 同构, 数据通道换成逻辑解码)
```

### 三、选型决策树

```text
数据量/写入超出单机舒适区了吗?
 ├─ 否 → 索引/膨胀/参数调优 (Q1 台阶)
 ├─ 是, 但写入单机够用 (读多写少/维护性瓶颈)
 │    → 声明式分区 (时序 RANGE+pg_partman) + 读写分离 (《05》Q5)
 ├─ 是, 单机写/容量真到顶, 接受"分布式数据库"形态
 │    → Citus: 分片键=高频查询键+colocation, 小表 reference, 跨片写走 2PC (Q4/Q5)
 └─ 是, 且要多地域写入/极端自主可控
      → 分实例 + 逻辑复制/前端写路由 (自研成本最高, 最后选择)
```

**面试收束：** 一句话——**PG 的分库分表叙事是"同一问题、不同路线"：单表问题用分区表，单机问题用 Citus，跨域问题才自研**；对照表记三行就能撑起回答——**ShardingSphere/Vitess ↔ Citus、双写迁移 ↔ rebalance 元数据切换、Canal ↔ 逻辑解码**；决策树的灵魂是"写入瓶颈出现之前，永远还有更便宜的选项"。

---

## Q7. 全局唯一 ID

**问题：** 单机用 sequence / identity 够用吗？拆分后雪花、号段、UUID 怎么选？时钟回拨、主备切换、基因法要注意什么？

**答案：**

### 一、单机阶段：sequence 与 identity（先搞清"不保证什么"）

```text
CREATE SEQUENCE seq_t CACHE 1;
CREATE TABLE t (id bigint GENERATED BY DEFAULT AS IDENTITY, ...);  -- PG10+
-- serial 只是语法糖: 建序列 + DEFAULT nextval('...'::regclass) + 归属该列

★seq 的三个关键特性（面试必问）:
  ① 非事务性: nextval 一旦取走就【不随回滚归还】→ 必然有空洞
     → 所以 sequence 不能当"无空洞流水号"，只能当"唯一标识"
  ② cache: 每个会话预取一段（默认 1），多会话交错取号 → 值不连续；
     设 CACHE 1000 就是"PG 内置的号段模式"，吞吐↑，崩溃丢一段（可接受）
  ③ WAL 只记"未来值": PG 在 WAL 里预记一段（不是每个 nextval 一条），
     崩溃恢复/promote 后自动跳到安全值 → 避免主备取到同一段
     ★这也是"备库提升为主库后，序列可能跳一段"的原因，属正常设计

MySQL 迁移对照: auto_increment → identity/serial
  但 PG 【没有】 auto_increment_increment / auto_increment_offset 这种全局参数，
  要模拟双主步长必须显式建两条不同参数的序列:
    CREATE SEQUENCE s1 INCREMENT BY 2 START 1;   -- 实例 A 用
    CREATE SEQUENCE s2 INCREMENT BY 2 START 2;   -- 实例 B 用

分区表的一个坑: 父表定义 identity/DEFAULT 时，所有分区【共享父表的序列】→ 全局唯一；
若手动给每个分区单独建 identity/序列 → 各分区从 1 开始 → 主键冲突。
（分区 ≠ 分片：分区共享序列，分片/分库就不共享了）
```

### 二、拆分后：四类方案对比（背这张表）

| 方案 | 有序性 | 全局唯一 | 外部依赖 | 索引友好度 | 主要缺点 |
|---|---|---|---|---|---|
| **号段模式**（DB 批量发号） | 递增 | ✅ | 一个号段库 | ✅ 最好 | 号段库是单点；号段浪费；需双 buffer |
| **Snowflake**（雪花） | 毫秒趋势递增 | ✅ | 机器号分配 | ✅ 好 | 依赖时钟，回拨要处理；机器号需管理 |
| **UUID v4** | 完全随机 | ✅ | 无 | ❌ 最差 | 索引分散/页分裂/WAL 放大/体积大 |
| **Redis INCR** | 递增 | ✅ | Redis | ✅ | 多一个强依赖与持久化问题 |

```text
① 号段模式（美团 Leaf 的 segment 方案，PG 落地最顺）
  号段表:  id_segment(biz_name PK, max_id bigint, step int)
  取号:    UPDATE id_segment SET max_id = max_id + step
           WHERE biz_name = 'order' RETURNING max_id;
  → 一次 SQL 拿一段（如 1000 个），内存里自增发完再取下一段
  → 双 buffer: 当前段用到 20% 就异步取下一段，避免取号卡顿
  → PG 特有点: 这条 UPDATE 是行锁热点 → 把 step 放大 + 业务分桶（biz_name 拆细）
  → 也可以直接用 "CREATE SEQUENCE ... CACHE 1000" 让 PG 自己做号段（更省事）

② Snowflake（41 位毫秒 | 10 位机器 | 12 位序列）
  PG 里可用 SQL 拼: (extract(epoch from clock_timestamp())*1000)::bigint << 22
                    | (shard_id << 12) | seq
  → 优点: 趋势递增（写入局部性好）、能从 ID 反解时间与机器
  → 坑1 时钟回拨: 回拨则可能重复 → 拒绝发号/等待追平/用逻辑时钟
  → 坑2 机器号: 必须唯一分配（ZK/etcd/DCS/配置中心），K8s 里尤其容易重号
  → 坑3 位数规划: 分片位要提前留好（见下"基因法"）

③ UUID
  v4 随机: gen_random_uuid()（PG13+ 内置，不再需要 pgcrypto）
    → 128 位、完全随机 → B-tree 插入分散到全树 → 页分裂、缓存命中下降、WAL 放大
    → PG 的 8KB 页对这种放大尤其敏感（索引条目更大、页更浅）
  v7 时间有序: PG18 新增 uuidv7()；更早版本用应用侧 ULID/UUIDv7
    → 保留"时间有序"的红利，是 UUID 场景的正解
  经验: UUID 做主键只适合"写入量小、需要客户端生成、不暴露业务量"的场景

④ Redis INCR
  优点: 简单、性能极高；缺点: 多一个必须高可用的组件，持久化配置不当会重号
```

### 三、把分片基因埋进 ID（呼应 Q3 的基因法）

```text
目标: 拿到订单号就能【直接算出分片】，不用再查一次 user→shard 映射，也不用广播

订单号 = 时间前缀 | 分片基因 | 序列
  例: 12 位时间(yyyyMMddHHmm) + 2 位 hash(user_id)%16 + 6 位序列
  → 从订单号第 13~14 位直接读出分片号 → 单分片路由

这就是 MySQL 侧"基因法"在 PG 的等价做法（Q3）:
  分片键仍是 user_id，但把它的哈希"基因"复制到订单号里
  → 按订单号查 = 按分片键查 = 命中单片
  代价: 订单号变长、可反解出用户分片（安全上通常可接受）

Citus 场景: 分布式表的 sequence 取号默认落在 coordinator → 形成单点，
  → 生产普遍改为"外部发号器（雪花/号段）+ ID 中带分片基因"，
     让 INSERT 直接在目标 shard 完成，不回 coordinator
```

### 四、五个真实坑

```text
坑1 拿 sequence 当业务单号: 有空洞、可枚举、可推断业务量 → 单号应单独生成
坑2 UUID 主键 + 高并发插入: 索引膨胀 + 命中率下降（PG 8KB 页更明显）→ 用 v7/ULID
坑3 号段库行锁热点: 所有业务共用一行 → 按业务拆行、放大 step、做双 buffer
坑4 雪花机器号重号: K8s 扩容/重启后 Pod 抢到同一 machine id → 用 DCS 租约分配
坑5 主备切换后序列跳号: 这是 WAL 预记未来值的正常行为，不要"修复"它 → 若业务要求连续，说明你选错了方案
```

**面试收束：** 一句话——**"ID 方案的唯一判据是「要不要连续」和「要不要有序」：要连续就不可能分布式，要分布式就必须接受空洞"**；必须能对比四类方案并说出取舍：**号段（最稳）、雪花（最常用、趋势递增、怕时钟回拨）、UUID v4（最不该做主键）、UUID v7（时间有序的正解）**；PG 专属加分点两个：**sequence 非事务性 + WAL 只预记未来值（所以主备切换会跳号）**、**分区表共享父序列而分片不共享**；最后落到"ID 里埋分片基因"，把 ID 设计与分片路由打通，就是完整回答。

---

## 速查卡

```text
问: PG 为什么少分库分表?  → 三缓冲: 原生分区表(维护性) + MVCC 堆表(无行数铁律) + FDW/逻辑复制(拆读归档); 单机写瓶颈才是真信号
问: 单表多大该拆?         → 无 2000 万铁律; 信号=vacuum 追不上/索引膨胀/备份窗口/DDL 锁 —— 先排除膨胀与索引嫌疑犯(排除法)
问: 分区怎么选型?         → 时序 RANGE+pg_partman / 枚举 LIST / 打散 HASH; DEFAULT 兜底; runtime pruning 看EXPLAIN "Subplans Removed"
问: 分区键的约束?         → 必须含在主键/唯一键所有列里 → 联合主键是常态; 跨分区全局唯一只能应用侧保证
问: 分区索引的坑?         → 每分区独立本地索引(无全局索引); 分区上千规划时间暴涨; TOAST/统计随分区数线性涨; 100~几百分区是舒适区
问: 何时水平拆分?         → 三硬信号: 单机写瓶颈(WAL/CPU) / 容量上限 / 多写多活; 分片键跟流量走 + 相关表 colocation
问: Citus 架构?           → 扩展形态(非分支): coordinator + worker; 分布式表(哈希)/引用表(广播)/本地表; Citus 11 起任意节点可查可 DDL
问: 跨分片事务?           → 单分片=本地 ACID; 跨分片=2PC(multi_shard_commit_protocol + max_prepared_transactions); 设计目标=把事务压进单分片
问: 热点分片怎么办?       → 超级租户: 组合键加盐打散 / isolate_tenant_to_new_shard 迁到专属分片
问: 怎么在线扩容?         → rebalance_table_shards 后台搬分片+元数据原子切换, 应用无感 —— 不需要 MySQL 式双写+对账+灰度人工流程
问: 大时序表终极姿势?     → 先分区后分片: 时间 RANGE 分区 + 整体按分片键哈希分布 → 时间/分片双重裁剪, 旧分区 DETACH 归档
问: 为什么没有 Vitess?    → PG 内核可扩展(Citus 进内核) + 上游快速收编(分区) + 逻辑解码生态 → 走"数据库内分布式"而非"代理层分布式"
问: sequence 能当流水号吗? → 不能: nextval 非事务性, 回滚不归还 → 必有空洞; CACHE 就是内置号段; WAL 只预记未来值, 主备切换会跳号
问: 拆分后 ID 怎么选?     → 号段(最稳)/雪花(最常用, 怕时钟回拨, 机器号要 DCS 分配)/UUID v4(别做主键)/UUID v7(PG18, 时间有序)
问: 分区表 identity 会重吗? → 父表的序列被所有分区共享 → 全局唯一; 各分区单独建序列才会冲突
问: ID 怎么免广播路由?    → ID 里埋分片基因(hash(分片键) 若干位) → 从 ID 直接算出分片, 按 ID 查=按分片键查
```

一句话：**PG 分库分表的主线是"先穷后富"——分区表解决单表维护性，读写分离解决读扩展，Citus 解决单机写与容量（colocation 让跨片退化成单片，rebalance 让扩容不再人工），自研/FDW 是最后选项；判断题永远是同一个：瓶颈到底是查询性、维护性还是写入性——前两者在 PG 里都轮不到拆库。**
