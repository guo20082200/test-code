# InnoDB Data 指标总结（MySQL 8.4）

> 适用版本：MySQL 8.4，DBeaver 面板 "InnoDB data"

## 一句话定位

**InnoDB Data = InnoDB 引擎真正打到磁盘上的字节流量**。Traffic 看的是"客户端 ↔ 数据库"搬了多少数据，InnoDB Data 看的是"Buffer Pool 兜不住时，数据库 ↔ 磁盘"搬了多少数据。两者的差值就是缓存层创造的价值。

## 1. 核心变量

| 变量 | 类型 | 含义 |
|---|---|---|
| `Innodb_data_read` | 累计字节 | 从数据文件读入的字节（DBeaver 曲线①） |
| `Innodb_data_written` | 累计字节 | 写出到数据文件的字节（DBeaver 曲线②，含 doublewrite 放大） |
| `Innodb_data_reads / writes` | 累计次数 | 文件读/写操作次数 |
| `Innodb_data_fsyncs` | 累计次数 | 强制落盘（fsync）次数 |
| `Innodb_data_pending_reads / writes / fsyncs` | 瞬时值 | **排队中未完成的 I/O —— 最重要的告警信号** |

均为单调递增计数器（仅 pending 是瞬时值），监控端每秒差分展示。DBeaver 实现定义在其源码 `plugins/org.jkiss.dbeaver.ext.mysql/plugin.xml`：

```xml
<dashboard id="mysql.innodb.data" mapQuery="mysql.query.status" label="InnoDB data"
    calc="delta" value="bytes"
    mapKeys="Innodb_data_read,Innodb_data_written" mapLabels="Read,Write"
    measure="Kb/s" .../>
```

即：每 1 秒跑一次 `SHOW GLOBAL STATUS`，取 `Innodb_data_read / Innodb_data_written` 两个累计字节计数器，差分后以 KB/s 绘制两条曲线。

## 2. 所处的 I/O 层次

```text
SQL 层:      客户端查询
                 │
 缓存层:      Buffer Pool（内存） ← Innodb_buffer_pool_read_requests（逻辑读）
                 │ 未命中
 页层:        Innodb_pages_read / Innodb_pages_written（页为单位）
                 │
 文件 I/O 层: Innodb_data_read / Innodb_data_written（字节） ← 本指标
                 ↓
 磁盘:        Innodb_data_fsyncs（fsync 保证落盘）
```

- 只统计**表空间数据文件**（.ibd）的 I/O；redo log 有独立计数器（`Innodb_log_writes`、`Innodb_os_log_written`），不计入
- 该指标高 = Buffer Pool 没兜住的工作量；该指标低 = 内存吸收得好
- `Innodb_data_written` 天然大于实际数据页字节数（doublewrite 二次写 + 后台刷脏合并），**写 > 读是常态**，不代表异常

## 3. 解读要点（按优先级）

1. **pending > 0 且持续增长 = 磁盘瓶颈硬告警**，正常应恒为 0
2. **读流量高** → 查 buffer pool 命中率（目标 ≥99%）：
   - 命中率低 → 池子太小或索引缺失 → 加内存 / 补索引
   - 命中率正常 → 预读或全表扫描 → 查慢查询执行计划
3. **单次读均大小**：`data_read / data_reads ≈ 16KB` 为正常单页读；明显偏大说明发生预读（read ahead）或全表扫描
4. **写流量高**：看 `fsyncs / writes` 比值：
   - ≪ 1 → 写合并不错，健康
   - ≈ 1 → 每笔强制落盘，压力大，检查 `innodb_flush_method` / `innodb_doublewrite`
5. **联动 Traffic**：出方向流量高但 `data_read` 低 = 读全走缓存，扩展性好；`data_read` 随负载暴涨 = 缓存失效（池太小/未预热/索引缺失）

### 组合判断速查

| 组合 | 判断 |
|---|---|
| data_read 高 + 命中率低 | Buffer Pool 太小 → 加内存 |
| data_read 高 + 命中率正常 | 预读/全表扫描 → 检查执行计划 |
| data_written 高 + pending = 0 | 正常写入负载，磁盘扛得住 |
| data_written 高 + pending 增长 | **磁盘瓶颈** → 调 `innodb_io_capacity`、升级存储 |
| pages_written 高但 data_written 低 | 写合并良好（一次刷多页） |

