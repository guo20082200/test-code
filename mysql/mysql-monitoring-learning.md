# MySQL 监控与内核学习笔记

> 整理自学习对话：从开源监控项目 → 监控指标与内核原理 → SHOW ENGINE INNODB STATUS → sysbench 压测实战方案
> 日期：2026-12-04

---

## 一、GitHub 上的 MySQL 监控开源项目

### 1.1 一站式监控平台（开箱即用）

| 项目 | GitHub | 特点 |
|---|---|---|
| Percona PMM | https://github.com/Percona/pmm | 最专业的 MySQL 监控平台，基于 Prometheus + Grafana，内置慢查询分析（Query Analytics）、Advisors 健康检查，Docker 一键部署 |
| Netdata | https://github.com/netdata/netdata | 76k+ stars，秒级采集，自动发现 MySQL 服务，几乎零配置 |
| Zabbix | https://github.com/zabbix/zabbix | 老牌监控，自带 MySQL 官方模板，适合大规模基础设施统一监控 |

### 1.2 自建监控栈（灵活可定制）

最经典的组合：**MySQL → mysqld_exporter → Prometheus → Grafana**

- prometheus/mysqld_exporter — 官方 MySQL 指标采集器，支持多目标模式
- Grafana 有现成的 MySQL 仪表盘（如 Dashboard ID 7362：QPS、连接数、Buffer Pool 命中率）

### 1.3 轻量 / 专项工具

- mysqlreceiver（OpenTelemetry Collector）— 云原生架构的采集方案
- mysqltuner/mysqltuner — 一次性性能体检脚本
- innotop — 命令行实时监控，类似 top 的交互界面
- SigNoz — 24k+ stars 开源 APM，从应用调用链视角监控 MySQL

### 1.4 选型建议

- 想快速用起来、有 DBA 需求 → **PMM**
- 已有 Prometheus 体系或想深度定制 → **mysqld_exporter + Grafana**
- 只想轻量探活 + 基础指标 → **Netdata**
- 公司已有统一监控平台 → **Zabbix 模板**

---

## 二、监控指标背后的 MySQL 内核知识

> 核心视角：监控指标是 MySQL 内核状态的"暴露窗口"，理解每个指标背后的机制比会用工具更有价值。

### 2.1 连接与线程层 —— 服务器如何处理请求

MySQL 是**每连接单线程**模型，每个客户端连接对应一个线程。

```sql
SHOW VARIABLES LIKE 'max_connections';
SHOW STATUS LIKE 'Threads_connected';   -- 当前连接数
SHOW STATUS LIKE 'Threads_running';     -- 正在执行的活跃线程
SHOW STATUS LIKE 'Threads_created';     -- 历史累计创建过的线程
SHOW STATUS LIKE 'Aborted_connects';    -- 连接失败次数
```

底层知识点：

- `Threads_connected` 持续上涨 → 连接泄漏或连接池配置问题
- `Threads_created` 远大于缓存命中 → 线程频繁创建销毁，调 `thread_cache_size`
- `Aborted_connects` 上涨 → 网络问题、max_connections 打满、认证失败

### 2.2 查询处理层 —— SQL 执行的统计

```sql
SHOW GLOBAL STATUS LIKE 'Questions';       -- 已处理查询总数
SHOW STATUS LIKE 'Slow_queries';           -- 慢查询累计数
SHOW STATUS LIKE 'Select_scan';            -- 全表扫描次数
SHOW STATUS LIKE 'Select_full_join';       -- 无索引的 join 次数
SHOW STATUS LIKE 'Handler_read_rnd_next';  -- 存储引擎层逐行读的次数
```

底层知识点：

- **Handler 接口**是 SQL 层和存储引擎层之间的桥梁。`Handler_read_rnd_next` 很高说明大量数据被逐行扫描；索引让 Handler 从逐行扫描变成树查找（`Handler_read_key`）
- QPS 突降往往意味着锁等待——不是没活干，是干不动了

### 2.3 InnoDB 存储引擎层 —— 最核心的部分

#### 1) Buffer Pool（缓冲池）

```sql
SHOW STATUS LIKE 'Innodb_buffer_pool_read_requests';  -- 逻辑读（从内存）
SHOW STATUS LIKE 'Innodb_buffer_pool_reads';          -- 物理读（穿透到磁盘）
SHOW STATUS LIKE 'Innodb_buffer_pool_pages_dirty';    -- 脏页数
SHOW STATUS LIKE 'Innodb_buffer_pool_wait_free';      -- 等空闲页的次数
```

