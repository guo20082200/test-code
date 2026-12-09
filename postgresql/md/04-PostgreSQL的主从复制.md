# PostgreSQL 主从复制面试题（含答案）

> 对应 MySQL 侧的《04-MySQL的主从复制》，术语映射：binlog ↔ WAL、dump 线程 ↔ walsender、IO/SQL 线程 ↔ walreceiver/startup；故障切换与 Patroni/HAProxy 见《05-PostgreSQL高可用》；WAL 落盘与检查点（对应 MySQL 双 1）见《03-PostgreSQL的日志体系》。

## 目录

1. 物理流复制的完整链路（两库三进程）
2. 异步与同步复制：synchronous_commit 三档 RPO 语义
3. 复制延迟监控：sent/write/flush/replay 四个 LSN 位点
4. 复制槽：WAL 保留的精确武器与磁盘风险
5. 搭建与修复：pg_basebackup / standby.signal / pg_rewind
6. 时间线（timeline）、级联复制与延迟复制
7. 备库只读与 recovery conflict 四种冲突
8. 逻辑复制：发布/订阅模型与限制
9. 并行回放、半同步对照与监控 SQL 速查
10. 延迟治理场景题：30 分钟延迟怎么分诊、止损与长期治理

## 问题索引

| 编号 | 问题 | 关键词 |
|---|---|---|
| [Q1](#q1-物理流复制的完整链路) | 流复制的完整链路是什么？与 MySQL"两库三线程"有何异同？ | walsender、walreceiver、startup 回放、无 relay log |
| [Q2](#q2-异步与同步复制) | synchronous_commit 五个取值各是什么 RPO 语义？同步备全挂时为什么挂起而不是降级？ | remote_write/remote_flush/remote_apply、FIRST/ANY、同步挂起 |
| [Q3](#q3-复制延迟监控) | 延迟怎么监控？四个 LSN 位点分别代表什么？为什么比 MySQL SBM 可靠？ | LSN 四位点、pg_wal_lsn_diff、pg_stat_wal_receiver |
| [Q4](#q4-复制槽) | wal_keep_size 与复制槽怎么选？槽怎么把磁盘撑爆？失效槽是什么？ | 物理槽/逻辑槽、max_slot_wal_keep_size、wal_status=lost |
| [Q5](#q5-搭建与修复) | 怎么搭一台流复制备库？旧主超前新主时怎么用 pg_rewind 回归？ | pg_basebackup -R、standby.signal、primary_conninfo、pg_rewind |
| [Q6](#q6-时间线-级联与延迟复制) | timeline 是什么？它替代了 MySQL GTID 的哪部分职责？延迟从库怎么配？ | timeline history、recovery_target_timeline、recovery_min_apply_delay |
| [Q7](#q7-备库只读与-recovery-conflict) | 备库查询为什么报 conflict with recovery？四种冲突是什么？hot_standby_feedback 的代价？ | max_standby_streaming_delay、快照冲突、cleanup lock |
| [Q8](#q8-逻辑复制) | 逻辑复制怎么搭？REPLICA IDENTITY 是什么？哪些东西复制不了？ | PUBLICATION/SUBSCRIPTION、初始同步、双向复制、PG16 改进 |
| [Q9](#q9-并行回放与监控速查) | PG 回放能并行吗？MySQL 半同步/MTS 在 PG 里对应什么？监控 SQL？ | 单进程回放、PG16 parallel apply、监控 SQL 清单 |
| [Q10](#q10-延迟治理场景题) | 场景题：备库 replay_lag 从 0 飙到 30 分钟，怎么分诊、止损与长期治理？ | 三段 lag 分诊、根因树、拆大事务、wal_compression |

## 考点导览（追问链 → 题目）

1. 原理追问链：完整链路三进程（walsender → walreceiver → startup）→ Q1；延迟监控四位点 → Q3；并行回放能力 → Q9。
2. 一致性追问链（必考）：synchronous_commit 五档与 RPO → Q2；同步挂起 vs MySQL 半同步降级 → Q2；复制槽保留与磁盘防护 → Q4。
3. 运维追问链：搭建与 pg_rewind 修复旧主 → Q5；timeline 与级联/延迟复制 → Q6；备库冲突与 feedback 取舍 → Q7。
4. 逻辑复制与扩展：发布/订阅、限制与冲突、双向复制（PG16）→ Q8；监控 SQL 速查与半同步对照 → Q9。
5. 延迟治理追问链（场景题）：**先用 write/flush_lag vs replay_lag 分诊是哪一段**→ Q10；根因树（主库大事务/DDL、网络、备库单进程回放与 IO）→ Q10；止损顺序（先摘读流量保在线）与长期治理（拆事务、wal_compression、级联、四段告警）→ Q10。

---

## Q1. 物理流复制的完整链路

**问题：** PostgreSQL 流复制的完整链路是什么？和 MySQL 的"两库三线程"对比有什么异同？

**答案：**

### 一、链路全景（两库三进程）

```text
主库:  事务提交 → 写 WAL (wal_level=replica, 默认) → walsender 进程持续推送 WAL 记录
                                                     │ (复制协议 TCP 长连接)
备库:  walreceiver ← 接收 WAL → 直接写入本地 pg_wal 目录 (没有独立 relay log!)
       startup 进程 ← 读 pg_wal(或归档) → 串行回放 → 数据生效
       (回放只有一个 startup 进程, 并行能力见 Q9)
```

关键点：

1. **walsender 在主库侧**，备库 walreceiver 主动连上来要数据（复制协议独立于 SQL 协议，连接串带 `replication=true`），每条复制连接占一个 walsender，上限 `max_wal_senders`（默认 10）；
2. **PG 没有 relay log**：MySQL 用 relay log 把"收"与"放"解耦；PG 的 walreceiver 把流式 WAL 直接写进备库自己的 pg_wal，startup 从这里（或归档目录）读——收/放同样解耦，但共用一个 WAL 目录，备库磁盘规划要算上这段"在途 WAL"；
3. **异步是默认**：`synchronous_standby_names` 为空（默认）时，主库写完本地 WAL 即返回——注意 `synchronous_commit=on`（默认）只管**本地 fsync**，与"同步复制"无关，同步复制必须两个参数配合（见 Q2），这是 MySQL 工程师最容易搞混的点。

### 二、备库三状态的可见性

```text
pg_stat_replication.state (主库侧看每条复制连接):
  startup   → walreceiver 刚连上, 在定位起点
  catchup   → 追历史 WAL 中 (pg_wal_lsn_diff(sent_lsn, replay_lsn) 持续缩小)
  streaming → 实时流式跟随, 稳态
对应 MySQL 的 "Waiting for master to send event / Slave has read all relay log"
```

### 三、与 MySQL 链路的术语映射

| MySQL | PostgreSQL | 备注 |
|---|---|---|
| binlog | WAL（pg_wal 目录，段大小 wal_segment_size=16MB） | WAL 更底层：崩溃恢复也靠它 |
| dump 线程 | walsender 进程 | 都在服务端，被从库主动连接 |
| IO 线程 + relay log | walreceiver（直写 pg_wal） | PG 少一层中转 |
| SQL 线程（可 MTS 多线程） | startup 进程（单进程，PG16 物理回放仍串行） | PG 回放是结构性瓶颈 |
| SHOW REPLICA STATUS | pg_stat_replication / pg_stat_wal_receiver | 主/备两侧各看一半 |

**面试收束：** 一句话记住链路——**"walsender 推 WAL，walreceiver 收进 pg_wal，startup 单进程串行回放"**；三个与 MySQL 的差异点：没有 relay log（walreceiver 直写 pg_wal）、物理复制没有事务级全局身份（timeline+LSN 代替，见 Q6）、回放单进程是结构性瓶颈（见 Q9）。

---

## Q2. 异步与同步复制

**问题：** `synchronous_commit` 的五个取值各是什么 RPO 语义？`synchronous_standby_names` 的 FIRST/ANY 有什么区别？同步备库故障时 PG 会像 MySQL 半同步一样自动降级吗？

**答案：**

### 一、synchronous_commit 五档：一张表记住 RPO

| 取值 | 提交返回前等到哪一步 | RPO（主库宕机时） | 对应 MySQL |
|---|---|---|---|
| off | 只写 OS 缓存，不等本地 fsync | 可能丢最近 ~wal_writer_delay(200ms) 的事务 | 类似 sync_binlog=0 的松散感 |
| local | 本地 WAL fsync 落盘 | 主库不丢；备库可能缺（纯异步） | 双 1 下的异步复制 |
| remote_write | + 至少 1 个同步备**收到并写入 OS 缓存**（未 fsync） | 备库整机掉电仍可能缺尾部 | ≈ 半同步的"传输确认" |
| on（=remote_flush） | + 备库 WAL fsync 落盘 | 已提交事务至少在一个备库磁盘上 | ≈ 半同步 AFTER_SYNC |
| remote_apply | + 备库**已回放并对查询可见** | 备库读得到全部已提交数据（写后读一致） | MySQL 无对应档位 |

关键区分：**remote_write 防"主库宕机丢数据"，防不了备库掉电；on/remote_flush 才是"备库磁盘不缺"；remote_apply 才是"备库读不旧"**——三档依次加价一次网络往返以上的等待。

### 二、synchronous_standby_names：选谁当同步备

```text
'FIRST 2 (s1, s2, s3)'   ← 优先级模式: 按列表顺序取前 2 个存活者为同步备 (默认语义)
'ANY 1 (s1, s2, s3)'     ← quorum 模式: 任意 1 个确认即可, 谁快用谁
主库 pg_stat_replication.sync_state: sync / quorum / potential(候补) / async
```

### 三、同步备全挂时：挂起，而不是降级（与 MySQL 相反！）

```text
MySQL 半同步: 等 ACK 超时 (rpl_semi_sync_master_timeout=10s) → 自动降级异步 → 可用性优先
PG 同步复制:  同步备全挂 → 新事务提交**无限期挂起**(卡在 commit), 不自动降级
              → 一致性优先: 宁可不可写, 不放行"可能丢数据"的写

释放手段 (都是 DBA 主动操作, reload 级生效):
  ① synchronous_standby_names = '' 并 reload   —— 整体退出同步模式
  ② 或 synchronous_commit = local (会话级/全局) —— 本库继续写, 放弃备库确认
  ③ Patroni 的 synchronous_mode: 把这套决策做成托管动作 (见《05》Q2)
```

**面试收束：** 一句话——**PG 的同步复制是"可用性换一致性"的硬承诺：备库全挂时提交挂起而非降级，这是与 MySQL 半同步"超时降级"最本质的行为差异**；三档记忆抓手：**remote_write 管传输、on 管备库落盘、remote_apply 管备库可见**；另外别把 `synchronous_commit=on`（默认值，只管本地 fsync）误当成同步复制——同步复制 = on + `synchronous_standby_names` 非空。

---

## Q3. 复制延迟监控

**问题：** 主从延迟怎么监控？sent/write/flush/replay 四个 LSN 位点分别代表什么？为什么 PG 的延迟指标比 MySQL 的 Seconds_Behind_Master 可靠？

**答案：**

### 一、主库侧：pg_stat_replication 四个位点

```text
sent_lsn ≥ write_lsn ≥ flush_lsn ≥ replay_lsn (单调不减)

  sent_lsn:   walsender 已发送到网络
  write_lsn:  备库 walreceiver 已收到并写入 OS 缓存
  flush_lsn:  备库已 fsync 落盘        ← 同步复制 on 档等的就是它
  replay_lsn: 备库 startup 已回放完成   ← 读一致性看它
配套延迟列: write_lag / flush_lag / replay_lag —— 备库周期反馈的真实时间差
```

### 二、备库侧：pg_stat_wal_receiver + 三个函数

```text
pg_stat_wal_receiver: status / received_lsn / last_msg_* —— 接收进程视角的网络健康
pg_last_wal_receive_lsn():        备库已接收到的 LSN
pg_last_wal_replay_lsn():         备库已回放到的 LSN
pg_last_xact_replay_timestamp():  最近回放事务在主库的提交时间
                                  (长时间不更新 ≠ 落后, 可能只是主库空闲)
```

### 三、为什么比 SBM 可靠（面试必答三点）

| | MySQL SBM | PG |
|---|---|---|
| 语义 | 时间差估算，**依赖两机时钟同步** | **LSN 字节差**（pg_wal_lsn_diff），与时钟无关 |
| 空闲行为 | 主库空闲时归零（假象） | 字节差不变即真实进度；时间戳列不更新反而能识别"主库空闲" |
| 粒度 | 整个复制通道一个数 | 区分网络 lag（write/flush_lag）与回放 lag（replay_lag） |

```sql
SELECT client_addr, state,
       pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn) AS replay_lag_bytes,
       write_lag, flush_lag, replay_lag
FROM pg_stat_replication;
```

根因清单与 MySQL 高度同构：大事务（备库也要原样回放一遍）、DDL（备库建索引同样要重算）、单进程回放（Q9 的结构性瓶颈）、备库负载/硬件差异——本质仍是"回放速度 < WAL 产生速度"这个等式。

**面试收束：** 一句话——**PG 用"四个 LSN 位点 + 三个 lag 时间列"把延迟拆成网络段与回放段，字节差指标天然无时钟依赖，比 SBM 可信一个量级**；判障口诀：**write/flush 落后查网络，replay 落后查回放（大事务/DDL/单进程）**。

---

## Q4. 复制槽

**问题：** 异步复制下主库 WAL 会不会在备库收到前被回收？`wal_keep_size` 和复制槽怎么选？槽为什么能把主库磁盘撑爆？失效槽（invalid slot）是什么？

**答案：**

### 一、WAL 回收的保护缺口

```text
主库 checkpoint 后可回收旧 WAL; 若备库断连太久, 它还需要的 WAL 段已被复用
→ 备库报错: requested WAL segment has already been removed → 只能重新 basebackup
两种保留手段:
  wal_keep_size (默认 0):   pg_wal 无差别保留最近 N MB, 不关心有没有备库在用
  复制槽 replication slot:  按需保留——walsender 记住每个订阅者的 restart_lsn,
                            不删除任何订阅者还需要的 WAL (精确、自动、跟着连接走)
```

### 二、物理槽与逻辑槽

| | 物理槽 | 逻辑槽 |
|---|---|---|
| 用途 | 流复制备库的 WAL 保留 | 逻辑解码/逻辑订阅（Q8）的"消费进度" |
| 创建 | `pg_create_physical_replication_slot('s')` | `pg_create_logical_replication_slot` 或 CREATE SUBSCRIPTION 自动建 |
| 进度记录 | restart_lsn（从哪开始保留） | confirmed_flush_lsn（消费到哪） |
| 限额 | max_replication_slots（默认 10，与逻辑槽共享） | 同左，且要求 wal_level=logical |

### 三、槽的代价与失效机制（生产必答）

```text
风险: 槽只认"这个订阅者还需要", 订阅端永久下线 → 槽永不释放
      → pg_wal 段无限堆积 → 磁盘撑爆 → 主库连写都写不进 (经典事故)

防护:
  max_slot_wal_keep_size (默认 -1 不限, 生产必须设, 例如 100GB)
    → 超限后槽被标记失效: pg_replication_slots.wal_status = 'lost'
      active = false, 备库重连报错 → 需重建槽 + 重新 basebackup
    → PG13+ 引入; 本质是"宁可断复制, 不拖死主库"的取舍
监控: 定期巡检 pg_replication_slots 中 active=false 且保留 WAL 大的僵尸槽
```

**面试收束：** 一句话——**复制槽把"WAL 保留"从无差别（wal_keep_size，默认 0）升级为按订阅者精确保留，但代价是"槽不死、WAL 不清"**；生产铁律两条：**max_slot_wal_keep_size 必须设（默认 -1 等于裸奔）+ 监控 active=false 的僵尸槽**——与 MySQL"expire 自动清 binlog + ASA 防断层"是两种哲学：PG 显式可控，MySQL 自动但粗放。

---

## Q5. 搭建与修复

**问题：** 从零搭一台流复制备库的完整步骤？异步切换后旧主"超前"于新主（lost branch）时，怎么用 pg_rewind 让它回归？

**答案：**

### 一、pg_basebackup 一条命令搭备库（PG12+ 流程）

```bash
# 在主库(或备库, 级联场景)执行:
pg_basebackup -h primary -U replicator -D /pgdata/standby \
  -X stream -C -S slot_standby1 -R -P
# -X stream: 备份期间 WAL 以流方式并入备份集 (对应 XtraBackup 的"追 redo")
# -C -S:     顺手在主库创建物理复制槽 slot_standby1 (见 Q4)
# -R:        生成 standby.signal + 在 postgresql.auto.conf 写入 primary_conninfo
```

```text
备库最终形态三件套:
  ① standby.signal 文件      —— 文件存在即"我是备库" (PG12+ 取代 recovery.conf)
  ② primary_conninfo = 'host=primary user=replicator application_name=s1'
  ③ primary_slot_name = 'slot_standby1'
hot_standby = on (默认) → 回放期间可对外提供只读查询
主库侧前置: max_wal_senders / max_replication_slots 配额 + pg_hba.conf 放行复制用户
```

### 二、旧主回归：pg_rewind 解决 lost branch

```text
场景: 异步复制下旧主有已提交事务没复制出去 → 旧主比新主"多出一截"(lost branch)
      直接以备库身份回归 → WAL 分叉冲突, 无法跟随新主

pg_rewind 做的事: 找出两机的共同祖先点, 把旧主"回拨"到分叉点,
                  再以备库身份从新主拉取 WAL, 追到新 timeline (详见《05》Q4)
前提: 主库 wal_log_hints=on (默认 off) 或 initdb 时开启 data checksums
      —— 否则改过的数据页无法比对修补, 只能重新 pg_basebackup 全量克隆
PG13+: --restore-target-wal 可用归档 WAL 完成回拨 (目标实例起不来的场景也能用)
```

对应 MySQL：旧主回归要么 binlog 对账人工裁决（《04-MySQL的主从复制》Q7 铁律），要么克隆插件/XtraBackup 重建——pg_rewind 把这件事变成一条命令，但前提（wal_log_hints / checksums）必须在建库时就埋好，事后开启于事无补。

**面试收束：** 搭建一句话——**pg_basebackup -R 一条命令出备库（standby.signal + primary_conninfo + 复制槽三件套），搭库与备份合一**；修复一句话——**pg_rewind 用"回拨到分叉点再追新 timeline"解决旧主 lost branch，依赖建库时的 wal_log_hints 或 checksums**——这两个参数是"留给未来故障切换的保险"，答出这一点是加分项。

---

## Q6. 时间线、级联与延迟复制

**问题：** timeline 是什么？什么时候递增？它和 MySQL GTID 在复制定位上的角色差异？级联复制和延迟复制（delayed standby）怎么配？

**答案：**

### 一、timeline：分支身份

```text
每次 crash recovery 完成 / 备库 promote 成新主 → timeline 编号 +1
WAL 段文件名前 8 位就是 timeline:  0000000A00000000000000C0  (0A = timeline 10)
分叉记录: pg_wal/0000000A.history 文件, 记录"父 timeline 与分叉 LSN"
备库跟随: recovery_target_timeline = 'latest' (默认) —— 自动追到能到的最新分支
```

### 二、与 GTID 的角色差异（必考辨析）

| | MySQL GTID | PG timeline + LSN |
|---|---|---|
| 定位单位 | **事务**（全局唯一身份，可判重） | **字节位点**（LSN）+ 分支（timeline） |
| 换主后备库定位 | 报 GTID 集合，主库自动续传 | 备库自动跟随新 timeline 从分叉点续传 |
| 事务判重/对账 | 有（GTID 集合运算） | 无——物理复制没有事务身份证，丢了就是丢了（lost branch） |
| 分支历史 | 无分支概念 | timeline history 文件显式记录分叉树 |

一句话：**GTID 给每个事务发身份证，timeline 给每个分支发户口本**——PG 物理复制粒度更粗，但 promote 后"该追哪个分支"同样自动解决；事务级身份的空缺由逻辑复制的复制源（replication origin）与复制槽补位（Q8）。

### 三、级联与延迟复制

```text
级联: 备库上也能起 walsender (需 hot_standby=on + max_wal_senders 配额)
      主 → 备1 → 备2/备3, 减轻主库网络压力, 与 MySQL 级联语义一致
      注意: 同步复制只认 synchronous_standby_names 名单, 备2 不会经备1"继承"同步身份

延迟复制 (防误删, 对应 MySQL 的 SOURCE_DELAY):
  备库参数: recovery_min_apply_delay = '2h'   (默认 0)
  语义: 收 WAL 不延迟, 只推迟回放 —— replay_lsn 落后而 flush_lsn 追平
  用途: 误删/误更新 2 小时内, 从延迟备把数据导回 (见《05》Q7)
  坑: 与同步复制同用时 remote_apply 永远等不到 → 延迟备不能当同步备
```

**面试收束：** timeline 一句话——**"promote/recovery 一次 +1，history 文件记分叉，备库 recovery_target_timeline=latest 自动跟新分支"**；与 GTID 的辨析抓粒度：**GTID 是事务身份（可判重可对账），timeline+LSN 是分支身份+字节位点（不判重）**；延迟复制记三件事：**只延迟回放不延迟接收、用途是防误删、不能当同步备**。

---

## Q7. 备库只读与 recovery conflict

**问题：** 备库上的查询为什么会报 `canceling statement due to conflict with recovery`？四种 recovery conflict 是什么？`hot_standby_feedback` 该不该开？

**答案：**

### 一、冲突的根源：备库查询要的"历史版本"被回放删了

```text
备库查询靠 MVCC 快照读历史版本; 而回放的主库 WAL 会执行清理/加锁/删文件
→ "回放需要推进" 与 "查询需要旧快照" 冲突 → 默认策略: 取消查询, 让回放走
报错原文: canceling statement due to conflict with recovery
```

### 二、四种冲突（按出现频率排序）

| 冲突 | 机制 | 典型触发 |
|---|---|---|
| 快照冲突 | vacuum 清理了备库查询快照仍可见的元组 | 主库大批 UPDATE/DELETE 后 vacuum |
| btree cleanup lock 冲突 | vacuum 想拿索引页 cleanup lock，被长查询挡住 | 长查询 + 大量索引页扫描 |
| 锁冲突 | 回放 DDL（AccessExclusiveLock）与查询的锁互斥 | 主库 DROP/TRUNCATE/ALTER |
| 表空间冲突 | 回放 DROP TABLESPACE 时查询还在用其中文件 | 删表空间 |

### 三、两个参数的取舍

```text
max_standby_streaming_delay (默认 30s):
  备库查询最多让回放"等等看"30 秒; 超时 → 取消查询(而不是取消回放)
  设大: 查询不易被杀, 但复制延迟随之拉大 —— 报表库可设 -1(永不取消, 自担延迟)
hot_standby_feedback (默认 off):
  备库周期性把"最老快照 xmin"发回主库 → 主库 vacuum 不清理备库还需要的行
  开: 备库零冲突; 代价: 主库死元组堆积(表膨胀) + XID 消耗加速
  → PG14 起 vacuum_defer_cleanup_age 已删除, feedback 是唯一正解
```

对应 MySQL：从库回放与查询的冲突靠 MDL 互斥（《04-MySQL的主从复制》Q3"锁冲突"行），MySQL 的解法是"查询挡住回放"；PG 默认反过来"回放杀查询"，feedback 是花钱买和平。

**面试收束：** 一句话——**备库只读不是免费午餐：回放的清理动作与查询的旧快照天然冲突，PG 的默认哲学是"回放优先，超时杀查询"（max_standby_streaming_delay=30s）**；hot_standby_feedback 用主库膨胀换备库零冲突，报表型备库可开、OLTP 主库的从库慎开——答参数取舍时点明"代价落在谁头上"才是满分。

---

## Q8. 逻辑复制

**问题：** 逻辑复制的发布/订阅模型怎么搭？初始数据怎么同步？REPLICA IDENTITY 是什么？哪些东西复制不了？PG16 在双向复制上有什么改进？

**答案：**

### 一、模型：发布/订阅（对应 MySQL binlog ROW 复制）

```sql
-- 发布端: wal_level=logical (默认 replica, 需改配置重启)
CREATE PUBLICATION pub_orders FOR TABLE orders WHERE (status <> 'draft');
-- 订阅端:
CREATE SUBSCRIPTION sub_orders
  CONNECTION 'host=primary dbname=app'
  PUBLICATION pub_orders WITH (copy_data = true);
```

```text
链路: 发布端 walsender 跑逻辑解码 (pgoutput 插件, 把 WAL 翻译成行级变更)
      → 订阅端 apply worker 接收并以普通 DML 应用
      MySQL 类比: binlog ROW + SQL 线程; PG 优势: 表级/行级/列级过滤原生内建
      (PG15 行过滤 WHERE + 列清单; MySQL 只有 binlog-do-db 这类粗粒度过滤)
初始同步: copy_data=true 时, tablesync worker 逐表 COPY 全量数据,
          pg_subscription_rel 状态机: i(初始化) → d(拷贝中) → s(同步中) → r(ready)
```

### 二、REPLICA IDENTITY：UPDATE/DELETE 的"行身份证"

```text
WAL 里定位"改了哪一行"需要键信息:
  REPLICA IDENTITY DEFAULT (默认): 用主键 → 无主键表的 UPDATE/DELETE 无法发布,
      执行时报错: cannot delete ... because it does not have a replica identity
  FULL: 整行作键 (代价大) | USING INDEX: 指定唯一索引 | NOTHING: 拒绝发 UPDATE/DELETE
```

### 三、限制、冲突与双向复制（面试必答）

```text
复制不了: DDL (订阅端要先自己建好表结构)、序列、大对象 (TRUNCATE 可以复制)
冲突处理: 订阅端 apply 报错(如主键冲突)会卡住整个订阅 —— 不跳过、不降级
  → 手工修复数据后恢复, 或 ALTER SUBSCRIPTION ... DISABLE 处理完再 ENABLE
双向复制: PG16 起 CREATE SUBSCRIPTION ... WITH (origin = local)
  → 订阅端只应用"发布端本地产生"的变更, 过滤从别处复制来的 → 两节点互订不再回环
    (对应 MySQL 主主 + server_id 防环, 《04-MySQL的主从复制》Q6)
```

定位收口：两边日常主从都用物理复制，逻辑复制都是"选择性复制/跨版本/上数仓"场景——PG 逻辑复制比 MySQL ROW 受限更多（无 DDL/序列），但过滤粒度与订阅模型更精细，且天然是 CDC 生态（Debezium 等）的地基。

**面试收束：** 一句话——**逻辑复制 = "WAL 逻辑解码成行变更 + 发布/订阅模型"，初始全量靠 tablesync 自动 COPY，行定位靠 REPLICA IDENTITY**；三个必背限制：**不复制 DDL/序列/大对象，apply 冲突会卡死订阅要手工解**；PG16 的 origin=local 双向复制补上了"互为主从防回环"的最后一块拼图。

---

## Q9. 并行回放与监控速查

**问题：** PG 的备库回放能并行吗？MySQL 的 WRITESET MTS、半同步在 PG 里对应什么？常用的复制监控 SQL？

**答案：**

### 一、物理回放：PG16 仍是单进程（结构性差异）

```text
物理流复制回放 = startup 一个进程按 WAL 顺序串行回放 —— 没有 MTS 式多线程回放
缓解手段:
  recovery_prefetch (PG15, 默认 off): 按 WAL 前方引用预取数据页, 回放少等随机 IO
  maintenance_io_concurrency / effective_io_concurrency: 预取深度配合
  硬件对齐 + 写入端拆大事务/大 DDL (根因清单与 MySQL 同构, 见 Q3)
```

### 二、逻辑回放：PG16 有真并行（MTS 的对位者在这里）

```text
PG14: 订阅选项 streaming=on —— 大事务未提交就流式应用 (不等提交整包到达)
PG16: streaming=parallel —— 单个大事务内并行 apply (parallel apply worker)
      max_parallel_apply_workers_per_subscription = 2 (默认)
      注意: 这是"事务内并行", 与 MySQL WRITESET"事务间依赖并行"思路不同
```

| MySQL 概念 | PG 对应 | 关键差异 |
|---|---|---|
| 半同步 AFTER_SYNC | synchronous_commit=on + synchronous_standby_names | PG 备库全挂时挂起提交，不自动降级 |
| 比半同步更强的"回放后确认" | remote_apply | MySQL 无对应档位 |
| WRITESET MTS（事务间并行） | PG16 逻辑订阅 parallel apply（事务内并行） | 物理复制 PG 无并行 |
| pt-heartbeat | pg_wal_lsn_diff 字节差 + lag 列 | PG 原生够用，无需外部心跳 |
| GTID 集合对账 | 无物理对等物；逻辑侧用 replication origin/槽 | 逻辑复制靠复制源防回环、判来源 |

### 三、监控 SQL 速查

```sql
SELECT application_name, state, sync_state,
       pg_wal_lsn_diff(sent_lsn, replay_lsn) AS total_lag,
       write_lag, flush_lag, replay_lag
FROM pg_stat_replication;                        -- 主库: 各备库进度

SELECT slot_name, active, wal_status,
       pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)) AS retained
FROM pg_replication_slots;                       -- 槽健康: active=false 即僵尸槽

SELECT status, received_lsn, latest_end_lsn,
       pg_wal_lsn_diff(latest_end_lsn, received_lsn) AS receive_gap
FROM pg_stat_wal_receiver;                       -- 备库: 接收侧

SELECT now() - pg_last_xact_replay_timestamp() AS replay_delay
WHERE pg_is_in_recovery();                       -- 备库: 回放新鲜度(主库空闲时会虚高)
```

**面试收束：** 一句话——**PG 物理回放到 16 仍是单进程串行（靠 recovery_prefetch 和硬件续命），并行化发生在逻辑复制侧（PG14 流式 + PG16 事务内并行 apply）**；回答"MySQL 的 MGR/MTS 在 PG 里对应什么"的标准句式：**共识靠 Patroni+DCS 外挂（《05》），回放并行靠逻辑订阅 worker，物理回放没有对等物**——承认差异并给出缓解，比硬凑对应更显功底。

---

## Q10. 延迟治理场景题

**问题：** 场景题——大促批量任务期间，备库 `replay_lag` 从 0 一路飙到 30 分钟，而读流量已经打到这台备库上。你怎么判断是哪一段延迟、根因在哪、先做什么止损、长期怎么治理？切换时会有什么风险？

**答案：**

### 一、第一步永远是分诊：30 分钟卡在哪一段

```text
主库 pg_stat_replication 三个 lag 列各管一段:
  write_lag 大 / flush_lag 大  → 网络或备库接收侧 (WAL 还没落备库盘)
  write/flush 正常, 仅 replay_lag 大 → 回放侧 (WAL 已到备库, startup 回放不过来)  ← 本题
交叉验证 (备库):
  pg_stat_wal_receiver: received_lsn vs latest_end_lsn 的差 = 接收缺口
  now() - pg_last_xact_replay_timestamp() = 回放新鲜度 (主库空闲时会虚高, 不能单看)
  pg_wal_lsn_diff(pg_last_wal_receive_lsn(), pg_last_wal_replay_lsn()) = 待回放字节数
判定: 待回放字节数持续增长 ⇒ "回放速率 < WAL 产生速率", 是吞吐问题不是卡死问题;
      若 received_lsn 也停滞 ⇒ 先查网络/接收进程, 而不是回放
```

先分清"网络段"还是"回放段"，是这类题的第一分水岭——把 30 分钟直接归因于"备库太慢"往往答错方向（备库侧 `recovery_min_apply_delay` 误配、接收进程挂了都会伪装成延迟）。

### 二、根因树：三分支逐层排除

| 分支 | 检查项 | 典型根因 |
|---|---|---|
| 主库（WAL 产量） | `pg_stat_wal` 的 WAL 生成速率、`pg_stat_activity` 里长事务/大事务、近期 DDL | **单事务超大**（批量 UPDATE/DELETE、`COPY` 一次性导入、无分批的清洗任务）；`CREATE INDEX`（非 CONCURRENTLY）/`VACUUM FULL`/`ALTER TABLE` 重写；checkpoint 抖动导致 **FPW 放大**整页写 |
| 网络 | 带宽利用率、跨城 RTT、`max_wal_senders` 是否打满、`wal_sender_timeout` | 带宽被其他业务抢占；跨地域 RTT 高；walsender 数量不足 |
| 备库（回放能力） | 备库 IO 利用率/iowait、CPU、`pg_stat_activity` 里是否在跑大查询、`recovery_min_apply_delay`、`hot_standby_feedback` | **物理回放单进程串行**（结构性，Q9）；数据页不在 cache → 随机 IO 瓶颈；备库被读流量抢 CPU/IO；PG16 前的**子事务溢出**（大量 SAVEPOINT）性能悬崖；restartpoint 刷脏抖动 |

```text
PG 特有的三个高频陷阱:
  ① "大事务必须整体回放": 物理回放逐条 replay WAL, 一个写 50GB 的事务在主库一次提交,
     备库要把它整段回放完才能让 replay_lsn 前进 —— 延迟曲线是"断崖式"
  ② "DDL 在备库同样要重算": 主库建索引, 备库也要把这棵索引建出来, 大表就是几十分钟
  ③ "recovery_min_apply_delay 忘关": 本意是给误删留窗口的延迟库, 被误配到读库上,
     表现为"延迟恒定在配置值附近", 一看参数就穿帮
```

### 三、止损：先保在线，再谈追平（顺序不能反）

```text
① 摘读流量 (最快见效): HAProxy 把该备库 weight 置 0 / 应用只读降级到主库或缓存
   —— 延迟备库返回的可能是旧数据, 先止损"读到脏旧数据"的业务风险
② 排误配: 确认不是 recovery_min_apply_delay / 同步模式 / 备库 maintenance 参数问题
③ 主库限流: 批量任务降速或暂停, 大事务改为分批提交(缩小单事务 WAL 体量),
   大 DDL 推迟到低峰 —— 直接掐住"WAL 产生速率"这一端
④ 备库加速: 保证备库空闲资源(别在备库跑分析查询), 提升 IO, 开 recovery_prefetch
⑤ 兜底: 若延迟无法收敛且读 SLA 已破, 临时补一台新备库分担读; 但大库克隆+前滚很慢,
   通常是"先降级读"而不是"等备库追平"
先做①再做③④: 救火阶段优先隔离影响面, 而不是指望立刻把 30 分钟追回来
```

### 四、长期治理：把"回放速率 ≥ WAL 产生速率"做成常态

| 层次 | 手段 | 说明 |
|---|---|---|
| 事务设计 | **拆大批量、分批提交**（如每 1 万行 commit） | 从源头把单事务 WAL 峰值削平，是治本手段 |
| DDL 治理 | `CREATE INDEX CONCURRENTLY`、大 DDL 走低峰/维护窗口 | 降主库锁，但注意备库仍需完整回放该 DDL |
| WAL 体积 | `wal_compression`（PG15 支持 zstd/lz4，权衡 CPU） | 直接减少需要传输与回放的数据量 |
| 架构 | 级联复制分担主库发送、读扩展分层 | 让主库 walsender 与网络不再是瓶颈 |
| 读架构 | 强一致读走主库、弱一致读走缓存/异步备库 | 从业务上容忍"备库允许一定延迟" |
| 监控 | 四段 lag 阈值告警（`replay_lag > 60s` P2，`> 5min` P1）+ 大事务/大 DDL 事前感知 | 延迟要"提前看见"，而不是等用户报错 |

```text
延迟库的定位要说清: recovery_min_apply_delay 的库是"误删兜底专用"(《05》Q7),
  固定延迟 1h, 不接在线读、不能当同步备; 把它和"读扩展备库"混用是最常见的架构错误
```

### 五、追问：延迟大对切换/RPO 有什么影响

```text
① 异步复制下延迟越大 → failover 时新主缺失的事务越多 → RPO 变差
   (Patroni 选 replay_lsn 最新者升主, 但"最新"也可能落后主库 30 分钟)
② 同步复制下 replay 慢会反噬主库: synchronous_commit=remote_apply 时,
   主库提交要等备库"回放完成", 回放跟不上会直接拖慢甚至挂起主库提交
③ 所以"读扩展备库"和"同步备库"要分开设计: 读扩展允许延迟, 同步备必须回放跟得上
```

**面试收束：** 一句话——**延迟题先分诊再归因：用 write/flush_lag 与 replay_lag 判断是网络段还是回放段，用"待回放字节数是否持续增长"判断是吞吐不足还是卡死**；PG 的根因高频三件套是**大事务、大 DDL、单进程回放 + 备库资源被抢**（外加 `recovery_min_apply_delay` 误配这个低级陷阱）；治理口诀：**短期先摘读流量保在线、主库限流拆事务，长期拆批提交 + CONCURRENTLY + wal_compression + 级联/读分层 + 四段 lag 告警**，并把"延迟库只做误删兜底、不接在线读"当成架构红线。

---

## 速查卡

```text
问: 流复制链路?            → walsender(主) → walreceiver(备, 直写 pg_wal 无 relay log) → startup 单进程回放
问: synchronous_commit 五档? → off(可能丢)/local(仅本地)/remote_write(传输)/on(备落盘)/remote_apply(备可见); 同步复制=on+standby_names 非空
问: 同步备全挂怎么办?      → 提交挂起不降级(与 MySQL 半同步相反); DBA reload 改 standby_names 为空或 synchronous_commit=local 释放
问: 延迟怎么监控?          → sent/write/flush/replay 四位点 + write/flush/replay_lag; pg_wal_lsn_diff 字节差无时钟依赖
问: WAL 怎么保留?          → wal_keep_size(无差别, 默认0) vs 复制槽(按需精确保留); max_slot_wal_keep_size 必设防撑爆; 失效槽 wal_status=lost
问: 怎么搭备库?            → pg_basebackup -R -X stream -C -S → standby.signal + primary_conninfo + primary_slot_name 三件套
问: 旧主怎么回归?          → pg_rewind 回拨到分叉点再追新 timeline; 前提 wal_log_hints/checksums 建库时开启
问: timeline 是什么?       → promote/recovery 后 +1 的分支编号, history 文件记分叉; GTID=事务身份, timeline=分支身份
问: 延迟从库怎么配?        → recovery_min_apply_delay(默认0) 只延迟回放不延迟接收; 防误删; 不能当同步备
问: 备库查询报冲突?        → 四种: 快照/btree cleanup lock/DDL 锁/表空间; max_standby_streaming_delay=30s 杀查询; feedback 用主库膨胀换零冲突
问: 逻辑复制限制?          → 不复制 DDL/序列/大对象; REPLICA IDENTITY 定位行; 冲突卡死订阅手工解; PG16 origin=local 双向防回环
问: PG 回放能并行吗?       → 物理回放单进程(PG16 亦然), recovery_prefetch 缓解; 逻辑回放 PG14 流式/PG16 事务内并行 worker
问: 30 分钟延迟怎么分诊?    → write/flush_lag 大查网络/接收段, 仅 replay_lag 大查回放段; 待回放字节数持续增长=吞吐不足而非卡死
问: PG 回放慢的高频根因?    → 大事务整体回放(断崖式) + 大 DDL 备库重算(建索引) + 单进程回放 + 备库 IO/CPU 被抢 + recovery_min_apply_delay 误配
问: 延迟怎么止损?          → 先摘该备读流量(weight 0)保在线 → 排误配 → 主库限流/拆事务 → 备库提 IO 开 recovery_prefetch; 别指望立刻追平
问: 长期怎么治理延迟?      → 拆批提交削 WAL 峰值 + CREATE INDEX CONCURRENTLY/低峰 DDL + wal_compression + 级联/读分层 + 四段 lag 阈值告警
问: 延迟大对切换的影响?    → 异步下 RPO 变差(新主可能落后 30min); remote_apply 同步下回放慢反噬主库提交; 读扩展备与同步备要分开设计
```

一句话：**PG 复制的主线是"WAL 即真相"——链路记三进程，防丢看 synchronous_commit 三档（备库全挂时挂起不降级，是与 MySQL 的分水岭），WAL 保留靠槽但必须给槽上锁（max_slot_wal_keep_size），定位靠 timeline+LSN（没有事务身份证），选择性复制交给逻辑订阅，并行化短板在物理回放、长板在监控字节差；而延迟场景题的标准解是"先分诊网络段还是回放段、先摘读流量再限流拆事务"，长期把"回放速率 ≥ WAL 产生速率"做成常态，并把延迟库限定为误删兜底专用。**