## 4. 本机实测结论（2026-12-04，MySQL 8.4.13 @ Docker）

### 4.1 实测快照

```sql
SHOW GLOBAL STATUS LIKE 'Innodb_data%';
+----------------------------+-----------+
| Variable_name              | Value     |
+----------------------------+-----------+
| Innodb_data_fsyncs         | 4577      |
| Innodb_data_pending_fsyncs | 0         |
| Innodb_data_pending_reads  | 0         |
| Innodb_data_pending_writes | 0         |
| Innodb_data_read           | 16376320  |
| Innodb_data_reads          | 1023      |
| Innodb_data_writes         | 21797     |
| Innodb_data_written        | 212332032 |
+----------------------------+-----------+
```

### 4.2 逐项详解

| 变量 | 实测值 | 详细解释 |
|---|---:|---|
| `Innodb_data_fsyncs` | 4,577 | 自启动以来 fsync 系统调用的累计次数。fsync 是最昂贵的 I/O 操作（阻塞等待磁盘确认落盘），主要用于 redo log 提交和脏页刷新后的落盘保证。与 `Innodb_data_writes` 的比值（4,577 / 21,797 ≈ 0.21）反映写入合并程度：比值越小，单次 fsync 摊到的写入越多，效率越高 |
| `Innodb_data_pending_fsyncs` | 0 | 当前正排队等待完成的 fsync 数量。持续 > 0 说明磁盘落盘速度跟不上，是最严重的 I/O 瓶颈信号（事务提交会直接被拖慢） |
| `Innodb_data_pending_reads` | 0 | 当前排队中的读请求数量。持续 > 0 说明随机读压力超过磁盘能力，通常伴随 buffer pool 命中率下降，查询延迟会明显上升 |
| `Innodb_data_pending_writes` | 0 | 当前排队中的写请求数量。持续 > 0 说明刷脏速度跟不上产生脏页的速度，会推高 checkpoint age，极端时导致写入停顿（stall） |
| `Innodb_data_read` | 16,376,320（16MB） | 自启动以来从数据文件读入的累计字节数（DBeaver 面板 Read 曲线的数据源）。这里 16MB ÷ 2784 秒 ≈ 6KB/s，说明业务读几乎全部由 buffer pool 吸收 |
| `Innodb_data_reads` | 1,023 | 数据文件读操作的累计次数。配合 `Innodb_data_read` 可算单次平均读取量：16,376,320 ÷ 1,023 ≈ 16,000 字节 ≈ 16KB，正好是一个 InnoDB 页，说明全是标准单页读，没有预读或全表扫描穿透到磁盘 |
| `Innodb_data_writes` | 21,797 | 数据文件写操作的累计次数（含 doublewrite、刷脏页等后台写入）。读查询不产生数据文件写入，写流量全部来自 page cleaner 后台刷脏等机制 |
| `Innodb_data_written` | 212,332,032（212MB） | 写出到数据文件的累计字节数（DBeaver 面板 Write 曲线的数据源）。明显大于"脏页数 × 16KB"的理论值，差额来自 doublewrite buffer 的二次写入——这是保证断电不产生半页损坏的代价 |

### 4.3 结论

```text
读:  16MB / 1,023 次（平均 16KB，标准单页读）
写:  212MB / 21,797 次（平均 9.7KB，局部写）
fsync/writes ≈ 0.21（写入合并良好）
pending 全 0（零积压）
```

关键观察：

- **300 条混合查询（含扫 10 万行表的全表聚合）前后，`Innodb_data_reads` 增量为 0** → 整张 `td_company_profile`（数据页约 74MB）被 128MB buffer pool 完全缓存，磁盘读为零，教科书级健康
- 写增量（+27.7MB / +1,692 次）来自后台 page cleaner 刷脏页，读查询不产生数据页写入，属正常后台行为
- 写放大验证：`Innodb_data_written`（212MB）明显大于实际数据页字节数，差额主要来自 doublewrite buffer 二次写入

## 5. 相关调优参数