命中率 = `1 - reads / read_requests`，目标 > 99%。

- **脏页**：修改先发生在内存页，再由后台线程刷盘——这是 WAL 机制的前提
- `wait_free` > 0 说明 Buffer Pool 不够用，是 IO 抖动的常见根源

#### 2) Redo Log 与刷盘（WAL 核心机制）

```sql
SHOW STATUS LIKE 'Innodb_log_waits';        -- log buffer 太小被迫等待
SHOW STATUS LIKE 'Innodb_os_log_fsyncs';    -- redo log fsync 次数
SHOW VARIABLES LIKE 'innodb_flush_log_at_trx_commit';  -- 1=每次提交fsync
SHOW VARIABLES LIKE 'sync_binlog';
```

- **WAL**：先写顺序 IO 的 redo log，再异步刷随机 IO 的数据页——InnoDB 写性能的根基
- 双 1 配置（`flush_log_at_trx_commit=1` + `sync_binlog=1`）最安全，但每次提交两次 fsync

#### 3) 锁与 MVCC

```sql
SHOW STATUS LIKE 'Innodb_row_lock_waits';
SHOW STATUS LIKE 'Innodb_row_lock_time_avg';
SELECT * FROM performance_schema.data_lock_waits;  -- MySQL 8.0 实时锁视图
```

- InnoDB 行锁**加在索引上**——没有索引可用时会退化为全扫描加锁
- MVCC：读不加锁，靠 undo log 构建历史版本；长事务导致 History list length 暴涨

### 2.4 复制层 —— 主从架构的原理

```sql
SHOW REPLICA STATUS\G   -- 8.0.22+，老版本是 SHOW SLAVE STATUS
```

- `Replica_IO_Running` / `Replica_SQL_Running` 对应复制的两个线程：IO 线程（拉 binlog 写 relay log）和 SQL 线程（重放 relay log）
- `Seconds_Behind_Master` 是重放延迟；延迟大常见原因是主库并行事务在从库单线程重放 → 引出并行复制（`replica_parallel_workers`）

### 2.5 官方深度观察入口

1. **`SHOW ENGINE INNODB STATUS`** — InnoDB 内核全景：信号量、死锁记录、后台线程、buffer pool
2. **performance_schema**（MySQL 8.0 重点）：
   - `events_statements_summary_by_digest` — SQL 维度统计（慢查询分析事实标准）
   - `data_locks` / `data_lock_waits` — 锁的实时快照
   - `events_waits_*` — 等待事件分布

---

## 三、SHOW ENGINE INNODB STATUS 用法

完整语句就一条（本身即完整 SQL，末尾分号必不可少）：

```sql
SHOW ENGINE INNODB STATUS;
```

- 权限：需要 `PROCESS` 权限：`GRANT PROCESS ON *.* TO 'user'@'%';`
- 命令行务必用 `\G` 竖排显示：`SHOW ENGINE INNODB STATUS\G`
- 程序里获取：`SHOW ENGINE INNODB STATUS` 没有对应的 SQL 表可直接查询，需通过命令输出或 C API（执行该语句）获取文本

输出段落（从上到下）：

```
BACKGROUND THREAD          -- 后台主线程状态
SEMAPHORES                 -- 信号量/互斥锁等待（死锁前兆）
LATEST DETECTED DEADLOCK   -- 最近一次死锁的双方事务
LATEST FOREIGN KEY ERROR
TRANSACTIONS               -- 当前事务列表、锁等待、History list length
FILE I/O                   -- 文件读写线程与 pending IO
INSERT BUFFER AND ADAPTER
LOG                        -- redo log：LSN、checkpoint、刷盘情况
BUFFER POOL AND MEMORY     -- 命中率、脏页、各类页数量
ROW OPERATIONS             -- 当前行操作统计、读视图数量
```

先看两个差值：

- `History list length`（TRANSACTIONS 段）→ purge 是否滞后
- `Log sequence number` - `Last checkpoint at`（LOG 段）→ redo 刷盘是否滞后

---

## 四、降低难度的学习路径

> 原理是在"看到现象再问为什么"的过程中长出来的，不是先啃书再上手。

环境准备（5 分钟）：

```bash
docker run -d --name mysql-learn -e MYSQL_ROOT_PASSWORD=123456 -p 3306:3306 mysql:8.0
docker exec -it mysql-learn mysql -uroot -p123456
```

一周实验表（每天只观察一个问题）：

