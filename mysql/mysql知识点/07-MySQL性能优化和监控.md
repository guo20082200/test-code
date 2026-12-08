

## 五、性能优化与监控

16. 性能优化方法论（给一个真实案例模板）：
    - 一条 SQL 从慢到快的完整优化流程：EXPLAIN → 索引调整 → 改写 SQL → 参数调整 → 架构调整（缓存/分库）逐级升级的决策依据；
    - 批量操作优化：`INSERT ... VALUES` 多条合并、批量 UPDATE 的分批（大事务拆小）、`LOAD DATA`。
17. 参数调优清单：连接数（max_connections 与线程池）、innodb_buffer_pool_size（>75% 物理内存的经验与依据）、innodb_io_capacity 与刷脏（innodb_max_dirty_pages_pct）、sort_buffer_size/join_buffer_size 的合理值（为什么不能盲目调大——per-session 内存）。
18. 监控体系：核心指标清单（QPS、TPS、连接数、慢查询数、Buffer Pool 命中率、复制延迟、磁盘 IO 与容量）；哪些告警必须配、误报怎么治理；`performance_schema` / `sys` 库的常用排查语句。
19. 磁盘与容量规划：IOPS 与延迟对 MySQL 的影响（机械盘 vs SSD vs NVMe）、redo/undo/binlog 的 IO 模式差异、磁盘空间告警的紧急处理（删 binlog/扩容/迁移）。
20. 场景题：
    - 线上数据库 CPU 100% 的完整排查树（慢 SQL 定位 → explain → 优化 → 兜底限流）；
    - 从库磁盘要满了，但 binlog 又必须保留两天——给出方案（压缩、异地存储、重新评估保留策略）；
    - 给一个"月度千万级新增流水表"做容量规划与归档设计。
