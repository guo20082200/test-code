# MySQL Traffic 指标总结

> 适用版本：MySQL 8.4（经典客户端/服务器协议，3306 端口）

## 1. 定义

Traffic 面板展示的是 **MySQL 服务器与客户端之间的网络字节流量**，即"收 + 发"两个方向的速率曲线：

| 方向 | 状态变量 | 含义 |
|---|---|---|
| 入（Received/In） | `Bytes_received` | 客户端**发给**服务器的字节：SQL 语句、INSERT 数据体、协议包等 |
| 出（Sent/Out） | `Bytes_sent` | 服务器**返回给**客户端的字节：结果集行数据、结果集元数据、协议开销等 |

一句话：**入方向看客户端提交压力，出方向看结果集大小**。

## 2. 计数机制

### 2.1 MySQL 服务端：逐包实时累加

- 两个变量是**单调递增的累计计数器（counter）**，自服务器启动以来累加，**从不减少**，仅在重启时归零。
- 计数是**事件驱动**的：每读/写一个网络包立刻原子累加（源码位于 `sql/net_serv.cc`），不丢数据、没有采样损失。
- 计数粒度为**协议包级别**，包含 4 字节包头、OK/EOF 包等所有协议开销。

### 2.2 监控端（DBeaver）：定期读数 + 差分

完整链条：

```text
MySQL 记账（逐包累加） → SHOW GLOBAL STATUS 读账（返回累计值）
→ 监控端算流水（相邻两次读数相减） → 画成速率图
```

- `SHOW GLOBAL STATUS` 本身**不做任何计算**，只返回当前累计值。
- "差值/速率"是监控端二次加工的：`速率 = 本次累计值 − 上次累计值`。

### 2.3 DBeaver 的具体实现

定义在源码 `plugins/org.jkiss.dbeaver.ext.mysql/plugin.xml`：

```xml
<mapQuery id="mysql.query.status" updatePeriod="1000">SHOW GLOBAL STATUS</mapQuery>

<dashboard id="mysql.traffic" mapQuery="mysql.query.status" label="Traffic"
    calc="delta" value="bytes"
    mapKeys="Bytes_sent,Bytes_received" mapLabels="Sent,Received"
    measure="Kb/s" showByDefault="true" .../>
```

要点：每 1 秒执行一次 `SHOW GLOBAL STATUS`，取 `Bytes_sent`/`Bytes_received` 两个 key，做 delta 差分，以 KB/s 绘制，默认保留 300 个采样点。

## 3. 统计范围（易误解处）

**计入：**
- 客户端/服务器协议层的所有应用数据（语句文本、数据体、结果集、协议头）
- 监控轮询查询自身（`SHOW GLOBAL STATUS` 的查询与结果也被计入）

**不计入：**
- 复制流量（binlog 传输走独立复制线程）
- Group Replication / InnoDB Cluster 内部通信
- X Protocol（33060）流量（有自己的 `Mysqlx_bytes_received` / `Mysqlx_bytes_sent`）

因此 **Traffic ≠ 网卡流量**。差异大时先查复制带宽。

## 4. 如何解读

### 4.1 In/Out 比值与形态

| 形态 | 典型含义 | 排查方向 |
|---|---|---|
| 入高、出低 | 写入型负载：批量导入、ETL | binlog/redolog 压力、刷脏、主从延迟 |
| 出高、入低 | 读取型负载：大结果集、`SELECT *`、缺分页 | 慢查询日志找大结果集 SQL |
| 出突然暴涨 | 某查询开始返回海量数据（索引失效、WHERE 丢失）——**最常见的事故信号** | 先抓 slow log |
| 入突然暴涨 | 上游疯狂重试、bulk load、连接池泄漏重复提交 | 检查应用侧行为 |
| 流量归零 | 应用断连、网络故障或实例挂了 | 结合 `Threads_connected` 判断 |

经验法则：OLTP 系统出/入通常在 **2~10 倍**；突然变成 100 倍，几乎必是大结果集查询。

### 4.2 与其他面板联动

```text
Traffic + QPS:
    QPS 涨、流量不涨 → 查询变"轻"（点查/缓存命中）
    QPS 不涨、流量涨 → 单条查询变"重"（结果集变大）
Traffic + Sessions:
    连接不变、流量降 → 存量连接空闲化
    连接暴涨、流量不涨 → 大量空闲连接/连接池配置问题
Traffic + InnoDB I/O:
    流量平稳但磁盘读暴涨 → buffer pool 太小/索引缺失/缓存未预热
```

## 5. 指标的作用与使用场景

一句话：**QPS 告诉你数据库有多忙，Traffic 告诉你数据库在搬运多少数据**。前者看负载量，后者看负载质。

### 5.1 故障快速定位（最常用）

| 信号 | 结论 |
|---|---|
| `Bytes_sent` 突然暴涨 | 某查询开始返回海量数据（索引失效、WHERE 被删、`SELECT *` 拉全表）——最常见的线上事故，往往比 CPU 告警出现更早 |
| `Bytes_received` 突然暴涨 | 上游批量灌数、疯狂重试，或连接池泄漏导致重复提交 |
| 流量突然归零 | 应用断连、网络故障或 MySQL 挂了 |