| 天 | 动作 | 只看这一个指标 |
|---|---|---|
| 1 | 一个窗口跑 `SELECT SLEEP(5);`，另一个观察 | `Threads_running` 为什么变 2？ |
| 2 | 一个事务 `UPDATE` 不提交，另一边查同一行 | `data_lock_waits` 谁堵谁 |
| 3 | 插入 100 万行，前后对比 | `Innodb_buffer_pool_reads` 变化 |
| 4 | 看 `SHOW ENGINE INNODB STATUS` 找两行 | LSN 与 Last checkpoint 的差值 |
| 5 | 制造死锁（两事务互更对方持有的行） | `LATEST DETECTED DEADLOCK` 段落 |

书籍正确用法：**做完实验后只翻对应章节**，书是答案手册，不是教材。推荐《高性能 MySQL》第 3 章、《MySQL 技术内幕：InnoDB 存储引擎》。

---

## 五、sysbench 基础

sysbench 是**通用压力测试工具**，MySQL 是它最常用的场景之一。

模块：cpu / memory / fileio / threads / mutex / 数据库 OLTP（Lua 脚本）。

针对 MySQL 时它模拟真实客户端：N 个线程循环执行「点查 → 范围查 → UPDATE×2 → DELETE → INSERT → 提交」，正好覆盖 InnoDB 核心路径。

内置 Lua 脚本（`/usr/share/sysbench/`）：

- `oltp_read_only.lua` — 纯读，打 Buffer Pool
- `oltp_write_only.lua` — 纯写，打锁、undo/redo
- `oltp_read_write.lua` — 混合读写，最接近真实业务（最常用）

**关键认知：sysbench 不是监控工具**。它负责制造负载和报告成绩（tps/qps/延迟）；MySQL 内部发生什么要靠 `SHOW GLOBAL STATUS` 等命令观察。两者配合：sysbench 当"发动机"，SHOW 命令当"仪表盘"。

基本三步：`prepare`（造数据）→ `run`（压测）→ `cleanup`（清理）。

---

## 六、完整测试方案（学习型压测）

### 6.1 测试目标

通过 4 个对照实验，建立「负载 → 内核机制 → 监控指标」的因果链：

| 实验 | 控制变量 | 要理解的内核机制 |
|---|---|---|
| 1 | 并发线程数递增 | 线程模型、上下文切换、锁争用 |
| 2 | 纯读 vs 纯写 | 行锁、undo/redo、WAL 刷盘 |
| 3 | Buffer Pool 冷热 | 缓冲池命中、物理读穿透 |
| 4 | 大并发下的衰减 | 性能坍塌、95 分位延迟爆炸 |

### 6.2 环境准备

```bash
# 安装
sudo apt install sysbench        # Ubuntu/Debian
sudo yum install sysbench        # CentOS/RHEL
sysbench --version               # 验证
```

创建专用测试库和低权限账号（不要用 root）：

```sql
CREATE DATABASE sbtest;
CREATE USER 'sb'@'localhost' IDENTIFIED BY 'Sb_Test_123';
GRANT ALL PRIVILEGES ON sbtest.* TO 'sb'@'localhost';
FLUSH PRIVILEGES;
```

记录基线配置：

```sql
SHOW VARIABLES LIKE 'innodb_buffer_pool_size';
SHOW VARIABLES LIKE 'max_connections';
SHOW VARIABLES LIKE 'innodb_flush_log_at_trx_commit';
SHOW VARIABLES LIKE 'sync_binlog';
SELECT @@version;
```

### 6.3 公共参数

```bash
export SB_OPTS="--db-driver=mysql --mysql-host=127.0.0.1 --mysql-port=3306 \
  --mysql-user=sb --mysql-password=Sb_Test_123 --mysql-db=sbtest \
  --tables=4 --table-size=100000"
```

| 参数 | 值 | 说明 |
|---|---|---|
| `--tables` | 4 | 4 张测试表 |
| `--table-size` | 100000 | 每表 10 万行 |
| `--time` | 60 | 每轮 60 秒 |
| `--report-interval` | 5 | 每 5 秒输出实时报告 |
| `--threads` | 按实验调整 | 唯一频繁变动的旋钮 |
| `--percentile` | 95 | 延迟统计口径 |

实时报告格式示例：

```
[ 5s ] thds: 8 tps: 350.12 qps: 7024.5 (r/w/o: 4918.3/1403.8/702.4)
       lat (ms,95%): 35.2 err/s: 0.00 reconn/s: 0.00
```