```ini
innodb_buffer_pool_size = 物理内存 50~70%   # 最有效的"降低本指标"手段
innodb_io_capacity = 2000                   # 告诉 InnoDB 磁盘能力（SSD 2000+，HDD 200）
innodb_io_capacity_max = 4000               # 积压时的应急上限
innodb_flush_method = O_DIRECT              # 绕过 OS page cache，避免双重缓存
innodb_doublewrite = ON                     # 生产必开（防断电页撕裂），代价是写放大
```

## 6. 诊断 SQL

```sql
-- 读写/次数/pending 一次拿全
SHOW GLOBAL STATUS LIKE 'Innodb_data%';

-- buffer pool 命中率（解释读流量来源）
SELECT (1 - bpr.r / bprq.r) * 100 AS hit_rate_pct
FROM (SELECT variable_value r FROM performance_schema.global_status
      WHERE variable_name='Innodb_buffer_pool_reads') bpr,
     (SELECT variable_value r FROM performance_schema.global_status
      WHERE variable_name='Innodb_buffer_pool_read_requests') bprq;

-- InnoDB 文件 I/O 线程与 pending 明细
SHOW ENGINE INNODB STATUS\G   -- 看 FILE I/O 段
```

## 7. 命中率与合并比的计算方法

口诀中"读看命中率、写看合并比"的具体算法（2026-12-04 实例实测）。

### 7.1 命中率（读方向的缓存回报率）

回答的问题：**读请求有多大比例没穿透到磁盘？**

```text
命中率 = 1 − Innodb_buffer_pool_reads / Innodb_buffer_pool_read_requests
              ↑ 物理读（未命中，穿透到磁盘）   ↑ 逻辑读（Buffer Pool 收到的全部读请求）
```

实测：`1 − 1,013 / 87,430,440 = 99.9988%`（8,743 万次读请求仅 1,013 次落盘）

判定标准：

| 命中率 | 判定 |
|---|---|
| ≥ 99% | 健康（OLTP 标准） |
| 95% ~ 99% | 偏低，读密集场景应考虑加内存 |
| < 95% | 异常：池太小 / 冷数据访问 / 全表扫描泛滥 |

### 7.2 合并比（写方向的刷盘效率）

回答的问题：**写操作攒得够不够批量，磁盘是不是每笔都在做无效落盘？**

```text
合并比 = Innodb_data_fsyncs / Innodb_data_writes
倒数视角（更直观）= 每次fsync承载的写数 = writes / fsyncs
```

实测：`4,577 / 21,797 = 0.210`，即每次 fsync 承载 4.76 次写操作。

判定标准（看倒数）：

| 每次fsync承载写数 | 判定 |
|---|---|
| > 10 | 写合并很好 |
| 3 ~ 10 | 正常（实例在 4.76，健康） |
| < 3 | 合并差，大量无效落盘 |
| < 1 | 每写必刷，接近 O_DSYNC 行为，检查 `innodb_flush_method` |

注意：redo log 提交路径上的 fsync（`innodb_flush_log_at_trx_commit=1` 时每事务至少一次）不可合并，低写入负载下比值波动属正常，**要看趋势与写入负载的关联，不要只看瞬时值**。

### 7.3 一键查询

```sql
SELECT
  (1 - bpr.r / bprq.r) * 100  AS `命中率%`,
  bprq.r                      AS `逻辑读`,
  bpr.r                       AS `物理读(未命中)`,
  f.v / w.v                   AS `合并比(fsyncs/writes)`,
  w.v / f.v                   AS `每次fsync承载写数`
FROM
  (SELECT variable_value r FROM performance_schema.global_status
   WHERE variable_name='Innodb_buffer_pool_read_requests') bprq,
  (SELECT variable_value r FROM performance_schema.global_status
   WHERE variable_name='Innodb_buffer_pool_reads') bpr,
  (SELECT variable_value v FROM performance_schema.global_status
   WHERE variable_name='Innodb_data_fsyncs') f,
  (SELECT variable_value v FROM performance_schema.global_status
   WHERE variable_name='Innodb_data_writes') w;
```

一句话：**命中率看"读省了多少磁盘"（越高越好），合并比看"写攒得够不够批量"（倒数越大越好）**。

## 8. Buffer Pool 全变量详解（Innodb_buffer_pool_%）

命中率、脏页、等待等上游指标都来自 `SHOW GLOBAL STATUS LIKE 'Innodb_buff%'` 的 20 个变量，按功能分 5 组。实测快照（2026-12-04）：

