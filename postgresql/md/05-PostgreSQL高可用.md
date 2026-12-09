# PostgreSQL 高可用面试题（含答案）

> 流复制、synchronous_commit 同步复制、pg_rewind 见《04-PostgreSQL的主从复制》；对照 MySQL 生态（MHA/MGR/Orchestrator）见《05-MySQL高可用》；备份底层 WAL 归档见《03-PostgreSQL的日志体系》。

## 目录

1. 高可用总览：RPO/RTO、脑裂与 fencing
2. Patroni 深入：DCS、选举、watchdog 与 PITR 集成
3. repmgr / pg_auto_failover / Stolon 与选型表
4. Failover 细节：选举流程、lost branch 与 RPO=0
5. 流量层：HAProxy + Keepalived/VIP 的读写分离
6. 连接池与中间件：pgbouncer / Pgpool-II 对照 ProxySQL
7. 防误删与数据兜底：PITR 备份三件套与"闪回"受限
8. 仲裁与 quorum、双数据中心、云上 RDS HA
9. 场景题：设计 PostgreSQL 高可用与灾备方案
10. 备份验证与备份监控：三层验证、告警指标与演练 SOP

## 问题索引

| 编号 | 问题 | 关键词 |
|---|---|---|
| [Q1](#q1-高可用总览) | PG 高可用方案怎么分梯队？RPO/RTO 是什么？脑裂怎么防？fencing 有哪几层？ | RPO、RTO、脑裂、STONITH、promote 前 fencing |
| [Q2](#q2-patroni-深入) | Patroni 为什么最主流？DCS/选举/watchdog/patronictl/PITR 集成分别解决什么？ | etcd、租约、softdog、patronictl、synchronous_mode |
| [Q3](#q3-repmgr-pg_auto_failover-stolon) | repmgr、pg_auto_failover、Stolon 的架构差异？四方案怎么选型？ | 仲裁模型、fencing 能力、对比表 |
| [Q4](#q4-failover-细节) | 自动故障转移的完整流程？lost branch 怎么处理？RPO=0 怎么达成？ | DCS 租约、候选选择、pg_rewind、同步模式 |
| [Q5](#q5-流量层) | 切换后流量怎么跟过去？HAProxy 怎么感知主备角色？VIP 方案的坑？ | REST API、httpchk、Keepalived、VRRP |
| [Q6](#q6-连接池与中间件) | pgbouncer / Pgpool-II / HAProxy 怎么分工？三种池化模式对 prepared statement 的影响？ | session/transaction/statement、查询路由、对照 ProxySQL |
| [Q7](#q7-防误删与数据兜底) | 备份三件套怎么选？PITR 恢复步骤？PG 有闪回吗？延迟从库的定位？ | pgBackRest、barman、WAL-G、recovery_target_time |
| [Q8](#q8-仲裁与双数据中心) | quorum 怎么摆？双数据中心怎么部署？云 RDS HA 是什么原理？ | DCS 奇数节点、witness、Aurora、MySQL 对照表 |
| [Q9](#q9-场景题设计高可用与灾备) | 场景题：同城双机房 + 异地灾备，RPO/RTO 定标、架构、切换预案、演练？ | 分级定标、Patroni+etcd、切换 checklist |
| [Q10](#q10-备份验证与备份监控) | 备份成功就等于有备份吗？怎么验证可恢复？要监控哪些指标？ | pg_verifybackup、restore drill、pg_stat_archiver |

## 考点导览（追问链 → 题目）

1. 方案选型追问链：RPO/RTO 定义与方案梯队 → Q1；Patroni 架构与 DCS 选举 → Q2；repmgr/pg_auto_failover/Stolon 对比 → Q3；仲裁与双 DC → Q8。
2. Failover 追问链（必考）：自动切换完整流程与 fencing → Q4；lost branch 与 pg_rewind（呼应《04》Q5）→ Q4；RPO=0 与同步模式 → Q4；流量跟随 → Q5。
3. 中间件追问链：pgbouncer 三种池化与 prepared statement → Q6；Pgpool-II vs HAProxy 分工、对照 ProxySQL → Q6。
4. 数据兜底追问链：备份三件套与 PITR → Q7；PG 无 undo 的闪回受限与延迟从库 → Q7；综合架构场景题 → Q9。
5. 备份治理追问链：**"备份成功 ≠ 可恢复"三层验证**（完整性/可恢复性/端到端）→ Q10；`pg_verifybackup` 与 `pg_stat_archiver` 的具体用法 → Q10；告警指标体系与月度 restore drill 的 SOP → Q10。

---

## Q1. 高可用总览

**问题：** PostgreSQL 的高可用方案分哪几个梯队？RPO/RTO 怎么定义？脑裂是怎么发生的？fencing 有哪几层？

**答案：**

### 一、先定两个指标：RPO / RTO

```text
RPO (Recovery Point Objective): 故障后最多容忍丢多少已提交数据
  RPO=0      → 一条已提交事务都不能丢
  RPO=5min   → 最多丢 5 分钟内的写入
RTO (Recovery Time Objective):  故障后最多容忍宕多久
一切 HA 选型都从这两个指标倒推; PG 的默认形态是"异步流复制 + 人工 promote",
RPO>0 / RTO=分钟~小时级 —— 一切 HA 组件都是在给这个底座加装"探测/仲裁/fencing/切流"
```

### 二、方案梯队对比表

| | 脚本化流复制（手切） | repmgr / pg_auto_failover | **Patroni + DCS** | 云 RDS HA |
|---|---|---|---|---|
| 复制底座 | 流复制（异步/同步，《04》Q2） | 同左 | 同左 + 托管同步模式 | 平台实现（同步存储复制/类同步） |
| RPO | 异步 >0；同步 ≈0（挂起语义） | ≈0（有仲裁的同步配置） | **≈0 可达**（synchronous_mode） | ≈0（以厂商 SLA 为准） |
| RTO | 分钟~小时（人工） | 秒~10 秒级自动 | 秒~10 秒级自动 | 秒~2 分钟（平台托管） |
| 仲裁 | 无（人就是仲裁） | monitor/metadata 节点仲裁 | DCS 多数派仲裁 | 平台内置仲裁 |
| fencing | 弱 | 中（pg_auto_failover 内置） | **强（watchdog）** | 平台内置 |
| 适用 | 单机灾备、能接受人工介入 | 轻量集群（2~3 节点） | 生产默认答案 | 免运维、接受厂商锁定 |

### 三、脑裂与 fencing：promote 之前先隔离旧主

```text
脑裂根因: 网络/探测误判 → HA 判定主库死 → 提升新主; 但旧主实际还活着且可写
        → 双主并存接收写入 → WAL 分叉 → 数据无法自动合并

fencing 四层 (由弱到强):
  ① 逻辑隔离:  旧主置 read_only / pg_ctl stop —— 旧主不可达时没人能替你执行, 只防"活着但误判"
  ② 网络隔离:  防火墙/安全组封禁旧主流量 (fencing 代理执行)
  ③ 电源隔离:  STONITH —— 断电/强制重启, 最彻底的物理兜底
  ④ 仲裁隔离:  DCS 多数派/第三方仲裁 (Patroni 的 etcd 多数派, 云平台三节点)
              分区中拿不到多数的一侧自动拒绝服务 → 结构性防脑裂

铁律: pg_ctl promote 新主之前, 必须确认旧主已被 fencing
      —— Patroni 用"DCS 租约 + watchdog"把这条铁律自动化 (Q2/Q4)
```

**面试收束：** 一句话——**PG 高可用 = 流复制底座 + 外挂的"探测/仲裁/fencing/切流"四件事，选型就是看这四件事由谁来做（脚本/轻量工具/DCS/云平台）**；脑裂防线一句话：**promote 前先 fencing 旧主，仲裁决定"谁有权 promote"**；PG 与 MySQL 的对应：MHA 生态 ≈ repmgr/pg_auto_failover，MGR 的多数派语义 ≈ Patroni+DCS（但 PG 共识在集群层不在内核层，见 Q8 对照表）。

---

## Q2. Patroni 深入

**问题：** Patroni 为什么成为事实标准？DCS、leader 选举、watchdog、patronictl、备份恢复集成分别解决什么问题？

**答案：**

### 一、架构：每个节点一个 Patroni 守护进程 + 共享 DCS

```text
          ┌──────────── DCS 集群 (etcd/consul/ZooKeeper/K8s API, 奇数节点) ────────────┐
          │  leader key (含租约 TTL + 任期 epoch) —— 全集群唯一的"谁是主"事实来源        │
          └───────┬──────────────────────────┬──────────────────────────┬─────────────┘
             监控/竞选                     监控/竞选                  监控/竞选
             ┌────┴────┐                ┌────┴────┐                ┌────┴────┐
             │ Patroni │                │ Patroni │                │ Patroni │
             │ ┌─────┐ │                │ ┌─────┐ │                │ ┌─────┐ │
             │ │ PG  │ │ ← 流复制之间互为主备 ──────│ │ PG  │ │◄───────────────│ │ PG  │ │
             └─┴─────┴─┘                └─┴─────┴─┘                └─┴─────┴─┘
              node1(主)                  node2(备)                   node3(备)
```

关键认知：**Patroni 不做复制，只做"复制之上的状态管理"**——流复制还是 PG 自己的（Q4 全套），Patroni 管的是：谁当主、谁当备、参数怎么同步、故障时谁来 promote、promote 前旧主怎么隔离。

### 二、四个核心机制

```text
① DCS 选举与租约:
   Patroni 周期性(loop_wait=10s)续租 DCS 里的 leader key (TTL=30s)
   主库失联/ Patroni 挂掉 → 租约到期 → 幸存节点竞选: 先 fencing 旧主认知,
   再按"复制最全(replay LSN 最新) + priority + 名字"选新主 → 写入新任期 epoch
   任期(epoch)单调递增: 旧主带着过期任期回归时, 立刻被降级 → 防脑裂的关键
② watchdog (softdog, Linux 内核看门狗):
   最坏情况: Patroni 自己卡死/与 DCS 失联, 既无法续租也来不及降级主库
   → softdog 在租约过期前强制 reboot 本机 —— "我自己不可信时, 让硬件杀了我"
   → 这就是 fencing 的自动化兜底, 是 Patroni 敢做自动 failover 的底气
③ patronictl 运维面:
   list(看拓扑) / switchover(计划内切换, 校验lag) / failover(指定候选手动切)
   / reinit(全量重建备库) / edit-config(集群参数存 DCS, 滚动生效)
④ 备份/恢复集成:
   bootstrap.method 支持自定义脚本 —— 集群初始化和"重建备库"可直接走
   pgBackRest/WAL-G 的 restore 或 PITR, 而不是只会 pg_basebackup
```

### 三、RPO=0 与常用标签

```text
synchronous_mode: Patroni 托管 synchronous_standby_names,
  failover 时优先提升"同步备" → 配合《04》Q2 的 remote_flush 实现 RPO≈0
synchronous_mode_strict: 同步备缺失时连主库也拒绝提交 (更硬, 换可用性)
tags: nofailover(该备库不参选) / noloadbalance(不接读流量) / nosync(不当同步备)
```

**面试收束：** 一句话——**Patroni = "DCS 租约管谁是主（任期防脑裂）+ watchdog 管我自己失灵时自杀（fencing 兜底）+ patronictl 管人机接口 + DCS 集中管参数"的状态机**；两个加分点：说出 watchdog/softdog 解决的是"Patroni 自身失灵时旧主杀不掉"的最坏情况；说出 bootstrap 集成 pgBackRest 意味着"重建备库/建集群可以直接从备份恢复"，大库不必走 pg_basebackup。

---

## Q3. repmgr、pg_auto_failover、Stolon 与选型表

**问题：** repmgr、pg_auto_failover（微软）、Stolon 的架构与仲裁模型有什么差异？和 Patroni 怎么选？

**答案：**

### 一、三者架构速览

```text
repmgr (EDB):
  元数据存集群内一个专用库; repmgrd 守护进程监控+自动 promote
  仲裁: 节点间互相投票(兄弟节点共识) —— 没有 DCS, 2 节点必须加 witness 才有第三方
  fencing: 弱(无 watchdog 集成) —— 脑裂风险要靠网络层/人工兜底

pg_auto_failover (微软/Citus 团队):
  keeper(每节点) + monitor(独立小实例, 状态机仲裁者)
  仲裁: monitor 一票裁决 —— 天然第三方, 2 数据节点 + 1 monitor 即成集群
  fencing: 强流程 —— promote 前先确认旧主已被 keeper 停掉(demote)才允许升新
  定位: "两节点高可用"的最简正确解, 状态机公开可审计

Stolon:
  keeper(管本地PG) + sentinel(计算期望状态, 自身选 leader) + proxy(客户端接入点)
  仲裁: DCS(etcd) + sentinel; 自带 proxy 免 HAProxy
  代价: 组件多、收敛慢(故障切换常在十秒级), 社区活跃度近年下降
```

### 二、四方案对比表

| | Patroni | repmgr | pg_auto_failover | Stolon |
|---|---|---|---|---|
| 仲裁 | DCS 多数派（结构性防脑裂） | 节点互投 + witness（弱第三方） | monitor 单点仲裁 | DCS + sentinel |
| fencing | watchdog 自动化，最强 | 弱，靠外部 | 强（先确认旧主降级再升新） | 中 |
| 组件数 | Patroni + DCS | repmgrd（少） | keeper + monitor（少） | keeper+sentinel+proxy（多） |
| 参数/拓扑托管 | DCS 集中托管，滚动生效 | 元数据库 | monitor 托管 | etcd 托管 |
| 生态与文档 | **最主流**，K8s operator 生态通用 | 存量大、文档成熟 | 简单场景与 Citus 搭配 | 存量为主 |
| 最适场景 | 生产默认答案、3+ 节点、K8s | 存量集群、简单监控诉求 | 两节点同城 HA、要可审计的简单性 | 已有 Stolon 存量 |

### 三、选型逻辑

```text
默认答案:      Patroni + etcd(3节点) + HAProxy —— 功能最全、fencing 最硬、生态最大
轻量两节点:    pg_auto_failover —— monitor 仲裁 + 内置 fencing, 比 repmgr 更防脑裂
存量 repmgr:   可继续, 但建议补网络层 fencing 与 witness, 或评估迁移 Patroni
Stolon:        一般只在存量维护; 新建集群没有理由再选它
共同前提:      复制底座参数(《04》Q2/Q4)仍然要自己懂 —— HA 组件不替你懂数据库
```

**面试收束：** 一句话——**四方案的本质差异在"仲裁者是谁 + fencing 谁来做"：Patroni 用 DCS 多数派+watchdog 给出最强组合，pg_auto_failover 用独立 monitor 给出两节点的最简正确解，repmgr 无第三方仲裁（witness 补位）fencing 弱，Stolon 组件多收敛慢**；选型口诀：**默认 Patroni，两节点选 pg_auto_failover，repmgr 是存量**。

---

## Q4. Failover 细节

**问题：** Patroni 自动故障转移的完整流程是什么？lost branch（旧主多出的事务分支）怎么处理？RPO=0 怎么真正达成？双机集群的死结是什么？

**答案：**

### 一、自动故障转移完整流程（Patroni 视角）

```text
① 探测:    leader 侧 Patroni 无法续租 DCS(TTL=30s 内) / 备侧 Patroni 探测主库失败
② fencing: leader key 过期 = 集群判定旧主失格
           - 若旧主还活着但与 DCS 失联: 它看到自己租约丢失 → 主动 demote(read_only)
           - 若连 Patroni 都死了: watchdog softdog 兜底 reboot (Q2 ②)
③ 竞选:   幸存节点按 replay LSN 最新 → priority → 名字 排序, 拿到新任期者胜出
④ promote: 胜者 pg_ctl promote, timeline +1 (《04》Q6), 写 leader key 新 epoch
⑤ 跟随:   其余备库 recovery_target_timeline=latest 自动改指新主
⑥ 切流:   HAProxy 健康检查探到角色变化, 读写流量自然流向新主 (Q5)
全程 RTO: 探测(TTL) + 竞选 + promote, 典型 10~30 秒
```

### 二、lost branch：旧主回归的标准化处理

```text
场景: 异步复制下旧主有已提交事务未同步出去 → 旧主比新主"多一截"
处理路径 (Patroni 自动执行, 人工流程对应《04》Q5):
  ① 旧主回归时被 DCS 过期任期判降级 → 只读
  ② use_pg_rewind: true 时自动 pg_rewind 回拨到分叉点, 再作为备库追新主
     (前提: wal_log_hints=on 或 data checksums —— 建库时就要埋好)
  ③ 不满足 pg_rewind 前提 → 自动重新 pg_basebackup/备份恢复重建 (数据量大时很慢)
  ④ 多出来的事务若不能丢 → 从旧主逻辑导出人工裁决 (这就是异步复制的 RPO 代价)
```

### 三、RPO=0 的达成条件与代价

```text
达成: Patroni synchronous_mode + synchronous_commit=on(remote_flush) (《04》Q2)
      → 已提交事务至少在一个同步备磁盘上; failover 只从同步备里选新主 → 不丢
代价: 同步备不可用时提交挂起 (PG 语义, 不自动降级) —— RPO=0 是拿可用性买的
极端双机: 两台数据节点互相同步备 → 任一台故障提交挂起, 集群瘫痪
        → 必须引入"第三个故障域"破死结: DCS 独立部署 / witness / monitor
        —— 这正是 Q8 仲裁话题的核心: 高可用的下限由最弱的那一票决定
```

**面试收束：** 一句话——**failover 流程背"探测 → fencing → 竞选（LSN 最新优先）→ promote（timeline+1）→ 跟随 → 切流"六步**；lost branch 的答案是**pg_rewind 自动回拨（前提 wal_log_hints/checksums），否则重新克隆**；RPO=0 一句话——**synchronous_mode 用"同步备挂了提交挂起"换"不丢"，双机死结用第三方仲裁（DCS/witness/monitor）来破**。

---

## Q5. 流量层：HAProxy + Keepalived/VIP

**问题：** 故障切换后客户端流量怎么自动跟到新主？HAProxy 如何感知 PG 节点角色？为什么社区更推荐 HAProxy 而不是 VIP 直漂？

**答案：**

### 一、Patroni REST API：角色探针

```text
每个 Patroni 节点监听 8008 端口, 对不同路径返回 200/503:
  GET /primary   → 我是主库时 200   GET /replica → 我是备库时 200
  GET /sync      → 我是同步备       GET /async   → 我是异步备
  GET /health    → PG 可服务
这就是给负载均衡器用的"角色探针" —— 流量跟随的基石
```

### 二、HAProxy 典型配置（读写双端口）

```text
listen pg-write            # 写端口: 只指向当前主库
    bind *:5000
    option httpchk GET /primary
    http-check expect status 200
    default-server inter 3s fall 3 rise 2
    server n1 10.0.0.1:5432 check port 8008
    server n2 10.0.0.2:5432 check port 8008
    server n3 10.0.0.3:5432 check port 8008

listen pg-read             # 读端口: 分散到所有备库(可含主库)
    bind *:5001
    balance leastconn
    option httpchk GET /replica
    ...同上
切换时刻: HAProxy 每 3 秒探测, 新主 promote 后旧主的 /primary 变 503、
新主变 200 → 写流量在 1~2 个探测周期内自动收敛, 客户端只认 5000/5001, 无感知
```

### 三、VIP 方案（Keepalived）与取舍

```text
Keepalived: VRRP 协议在两台 HAProxy 之间漂移一个 VIP → HAProxy 自身高可用
VIP 直漂 PG (无 HAProxy): 脚本探测角色后把 VIP 挪到主库 —— 简单但坑多:
  ① 切换瞬间 TCP 连接全断, 连接池雪崩
  ② VIP 漂移与 promote 不同步的窗口 = 脑裂暴露窗口 (旧主仍持有 VIP)
  ③ 云环境 VRRP 常被禁用, 要用云厂商的浮动 IP/弹性网卡 API
社区推荐: HAProxy 双端口 (无状态探测、读写天然分离), Keepalived 只用来保 HAProxy 自身
对应 MySQL: ProxySQL 健康检查摘除/入池 ≈ HAProxy httpchk; Orchestrator+VIP ≈ VIP 直漂方案
```

**面试收束：** 一句话——**流量跟随的本质是"把角色变成可探测的信号"：Patroni REST API 8008 提供探针，HAProxy 按 /primary /replica 分流读写双端口，切换在探测周期内自动收敛**；VIP 直漂的三个坑（连接雪崩、漂移窗口、云环境禁 VRRP）答出来，说明真踩过生产。

---

## Q6. 连接池与中间件

**问题：** pgbouncer、Pgpool-II、HAProxy 三者怎么分工？pgbouncer 三种池化模式是什么？transaction pooling 为什么会弄坏 prepared statement？对照 MySQL 的 ProxySQL 生态怎么说？

**答案：**

### 一、三者分工（对照 ProxySQL）

| | HAProxy | pgbouncer | Pgpool-II |
|---|---|---|---|
| 定位 | L4 流量分发（不懂 SQL） | **纯连接池**（不解析 SQL） | 重中间件（解析 SQL） |
| 能力 | 读写双端口分流、健康检查 | 连接复用、限流（max_client_conn 默认 100）、轻量认证 | 读写分离、内置 watchdog+VIP、内存查询缓存、在线恢复 |
| 数据路径 | 转发 TCP 字节流 | 复用后端连接执行 SQL | 逐条解析/改写/路由 |
| 代价 | 几乎无 | 极低 | 高（复杂、历史稳定性问题、单点风险） |
| MySQL 对应 | ——（ProxySQL 兼职） | ProxySQL 的连接池部分 | **ProxySQL 整体**（路由+缓存+HA） |

```text
结论句: MySQL 有 ProxySQL 一件全包, PG 生态没有等价单件 ——
        实践组合 = HAProxy(路由/HA) + pgbouncer(池) [+ Pgpool-II 仅在真需要 SQL 路由/缓存时]
```

### 二、pgbouncer 三种池化模式

| 模式 | 连接归还时机 | 兼容性 |
|---|---|---|
| session（默认） | 客户端断开才归还 | 全兼容，池化效果最差 |
| transaction | 每个事务结束归还 | **破坏会话级状态**（见下），生产主流 |
| statement | 每条语句结束归还 | 只适合无事务的简单场景 |

```text
transaction 模式会破坏的会话级功能 (必答):
  ① PREPARE 命名预编译语句 / DECLARE 游标 —— 语句可能在另一个后端连接上执行
  ② SET/RESET 会话参数、advisory lock (会话级)、LISTEN/NOTIFY、临时表
  ③ 协议级扩展查询(未命名 prepared statement)—— pgbouncer 1.21+ 支持
     (max_prepared_statements=200, 自动在执行所在的后端连接上重新 PREPARE)
     —— 这是 1.21 后 transaction 模式大规模落地的关键解锁
```

### 三、Pgpool-II 什么时候才用

```text
用: 多语言应用统一读写分离(应用自己不会路由)、要内置查询缓存、
    不想引入 HAProxy+pgbouncer 两个组件
不用: OLTP 高并发低延迟(逐条解析开销)、复杂 SQL 占比高(解析误判路由)、
      要求故障切换精细控制(Patroni+HAProxy 更稳)
```

**面试收束：** 一句话——**PG 中间件分工是"HAProxy 管流量、pgbouncer 管连接、Pgpool-II 管 SQL"**；pgbouncer 必考点：**session/transaction/statement 三种池化，transaction 模式破坏命名 prepared statement/SET/advisory lock/LISTEN，1.21+ 的 max_prepared_statements 才把协议级预编译救回来**；对照 ProxySQL 的结论——PG 用"轻件组合"替代"MySQL 重件单件"。

---

## Q7. 防误删与数据兜底

**问题：** 备份工具三件套怎么选？PITR 恢复到任意时间点的步骤？PG 有没有 MySQL 那样的闪回？延迟从库在兜底体系里是什么定位？

**答案：**

### 一、备份工具三件套（对照 XtraBackup 生态）

| | pgBackRest | barman | WAL-G |
|---|---|---|---|
| 语言/形态 | C + Perl，独立进程 | Python（EDB） | Go，云原生 |
| 能力 | 并行备份/恢复、增量+差异、压缩加密、S3/GCS/Azure、备份校验 | 流式/rsync 备份、WAL 归档托管、Web UI | 云对象存储优先、增量（delta）、去重 |
| 定位 | **事实标准**，大库首选 | 功能全、EDB 生态 | 已有云存储设施、多数据库统一（PG/MySQL/MS SQL） |
| 原生补充 | pg_basebackup：裸工具，小库/搭建备库用（`-X stream` 相当于"追 redo"） | 同左 | 同左 |

### 二、PITR：恢复到任意时间点（对应 MySQL"全备+追 binlog"）

```text
前提: pg_basebackup/pgBackRest 全量备份 + 连续 WAL 归档
      (archive_mode=on 默认 off + archive_command / pgBackRest archive-push)
① 恢复全量备份到隔离实例 (绝不在生产上操作)
② 写 recovery.signal 文件 (PG12+), 配置:
     restore_command = 'pgbackrest archive-get %f %p'
     recovery_target_time = '2026-12-08 14:59:59+08'   (误删发生前一刻)
     —— 也支持 recovery_target_lsn / _name(还原点) / _xid
     recovery_target_action = pause (默认: 到点暂停, 人工核验后再 promote)
③ 启动实例 → 回放 WAL 到目标点 → 核验 → promote → 从中导出误删数据导回生产
比 MySQL 顺的地方: 目标点是"原生参数" (recovery_target_time),
不需要像 mysqlbinlog --stop-position 那样手工裁剪 binlog 流
```

### 三、PG 没有"闪回"：无 undo 的代价与替代

```text
根因: PG 的 MVCC 靠"新版本 + vacuum 清死元组", 没有 undo 日志 → 没有原生 flashback
替代路径 (按优先级):
  ① 延迟从库: recovery_min_apply_delay='1h' (《04》Q6) —— 误删 1 小时内直接导回, 最快
  ② PITR 到临时实例 + 逻辑导回 —— 通用主干, 分钟~小时级
  ③ pg_dirtyread: 读 vacuum 尚未清理的死元组 (非官方扩展, vacuum 跑过就失效, 只能抢救)
  ④ 逻辑解码: 用 pgoutput/wal2json 把 WAL 变更流解析出来人工生成逆向 SQL (工程复杂)
对应 MySQL: binlog 逆向 flashback 工具链很成熟 —— 这一点 MySQL 体验好于 PG,
PG 的正确姿势是"用延迟从库 + PITR 演练把恢复时间做短", 而不是追求闪回
```

**面试收束：** 一句话——**PG 兜底体系 = "pgBackRest 三件套管备份 + PITR 原生时间点恢复管精度 + 延迟从库管速度"**；无 undo 意味着**没有真闪回**，pg_dirtyread 只是 vacuum 前的抢救手段；答题亮点：PITR 的 recovery_target_time + recovery_target_action=pause 是"恢复后先核验再升主"的安全设计，比裸追 binlog 少踩坑。

---

## Q8. 仲裁与双数据中心、云上 RDS

**问题：** DCS/quorum 节点怎么摆放？两个数据中心怎么部署高可用？云 RDS 的 HA 是什么原理？PG 方案与 MySQL 生态（MHA/MGR/Orchestrator）怎么对照？

**答案：**

### 一、仲裁：多数派摆放是结构问题不是参数问题

```text
DCS(etcd 等)必须奇数节点且跨故障域: 3 节点摆 2 机房(2+1) 只防主机房故障;
  若"2 个 DCS + 主库"都在机房 A → A 整体故障时 DCS 失去多数 → B 侧永远选不出新主
  → 双机房正解: 3 故障域 (A/B 两机房 + 第三机房云主机跑仲裁, 或 K8s API server 当 DCS)
2 节点数据集群死结 (Q4): 数据节点互为同步备会互相卡死 → 数据节点至少 3 台,
  或 2 台 + 独立第三方仲裁(witness/monitor/DCS) —— 高可用的下限 = 最弱一票的可用性
```

### 二、双数据中心部署

```text
同城双 DC (RTT ≤ 2ms):
  Patroni 3 数据节点 + etcd 3 节点按 2+1 跨 DC 摆放 (DC3 或第三方云放 1 票仲裁)
  同步复制 remote_flush 可开 → RPO≈0; DC1 全灭 → DC2 + 第三票选出新主
跨城双活 (RTT > 10ms):
  跨城只能异步复制 (同步的 RTT 代价吞掉写入吞吐) → 接受 RPO 秒级
  跨城从库仅作灾备底座, 切换必须人工决策 (防"城市级故障误判"造成数据丢失)
```

### 三、云 RDS HA 与 MySQL 生态对照表

| MySQL 生态 | PostgreSQL 对应 | 差异点 |
|---|---|---|
| MHA（脚本+补偿） | repmgr / pg_auto_failover | PG 工具普遍自带仲裁，MHA 无 |
| MGR（内核多数派，RPO=0） | **无内核级共识**；Patroni synchronous_mode 或 Aurora 类存储仲裁 | PG 共识在集群外挂层，MySQL 在内核层 |
| Orchestrator（拓扑编排） | Patroni + patronictl / DCS | Patroni 更重 fencing |
| 半同步 AFTER_SYNC | synchronous_commit=remote_write/on | PG 备库全挂会挂起提交（不降级） |
| ProxySQL（路由+池） | HAProxy + pgbouncer（+ Pgpool-II） | PG 无单件等价 |
| XtraBackup + binlog PITR | pgBackRest / barman / WAL-G + PITR | PG 恢复目标点是原生参数 |
| 云 RDS Multi-AZ | RDS Multi-AZ / Aurora（6 副本 3 AZ 存储仲裁）/ Cloud SQL HA | 原理同构：存储层同步复制 + 平台仲裁切换 |

**面试收束：** 一句话——**仲裁是结构问题：DCS 奇数节点必须跨"故障域"摆放，双机数据集群必须引入第三票**；双 DC 记住分水岭——**同城可同步（RPO≈0），跨城只能异步（RPO 秒级 + 人工切换）**；对照表的总结论：**MySQL 把共识/路由做进内核与中间件，PG 把它们留给外挂生态（Patroni/HAProxy），各层功能一一对应**。

---

## Q9. 场景题：设计高可用与灾备方案

**问题：** 场景题：核心交易库要求数据不丢、机房级故障可自动切换，另需防误删与城市级灾备——给出 RPO/RTO 定标、架构、切换预案与演练计划。

**答案：**

### 一、第一步：和业务分级定标（不是拍脑袋）

```text
核心交易库:  RPO=0,       RTO≤60s   → Patroni + synchronous_mode + HAProxy
一般业务库:  RPO≤5min,    RTO≤10min → Patroni 异步复制 + 自动切换
报表/日志库: RPO≤1h,      RTO≤4h    → 异步 + 人工切换即可
产出物: 每级库的 RPO/RTO 写进 SLA, 演练用实测值校准 (RTO 实测 = 探测+切换+应用重连)
```

### 二、架构：同城 Patroni 三节点 + 异地级联 + 延迟备 + 备份

```text
   机房A                      机房B                    机房C(异地)
   PG-node1(主) ←─ 同步remote_flush ─→ PG-node2(同步备)   PG-node3(异步备)
        │                                  │                └→ 级联: 延迟备(delay 1h, 防误删)
        └── etcd×2                         └── etcd×1 ← 第三票在机房B或云仲裁
             └──────── DCS 多数派跨 A/B 两域 ────────┘
   写流量 → HAProxy:5000(/primary)   读流量 → HAProxy:5001(/replica)
   HAProxy×2 + Keepalived VIP (HAProxy 自身 HA)

四层防线, 每层故障域有归属:
  同步复制+多数派:  主机故障        → RPO=0, RTO 10~30s
  双机房布局:       机房级故障      → RPO=0 (同步备在 B), 自动切换
  异地异步+延迟备:  城市级灾难/误删 → RPO 秒级 / 误删 1h 内拦截
  pgBackRest+PITR:  复制链路全坏/大面积误操作 → 最后底线
```

### 三、切换预案（checklist 化）与演练

```text
计划内切换 (版本升级/维护):
  ① pre-check: patronictl list 全员 streaming、replay 延迟≈0、无长事务
  ② patronictl switchover --candidate=node2 (等追平再切, 自动 fencing 旧主)
  ③ 观察 5~10 分钟 → 旧主以备库身份回归 (Patroni 自动 pg_rewind)
故障切换 (真宕机): 自动发生(Q4 六步); 事后人工确认 lost branch 是否丢事务
每步写明: 执行人 / 预期时限 / 回退条件 —— 预案不落 checklist 等于没有
演练:
  月度:   pgBackRest PITR 恢复到隔离实例 (实测恢复耗时, 校验 RTO 底线)
  季度:   生产 switchover 演练 + HAProxy 收敛时间实测
  半年:   故障注入 (kill 主库进程/断机房网络) → 验证 watchdog/切换/告警全链路
  纪律:   每次演练出复盘报告 → 修订预案与 SLA → 下轮闭环
```

**面试收束：** 一句话——**方案的骨架是"指标分级定标 → Patroni(同步模式+DCS 跨域仲裁) 定 RPO=0 与自动切换 → HAProxy 定流量收敛 → 延迟备+PITR 定误删与底线 → 演练把纸面值变实测值"**；PG 特有的两个加分点：同步备故障时"提交挂起"的可用性代价要提前和业务对齐（Q4）；异地跨城只能异步、切换必须人工决策。

---

## Q10. 备份验证与备份监控

**问题：** 备份成功就等于有备份吗？怎么验证一个备份真的能恢复？日常要监控哪些指标、怎么定告警？

**答案：**

### 一、核心认知：未验证的备份不算备份

```text
三个层次，逐层严格（大多数人只做到第 1 层）:
  ① 备份任务成功     → 命令退出码 0（最弱，可能是"空备份"也返回 0）
  ② 备份内容完整     → 文件 checksum + WAL 范围覆盖（能验证出来）
  ③ 备份可恢复       → 真的起一个实例恢复成功 + 数据校验通过（唯一算数的）

真实事故分布（都源于只做第 1 层）:
  - archive_command 用 cp 且吞掉错误 → 归档早就断了，pg_wal 堆满才发现
  - 备份文件损坏（磁盘/传输）→ 恢复时报 "invalid checkpoint record"
  - 保留策略删掉了最老全备但 WAL 留着 → 从任何全备都接不上，无法 PITR
  - 备份与生产同盘同机房 → 机房级故障一份不剩
  - 从未演练 → 恢复时缺扩展/权限/表空间目录，RTO 直接翻倍
```

### 二、三层验证的具体做法

```text
【第 1 层】每次备份后自动做完整性校验:
  pg_verifybackup /backup/base            # PG13+ 内置
    → 按 backup_manifest 逐文件校验 checksum + 确认 WAL 段齐全 + 校验系统标识
  pgBackRest:  pgbackrest --stanza=main check      # 快速检查（配置/归档可达）
               pgbackrest --stanza=main verify --repo=1   # 全量校验 checksum
  WAL 归档连续性:
    SELECT archived_count, failed_count, last_archived_wal, last_failed_wal
    FROM pg_stat_archiver;                # failed_count 增长 = 立即告警
    ls $PGDATA/pg_wal/archive_status/*.ready | wc -l   # .ready 积压 = 归档堵塞
  数据页校验和（前提 initdb -k / data_checksums=on）:
    pg_checksums --check -D /var/lib/pgsql/16/data    # 需停库；发现坏页立刻从备库重做

【第 2 层】周期性 restore drill（真正验证"能恢复"）:
  ① 若用 pg_basebackup，先拷贝整个备份目录到隔离路径；若用 pgBackRest/WAL-G，走 restore 命令
  ② 起临时实例（同一台机不同 port + 不同 PGDATA，绝不碰生产）
     recovery_target_time = '2026-12-01 00:00:00+08'   # 顺带验证 PITR
     recovery_target_action = 'promote'
  ③ 校验四件事（缺一不可）:
     时间点:   SELECT pg_last_xact_replay_timestamp();  是否命中目标时间
     行数:     关键表 count(*) 与生产基线对比（允许差异要有解释）
     内容:     抽样关键行/聚合校验和（sum/md5）比对
     完整性:  扩展版本、权限、表空间、序列当前值、触发器/函数是否存在
  ④ 记录: 全流程耗时 = 实测 RTO；恢复到的点 = 实测 RPO
  ⑤ 销毁临时实例，输出演练报告

【第 3 层】端到端链路验证（验证"备份真到了异地"）:
  备份 → 上传对象存储 → 从对象存储拉回 → 恢复 → 校验 → 销毁
  → 只验证本地备份目录，等于没验证"异地可用性"
```

### 三、监控指标与告警（对应 MySQL 的备份监控）

| 指标 | 采集来源 | 告警阈值 |
|---|---|---|
| 最近一次成功全备距现在多久 | `pgbackrest info --output=json` / 备份系统 API | > 2 倍备份周期（如日备 → >48h） |
| 备份体积突变 | 同上 | 环比 ±30%（膨胀/漏备份/压缩失效） |
| **WAL 归档失败次数** | `pg_stat_archiver.failed_count` | **任何增长即 P1**（最关键的备份告警） |
| 归档延迟（字节/时间） | `pg_wal_lsn_diff(pg_current_wal_lsn(), <last_archived_lsn>)` | 持续增长（正常应秒级追平） |
| `pg_wal` 目录大小 / 文件数 | OS 采集 | 突增（归档堵塞或复制槽滞留，《04》Q4） |
| 复制槽保留的 WAL 量 | `pg_replication_slots` + `pg_wal_lsn_diff` | 超阈值（会撑爆磁盘） |
| 备份存储剩余容量 | 对象存储/NAS 监控 | < 20% |
| 最近一次恢复演练时间 | 演练记录 | 超过 30 天未演练 |
| 备份与库的 system identifier 一致 | `pg_controldata` / manifest | 不一致 = 拿错集群的备份 |

```sql
-- 归档健康度（最能反映"备份链路是否活着"）
SELECT archived_count, failed_count,
       last_archived_wal, last_archived_time,
       last_failed_wal,   last_failed_time,
       now() - last_archived_time AS since_last_archive
FROM pg_stat_archiver;
-- since_last_archive 持续增长 = 归档卡住 → 紧接着就是 pg_wal 撑满磁盘
```

### 四、保留策略与 RPO/RTO 的对应

```text
3-2-1 原则: 3 份副本、2 种介质、1 份异地（含对象存储/离线磁带）

保留链必须"全备 + 其后的 WAL 连续"（这是最容易配错的地方）:
  可用:   [周一全备][周二全备][周三全备] + 周一起的全部 WAL
  不可用: [周三全备] + 周一到周三的 WAL（WAL 起点早于全备，接不上）
  → pgBackRest 的 retention-full / retention-diff 会自动处理"WAL 保留到最老依赖全备"
  → 自定义脚本务必保证: WAL 保留时长 ≥ 最老全备保留时长

RPO = 数据最多能丢多久
  物理备份 + WAL 归档: RPO ≈ 归档间隔（分钟级）
  同步复制 + 异地归档:  RPO = 0
RTO = 多久能恢复
  ≈ 备份下载/解压 + 全备回放 + WAL 重放 + 恢复后预热（pg_prewarm）+ 应用验证
  ★RTO 必须靠演练实测，纸面估算通常会低估 2~5 倍
```

### 五、演练 SOP（可直接照抄）

```text
月度（自动化）:
  □ 取最近一次全备 + WAL，恢复到隔离实例（不同 port）
  □ 恢复到指定时间点，比对关键表行数与校验和
  □ 记录 RTO，超 SLA 则升级为待办
  □ 输出报告：备份版本 / 恢复耗时 / 数据一致性结论

季度（人工参与）:
  □ 主备 switchover 演练（Q9 的 checklist）
  □ 从异地对象存储完整拉取一次备份并恢复（验证"异地可用"）
  □ 检查保留策略：删掉最老全备后，剩余链是否仍可恢复（沙箱验证）

半年:
  □ 故障注入：kill 主库 / 断网 / 磁盘满 → 验证告警与恢复链路
  □ 复盘并修订预案、SLA、告警阈值
```

**面试收束：** 一句话——**"备份的价值不在'备份成功'，而在'恢复成功'；所以验证分三层，只有 restore drill 算真正验证"**；必须答出的三条：**`pg_verifybackup` 做完整性校验、`pg_stat_archiver.failed_count` 任一增长即最高级告警、保留链必须"最老全备 + 其后连续 WAL"**；PG 专属细节：**`initdb -k` 开启数据页 checksum 才能用 `pg_checksums` 查坏页**、**恢复后要用 `pg_prewarm` 预热才能把 RTO 压到 SLA 内**；最加分的一句：**"RTO 只能靠演练实测，不演练的 RTO 都是想象"**。

---

## 速查卡

```text
问: HA 方案怎么选?          → 先定 RPO/RTO: Patroni+DCS 默认答案 / pg_auto_failover 两节点最简 / repmgr 存量 / 云 RDS 托管
问: Patroni 核心机制?       → DCS 租约+任期管"谁是主"(防脑裂) + watchdog softdog 失灵自杀(fencing 兜底) + patronictl 运维 + 参数存 DCS 滚动生效
问: 自动 failover 六步?     → 探测 → fencing(降级/reboot) → 竞选(replay LSN 最新优先) → promote(timeline+1) → 备库跟随 → HAProxy 切流
问: lost branch 怎么处理?   → 旧主回归先被降级 → pg_rewind 回拨分叉点追新主(wal_log_hints/checksums 前提) → 否则重新克隆; 不能丢的事务人工裁决
问: RPO=0 怎么达成?         → Patroni synchronous_mode + synchronous_commit=on(remote_flush); 代价=同步备挂时提交挂起; 双机死结用第三故障域破
问: 脑裂怎么防?             → fencing 四层: 逻辑(read_only/stop)→网络(封禁)→电源(STONITH)→仲裁(DCS 多数派); promote 前必须先隔离旧主
问: 流量怎么跟随切换?       → Patroni REST 8008 探针(/primary /replica) + HAProxy httpchk 读写双端口; VIP 直漂三坑: 连接雪崩/漂移窗口/云禁 VRRP
问: pgbouncer 池化模式?     → session(默认, 全兼容)/transaction(主流, 破坏命名 PREPARE/SET/advisory lock/LISTEN)/statement; 1.21+ max_prepared_statements 救回协议级预编译
问: Pgpool-II 何时用?       → 要 SQL 路由/查询缓存/单组件时; OLTP 高并发别用(解析开销); PG 无 ProxySQL 单件 → HAProxy+pgbouncer 组合
问: 备份三件套?             → pgBackRest(事实标准, 并行/增量/云存储)/barman(EDB)/WAL-G(云原生); pg_basebackup 只是裸工具
问: PG 有闪回吗?            → 无 undo 无原生 flashback; 延迟从库(recovery_min_apply_delay)最快, PITR 到临时实例是主干, pg_dirtyread 只是 vacuum 前抢救
问: 仲裁节点怎么摆?         → DCS 奇数跨故障域; 双机数据集群必须加第三票(witness/monitor/DCS); 高可用下限=最弱一票
问: 双 DC 怎么部署?         → 同城 RTT≤2ms 可同步(RPO=0); 跨城只能异步(RPO 秒级)+人工切换; 2+1 跨域摆放防"DCS 多数派随主机房全灭"
问: 备份怎么验证?           → 三层: 完整性(pg_verifybackup / pgbackrest verify) → 可恢复性(restore drill 起隔离实例+校验) → 端到端(异地拉回+按时间点恢复)
问: 备份监控盯什么?         → pg_stat_archiver.failed_count 任一增长即 P1 + 归档延迟 + pg_wal 目录大小 + 最近全备时间 + 30 天未演练告警
问: 保留策略的坑?           → 必须"最老全备 + 其后连续 WAL"; WAL 保留时长 ≥ 最老全备周期(否则恢复链断); RTO 只能演练实测(含 pg_prewarm 预热)
```

一句话：**PG 高可用的主线是"流复制打底、外挂补四件事"——探测/仲裁看 DCS 多数派，防脑裂看 fencing（watchdog 自动化），RPO 看同步模式（挂起不降级的代价要谈），流量看 HAProxy 角色探针，数据兜底看"延迟从库 + PITR + 演练"；但兜底能否兑现取决于备份治理——"备份成功 ≠ 可恢复"，只有三层验证（完整性/可恢复性/端到端）加 `failed_count` 告警与定期 restore drill 才能把 RPO/RTO 从纸面变成事实；Patroni 是当前生态的公约数，其余方案都是在特定约束下的简化或妥协。**