### 6.4 观察脚本（第二个终端每秒刷新）

```bash
watch -n 1 'mysql -usb -pSb_Test_123 -e "
SHOW GLOBAL STATUS LIKE '"'"'Threads_running'"'"';
SHOW GLOBAL STATUS LIKE '"'"'Threads_connected'"'"';
SHOW GLOBAL STATUS LIKE '"'"'Innodb_row_lock_waits'"'"';
SHOW GLOBAL STATUS LIKE '"'"'Innodb_row_lock_time_avg'"'"';
SHOW GLOBAL STATUS LIKE '"'"'Innodb_buffer_pool_wait_free'"'"';
SHOW GLOBAL STATUS LIKE '"'"'Innodb_log_waits'"'"';
SHOW GLOBAL STATUS LIKE '"'"'Slow_queries'"'"';"'
```

> 多数 STATUS 计数器是累计值，每轮实验前后各记一次，相减得到增量。

### 6.5 实验步骤

**阶段 0：造数据（只做一次）**

```bash
sysbench /usr/share/sysbench/oltp_read_write.lua $SB_OPTS prepare
```

验证：`USE sbtest; SHOW TABLES; SELECT COUNT(*) FROM sbtest1;` -- 100000

**阶段 1：并发递增实验（读写混合）**

```bash
sysbench /usr/share/sysbench/oltp_read_write.lua $SB_OPTS --threads=4  --time=60 --report-interval=5 run
# 依次重复，threads = 8、16、32
```

预期：4→8 线程 QPS 近似翻倍；超过 CPU 核数后 QPS 趋平甚至下降，95% 延迟陡增；`Threads_running` 高位、row_lock_waits 加速增长。

**阶段 2：读 vs 写对照**

```bash
sysbench /usr/share/sysbench/oltp_read_only.lua  $SB_OPTS --threads=8 --time=60 --report-interval=5 run
sysbench /usr/share/sysbench/oltp_write_only.lua $SB_OPTS --threads=8 --time=60 --report-interval=5 run
```

预期：写负载下 row_lock、log_waits 明显上升；读的瓶颈几乎只在内存和 CPU。

**阶段 3：Buffer Pool 冷热对照**

```bash
# 冷跑（可先重启 MySQL 清空缓冲池）
sysbench /usr/share/sysbench/oltp_read_only.lua $SB_OPTS --threads=8 --time=60 run
# 紧接着立刻再跑一轮（数据已热）
sysbench /usr/share/sysbench/oltp_read_only.lua $SB_OPTS --threads=8 --time=60 run
```

预期：第二轮 QPS 更高、`Innodb_buffer_pool_reads` 骤减 → 理解命中率为什么重要。

**阶段 4：极端并发（观察性能坍塌）**

```bash
# threads = 2×CPU核数、4×CPU核数 各跑一轮，例如 16 核机器：
sysbench /usr/share/sysbench/oltp_read_write.lua $SB_OPTS --threads=32 --time=60 --report-interval=5 run
sysbench /usr/share/sysbench/oltp_read_write.lua $SB_OPTS --threads=64 --time=60 --report-interval=5 run
```

**阶段 5：收尾清理**

```bash
sysbench /usr/share/sysbench/oltp_read_write.lua $SB_OPTS cleanup
mysql -usb -pSb_Test_123 -e "DROP DATABASE sbtest; DROP USER 'sb'@'localhost';"
```

### 6.6 结果记录模板

| 轮次 | 脚本 | threads | QPS | TPS | 95%延迟(ms) | row_lock_waits 增量 | Threads_running 峰值 | 结论一句话 |
|---|---|---|---|---|---|---|---|---|
| 1 | rw | 4 |  |  |  |  |  |  |
| 2 | rw | 8 |  |  |  |  |  |  |
| 3 | rw | 16 |  |  |  |  |  |  |
| 4 | rw | 32 |  |  |  |  |  |  |
| 5 | ro | 8 |  |  |  |  |  |  |
| 6 | wo | 8 |  |  |  |  |  |  |
| 7 | ro | 8(冷) |  |  |  |  |  |  |
| 8 | ro | 8(热) |  |  |  |  |  |  |

### 6.7 注意事项

1. **不要在生产库跑**，只在专用测试实例上做
2. 每轮之间等 `Threads_running` 回落到 1 再开始
3. 计数器增量需在压测前后各取一次手动差分
4. 延迟从个位数涨到几百 ms 说明已到瓶颈，不用再加线程