```text
pages_data=4555  bytes_data=74629120  pages_dirty=0   pages_free=3637
pages_total=8192  read_requests=87430440  reads=1013  wait_free=0
write_requests=669669  pages_flushed=11726  read_ahead 全 0
```

### 8.1 池容量与占用（瞬时状态）

| 变量 | 实测值 | 解释 |
|---|---:|---|
| `pages_total` | 8,192 | 总页数，8,192 × 16KB = **128MB**（`innodb_buffer_pool_size` 默认值） |
| `pages_data` | 4,555 | 当前缓存的数据页数（干净页 + 脏页） |
| `bytes_data` | 74,629,120 | 数据页字节数（74.6MB）——整表刚好全装下 |
| `pages_free` | 3,637 | 空闲页数（约 56.8MB 余量） |
| `pages_misc` | 0 | 行锁、自适应哈希、change buffer 等内部管理页 |
| `pages_dirty` / `bytes_dirty` | 0 | 脏页（已修改未刷盘的页）数/字节。为 0 = 刚刷完，磁盘与内存完全同步 |

派生指标——池使用率：`数据占比 = 4555/8192 = 55.6%`。**< 80% 池子够用；接近 95%+ 且 pages_free 长期为 0 时警惕换页压力**。

### 8.2 读路径

| 变量 | 实测值 | 解释 |
|---|---:|---|
| `read_requests` | 87,430,440 | **逻辑读总数**：池收到的全部读请求。增长速度 ≈ QPS × 每查询触及页数 |
| `reads` | 1,013 | **物理读**：未命中被迫读磁盘的次数（命中率公式的分子） |

### 8.3 预读（Read Ahead）——执行计划照妖镜

| 变量 | 实测值 | 解释 |
|---|---:|---|
| `read_ahead_rnd` | 0 | 随机预读（8.0+ 已废弃，恒 0） |
| `read_ahead` | 0 | 线性预读（连续访问 extent 内一定比例页后异步预读整段）。持续增长 = 有顺序全表扫描 |
| `read_ahead_evicted` | 0 | 预读页**还没被用到**就被 LRU 挤出的次数。高 = 最差情况，白白浪费 I/O 和池空间 |

全为 0 说明查询都是精准索引访问。

### 8.4 写路径

| 变量 | 实测值 | 解释 |
|---|---:|---|
| `write_requests` | 669,669 | **写请求总数**：池内修改页面的操作次数。87M 读 vs 67 万写 ≈ 130:1，读多写少 |
| `pages_flushed` | 11,726 | 累计刷出脏页数（11,726 × 16KB ≈ 183MB ≈ `Innodb_data_written` 的主要构成，差额为 doublewrite） |
| `wait_free` | **0** | 因**池满没有空闲页**而被迫等刷脏的次数。**第二个重要告警信号：> 0 说明池满阻塞写入** |

### 8.5 池运维状态

| 变量 | 实测值 | 解释 |
|---|---|---|
| `dump_status` | not started | 停机时热页清单导出状态（配合 `innodb_buffer_pool_dump_at_shutdown`） |
| `load_status` | load completed at 261204 9:44:16 | 重启后按清单预热。**实例启动时已完成预热，所以启动初期命中率也高** |
| `resize_status / _code / _progress` | 空 / 0 / 0 | 在线调整池大小的状态（`SET GLOBAL innodb_buffer_pool_size`，8.0+ 可不停机扩容） |

### 8.6 Buffer Pool 变量监控优先级

```text
最高:  pages_dirty 持续偏高    → 刷脏跟不上，检查 io_capacity
       wait_free > 0           → 池满阻塞写入，硬告警
       命中率 < 99%            → 池太小 / 访问模式差
中等:  read_ahead_evicted 增长 → 无效预读浪费 I/O
       pages_free 长期为 0     → 换页压力前兆
参考:  dump/load/resize status → 运维动作状态显示，不需常态监控
```

实例全部指标健康：**命中率 99.9988%、脏页 0、等待 0、预读 0、池占用 55.6%**。

## 监控口诀

**pending 报警、读看命中率（≥99%）、写看合并比（每次fsync > 3笔）、总量看趋势。**