流量曲线的**突变点**往往就是事故起点，用于对时间线定位非常快。

### 5.2 给负载"定性"

看 In/Out 比值即可判断这台库的角色：

- 入多出少 → 写入型（日志库、采集库、ETL 目标端）
- 出多入少 → 读取型（报表库、API 后端）
- 都小且平稳 → 空闲/低频业务

接手陌生服务器时，这是最快的画像手段。

### 5.3 区分查询变"多"还是变"重"

```text
QPS 涨、流量不涨  → 查询变轻了，量在增（容量规划问题）
QPS 平、流量涨    → 查询变重了，单条返回数据变多（SQL 质量问题）
两者同步平稳上涨 → 真实业务增长（扩容问题）
```

三种情况处理方式完全不同，Traffic + QPS 对照是区分它们的关键。

### 5.4 容量规划与硬件选型

- 出方向持续逼近网卡带宽（1Gbps ≈ 125MB/s）→ 该做压缩协议、读写分离或升万兆
- 入方向大 → 重点优化写入路径（批量提交、redolog/binlog 配置）
- 结合 buffer pool 命中率：流量平稳但磁盘读涨 → 该加内存了

### 5.5 成本监控

云数据库（RDS 等）流量直接计费，Traffic 面板是账单的实时预览，出方向大流量场景（导数、报表）可直接换算成钱。

### 5.6 发现"看不见的消耗"

流量对不上业务量，就一定有东西在偷跑——失控的监控 agent、定时任务反复拉全表、忘关的轮询客户端（本机实测中 DBeaver 面板空闲时仍产生 16KB/s 即为例证）。其他指标很难发现这类"无人使用却在消耗"的问题，这是 Traffic 最独特的价值。

## 6. 实用诊断 SQL

```sql
-- 当前流量计数
SHOW GLOBAL STATUS LIKE 'Bytes%';

-- 找大结果集 SQL（按返回行数排序）
SELECT DIGEST_TEXT, COUNT_STAR, SUM_ROWS_SENT,
       SUM_ROWS_SENT / COUNT_STAR AS avg_rows_per_exec
FROM performance_schema.events_statements_summary_by_digest
ORDER BY SUM_ROWS_SENT DESC LIMIT 10;

-- 按账号拆分流量（定位哪个应用在拉数据；数值随会话结束聚合进表）
SELECT USER, HOST,
       ROUND(MAX(CASE WHEN VARIABLE_NAME='Bytes_received'
                      THEN CAST(VARIABLE_VALUE AS UNSIGNED) END)/1024/1024, 2) AS mb_in,
       ROUND(MAX(CASE WHEN VARIABLE_NAME='Bytes_sent'
                      THEN CAST(VARIABLE_VALUE AS UNSIGNED) END)/1024/1024, 2) AS mb_out
FROM performance_schema.status_by_account
WHERE VARIABLE_NAME IN ('Bytes_received','Bytes_sent')
GROUP BY USER, HOST
ORDER BY mb_out DESC LIMIT 10;
```

## 7. 注意事项

- **服务器重启**：计数器归零，重启后第一个差分点不可信（负值/异常跳变）。
- **观察者效应**：开着 DBeaver Dashboard 本身就产生约 16KB/s 持续流量 + 每秒一次查询；生产环境建议只在从库/监控节点开实时面板。
- **精度 = 采样间隔**：1s 采样会把秒内抖动平均掉，可在面板设置调 `updatePeriod`。
- **容量参考**：单实例出方向持续接近百 MB/s 已非常重；优化顺序：压缩协议 → 结果集瘦身 → 读写分离 → 升级网络。云数据库流量通常计费，Traffic 也是成本指标。

## 8. 本机实测记录（2026-12-04，MySQL 8.4.13 @127.0.0.1）

每 1 秒采样一次 `SHOW GLOBAL STATUS LIKE 'Bytes%'`，共 30 次（10:31:55 → 10:32:24）：

| 方向 | 平均 | 峰值 | 谷值 | 总量 |
|:---|---:|---:|---:|---:|
| 入方向 Received | 140 B/s | 241 B/s | 37 B/s | 4,062 bytes |
| 出方向 Sent | 12,816 B/s | 16,188 B/s | 251 B/s | 371,659 bytes |

观察结论：
- 30 个样本中计数器**单调递增**，验证"只累加、不减少"。
- 出方向存在稳定的 ~16KB/s 周期性流量，节拍约 1 次/秒——与 DBeaver Dashboard 每秒轮询一次 `SHOW GLOBAL STATUS`（返回约 500 行，约 16KB）完全吻合，即"观察者效应"的实证。
- 排除监控轮询后，真实业务流量接近 0（空闲开发库）。

原始数据：`mysql_bytes_traffic_samples.csv` / `mysql_bytes_traffic_samples.md`

## 9. 参考链接

- [DBeaver Dashboards 文档](https://dbeaver.com/docs/dbeaver/Dashboards/)
- [DBeaver 源码 - MySQL plugin.xml](https://github.com/dbeaver/dbeaver/blob/devel/plugins/org.jkiss.dbeaver.ext.mysql/plugin.xml)
- [MySQL 8.4 手册 - Server Status Variables](https://dev.mysql.com/doc/refman/8.4/en/server-status-variables.html)
