
## 二、主从复制（必考）

4. 复制原理完整链路：
   - 主库 binlog → dump 线程 → 从库 IO 线程（relay log）→ SQL 线程回放；
   - 半同步复制（semi-sync）与异步复制的差异与崩溃窗口；
   - `sync_binlog=1` + `innodb_flush_log_at_trx_commit=1` + 半同步的组合是什么（组提交 + 主从均不丢）？
5. 主从延迟追问链（必考）：
   - 延迟指标怎么看（`SHOW SLAVE STATUS` 的 Seconds_Behind_Master 的局限）；延迟产生的根因清单：大事务、DDL、单线程 SQL 回放、从库负载、锁冲突、机器差异；
   - 并行复制（MTS）：`slave_parallel_workers`、基于库的并行 vs 基于 WRITESET 的并行（`slave_parallel_type=LOGICAL_CLOCK`），为什么后者能跨库并行；
   - 延迟治理方案：拆分大事务、读写分离路由（延迟敏感走主库）、强制走主、并行复制调优、从库扩展；
   - 场景题：双十一期间从库延迟 30 秒导致报表数据不准，你的止损与根治方案。
6. 复制拓扑与切换：
   - 主主复制（双写）的冲突风险；一主多从 + 级联复制的场景；
   - 主从切换流程（MHA / MGR / 手动 failover）：切换时怎么保证不丢数据（等 binlog 追平 / 半同步 / 5.7 的 `WAIT_FOR_EXECUTED_GTID_SET`）；
   - GTID 复制 vs 基于位点（file+pos）复制：GTID 解决什么问题（自动定位位点）、`gtid_executed` 与跳过错误事务（`gtid_purged`）。
7. 读写分离架构：
   - 应用层路由（Sharding-JDBC）vs 中间件（ProxySQL / MyCat / MaxScale）的对比；
   - 延迟导致的读写不一致（写完马上读）处理：强制路由主库、延迟容忍、缓存桥接；
   - 从库负载均衡与故障摘除的机制（ProxySQL 健康检查）。