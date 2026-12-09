# SQL 执行全链路

> 本文档整合 MySQL 四类 SQL（UPDATE / INSERT / DELETE / SELECT）的执行全链路，以及 InnoDB 的崩溃恢复机制。四类写语句共享同一套底层机制（WAL、redo、undo、2PC、doublewrite、checkpoint），恢复机制则把这些碎片串成完整体系。

## 目录

1. UPDATE 语句全链路
2. INSERT 语句全链路
3. DELETE 语句全链路
4. SELECT 语句全链路
5. MySQL 的恢复机制


---

## UPDATE 语句全链路详解（从客户端到磁盘）

> 本文抛开锁与并发细节，以一条 UPDATE 为主线，把 InnoDB 从收到 SQL 到数据真正落盘的完整过程，以及 Buffer Pool、undo、redo、binlog、2PC、checkpoint、doublewrite 等核心机制一次性讲透。

主线 SQL：

```sql
UPDATE td_company_profile SET name = 'X' WHERE id = 100;
```

---

### 一图流（整体流程图）

```mermaid
flowchart TD
    A["客户端 SQL：UPDATE td_company_profile SET name='X' WHERE id=100"] --> B
    B["阶段一 Server层<br/>连接器→分析器→优化器→执行器<br/>执行器 precheck 查表/列权限"]
    B --> C["阶段二 引擎定位数据<br/>B+树逐层下钻，每层从 Buffer Pool 取页<br/>未命中则从 .ibd 加载整页"]
    C --> D["阶段三 记 undo + 改页<br/>先写 undo(旧值) → 改内存页 → 页变脏页"]
    D --> E["阶段四 记 redo (WAL)<br/>边改边顺序追加到 redo log buffer"]
    E --> F["阶段五 commit (2PC)<br/>redo prepare → 写 binlog → redo commit → 返回 OK"]
    F --> G["阶段六 异步刷脏<br/>后台按条件从 flush list 挑脏页<br/>整页打包进 dblwr 内存(约2MB一批)"]
    G --> H["落盘<br/>顺序写 dblwr 磁盘区域 → 按页头编号<br/>逐页写回 .ibd → 清脏标记 → checkpoint 前进"]
    H --> I["磁盘数据 = 新值<br/>数据真正到达磁盘"]
```

> 图中阶段四的 redo 是所有后续安全性的底座：即使阶段五 commit 后、阶段六尚未刷盘时掉电，也能靠盘上的 redo 重放把改动追平。

> 核心结论只有两句：**先日志，后数据**；**提交的边界是「日志落盘」的边界，不是「数据落盘」的边界**。数据安全由 redo 承诺，数据落盘交给异步后台。

---

### 总览（六个阶段）

```text
阶段一  Server 层处理:   连接器 → 分析器 → 优化器 → 执行器
阶段二  引擎定位数据:    B+树逐层下钻 → Buffer Pool 取页(未命中则磁盘加载整页)
阶段三  记 undo + 改页:  先写 undo(旧值) → 再修改内存页 → 页变脏页
阶段四  记 redo:         修改同时顺序追加到 redo log buffer (WAL)
阶段五  commit:          2PC: redo prepare → 写 binlog → redo commit
阶段六  异步落盘:        后台刷脏页 → doublewrite → .ibd; checkpoint 推进
```

---

### 阶段一：Server 层处理

```text
① 连接器: 校验用户名密码(或复用既有连接), 加载该用户的权限集合
   (注意: 具体到"这张表的 UPDATE 权限"是在执行器 precheck 时才检查的,
    连接器只做身份认证与整体权限加载)

② 分析器: 词法/语法分析生成 AST → 预处理器确认表存在、列存在、别名合法

③ 优化器: WHERE id=100 → 聚簇索引点查; 决定走 PRIMARY 树
   (若是 WHERE country='US' 则要选二级索引; 依据统计信息估算成本)

产出: 执行计划 → 交给执行器
```

> 补充：**连接器 → 分析器 → 优化器 → 执行器** 是完整链条，缺一不可。

---

### 阶段二：引擎定位数据

```text
① 执行器先做 precheck(检查表/列权限), 然后调用引擎接口: "在 PRIMARY 树上找 id=100"

② InnoDB 从根页开始下钻(3~4 层), 每层都是"从 Buffer Pool 拿页"
   ├─ 页在 BP → 直接用
   └─ 页不在 BP → 从 .ibd 读入 BP (聚簇索引下钻的主要随机读;
      注: 若还要改二级索引且目标页不在 BP、或 undo 页不在内存, 同样可能产生随机读)

③ 找到目标行所在叶子页 → 移交控制权给修改环节
```

#### 什么是"Buffer Pool 取页"

InnoDB 读写数据**不以"行"为单位直接操作磁盘，而是以"页"(16KB)为单位**，先在内存中的 Buffer Pool 里拿这页。

- Buffer Pool 是 InnoDB 在内存中开辟的一大块缓存区（由 `innodb_buffer_pool_size` 控制），里面装的是**磁盘数据页在内存中的副本**。
- InnoDB 访问任何数据页都必须先经过它——**不存在"绕过 Buffer Pool 直接改磁盘"的路径**。
- "取页"的两种结果：

```text
要访问某页
 ├─ 页已在 BP(命中)      → 直接在内存读写, 不碰磁盘
 └─ 页不在 BP(未命中)    → 触发一次磁盘随机读, 把整个 16KB 页从 .ibd 读入 BP
                         (BP 满了还要按 LRU 先淘汰一页, 脏页则先刷回磁盘)
```

- 以页为单位缓存的好处：**读一行会捎带缓存同页的相邻行**，后续访问同页数据大概率直接命中内存。即使 B+ 树有 3~4 层，理想情况下整棵树都热在内存里，整个下钻过程一次磁盘 IO 都不发生。

---

### 阶段三：记 undo + 修改（顺序不可颠倒）

```text
① 写 undo log: 把改前的旧值(name 的原值)记入 undo
   记录内容: 类型/表id/事务id/回滚指针/旧值 — 用于回滚和 MVCC
   铁律: 先记日志, 后动数据 — 否则崩溃时想回滚却不知道原值

② 修改 Buffer Pool 里的页: name 改成 'X'
   → 内存页 ≠ 磁盘页, 此页成为"脏页"
   → 注意: 此时磁盘上的数据还是旧的, 完全没变

③ 二级索引同步维护: name 上若有索引, 对应的二级树也要改
   (普通索引目标页不在内存可走 Change Buffer 记账;
    顺带一提: 改的是普通列, 二级索引叶子里只存索引列+主键, 只有含 name 的树要动)
```

#### undo log 到底记什么

**undo 记录"撤销这次修改所需的最小信息"**——对 UPDATE 来说恰好就是旧值：

| 操作 | undo 记录的内容 | 回滚动作 |
|------|----------------|---------|
| INSERT | 主键 | 直接删那行 |
| DELETE | 整行内容 | 整行插回去 |
| UPDATE | 被改列的旧值 + 新旧对比 | 按旧值改回去 |

**为什么必须先写 undo？** 两个用途：

1. **回滚**：事务 ROLLBACK 或中途崩溃时，靠 undo 里的旧值把这行改回去。如果先改数据再记 undo，中间一崩溃——数据改了、原值却没记下，就永远回不去了。
2. **MVCC**：其他正在读的事务若需看这行的旧版本（快照读），顺着回滚指针到 undo 里找旧值。

> 补充：undo log 本身也是数据，也存在页里（回滚段），所以写 undo 这个动作同样会产生对应的 redo 记录——保证 undo 自己崩溃后也能恢复。

---

### 阶段四：记 redo（WAL，与修改同步进行）

```text
① 每一步物理修改同时: 顺序追加到 redo log buffer
   记录格式: [类型 | 表空间号 | 页号 | 页内偏移 | 新值]
   — 不是改完再补写, 是边改边写(缓冲区在内存, 顺序追加, 极快)
```

#### redo 记的是什么（物理粒度）

redo 记的不是"逻辑上把 name 改成 X"，而是**物理层面的修改动作**：

```text
不是:  "把 id=100 的行 name 改成 'X'"
而是:  "表空间 5 的第 320 号页、页内偏移 200 处的 4 个字节写成 0x58"
```

一行 UPDATE 可能产生多条 redo（改聚簇索引一条、改二级索引一条、写 undo 本身也要一条）。因为记的是物理位置，崩溃恢复才能不看表结构、不管 SQL 语义，机械按顺序重放即可还原。

#### 为什么是"顺序追加"

redo log 是**只追加写(append-only)**：新记录永远写在文件末尾，不修改已有内容。

```text
数据页写入(随机写):  磁盘上到处跳, 慢
redo log 写入(顺序写): 永远往后追加, 顺序 IO, 快几十倍
```

修改发生时，redo 只是先写进内存里的 **redo log buffer**，写内存几乎零成本。真正 fsync 到磁盘发生在 commit 时（阶段五）。

#### 为什么"不是改完再补写"

如果先把整页改完、再一次性补写 redo：改到一半崩溃时，哪些改动做了、哪些没做，无从对账。**边改边记**保证 redo 日志序列和页内修改的顺序严格一致，恢复时从头重放即可得到正确结果。

#### WAL（Write-Ahead Logging，先写日志）

> **数据页可以不落盘，但描述这次修改的日志必须先（或同时）持久化。**

```text
改内存页       → 边改边追加 redo buffer → commit 时 redo fsync 落盘 → 返回成功
(快,不碰磁盘)     (内存,极快)               (唯一的强制磁盘动作)
```

#### undo 与 redo 的分工

| | undo log | redo log |
|---|---|---|
| 一句话 | 记旧值，能撤销 | 记物理改动，能重放 |
| 方向 | 向后回退 | 向前恢复 |
| 服务对象 | 未提交事务 + MVCC 读旧版本 | 已提交事务 |
| 记录粒度 | 旧值(逻辑) | 页号+偏移+新值(物理) |

典型场景：commit 成功返回后、脏页还没刷盘时突然掉电——磁盘上是旧数据，但 redo 已在盘上。重启后 crash recovery 把 redo 重放一遍，改动就找回来了。**这就是"磁盘上还是旧数据，但事务已经安全"的全部意义。**

---

### 阶段五：commit（两阶段提交，redo 与 binlog 的握手）

```text
① redo prepare:    本事务在 redo log buffer 中的日志写入 redo log file(磁盘顺序写)
                    并 fsync, 同时写入 prepare 状态标记
                    (注: buffer 内容可能早已被后台线程写入文件, commit 时
                     强制保证的是"已落盘 + 带 prepare 标记")

② 写 binlog:       Server 层写入 binlog(ROW 格式记行变更)并 fsync

③ redo commit:     redo 标记为 commit → 返回客户端 "OK"

 为什么分两段: redo 和 binlog 是两个独立文件, 必须同生同死
 崩溃恢复对账规则: redo=prepare 且 binlog 完整 → 补提交;
                   binlog 不完整 → 回滚 — 保证主从一致

 (fsync 策略由 innodb_flush_log_at_trx_commit 和 sync_binlog 控制,
  "双1"= 每次提交都真刷盘, 最安全)
```

#### 为什么有两个日志、两个"负责人"

```text
redo log  → InnoDB 引擎层日志, 管崩溃恢复, 物理粒度, 循环写
binlog    → Server 层日志, 管主从复制/数据恢复, 逻辑粒度(ROW格式记行变更), 追加写
```

一次 UPDATE 两本账都要记。若 commit 时先写完 redo 就崩溃、binlog 还没写——本机靠 redo 恢复了改动，但从库的 binlog 里根本没有这条，主从数据就分裂了。两个日志分属两层，必须用 2PC 保证它们**要么都成功、要么都当没发生**。

#### 崩溃恢复怎么"对账"

崩溃可能发生在任意两步之间。重启后 InnoDB 扫描 redo，发现处于 prepare 状态的事务，就去查 binlog：

```text
redo = prepare，binlog 完整(有对应 XID 且事件齐全)
  → 说明 binlog 已写出, 从库可能已拿到 → 补 commit, 本机恢复该改动 → 主从一致 ✓

redo = prepare，binlog 不完整/没有
  → 说明提交动作没走完, 从库不会知道 → 用 undo 回滚该改动 → 主从一致 ✓
```

**关键洞察**：binlog 写成功与否，是判定事务"是否对复制可见"的分界线。2PC 保证任何崩溃时刻，本机数据状态和 binlog 状态不会互相矛盾。

#### 类比记忆

> commit 想成**登机**：① 值机（redo prepare——材料备好但没登机）→ ② 安检过闸（binlog 落盘——对外生效的分界线）→ ③ 登机口盖章（redo commit——不可逆确认）。中间任何一步崩溃，恢复程序只需看一件事：**登机牌(binlog)发出去了没有**——发出了就让你上去，没发出就让你回去，绝不会有乘客"上了一半飞机"。

#### fsync 时机：双 1 配置

```text
innodb_flush_log_at_trx_commit = 1 → 每次提交 redo 真 fsync
sync_binlog                    = 1 → 每次提交 binlog 真 fsync
```

两个都为 1（"双1"）最安全，但每次提交两次 fsync 也最贵；设 0 或 2 能提速，代价是宕机可能丢最近一秒的日志。

> **到此为止，磁盘上还是旧数据——但事务已经是安全的**：崩溃了可以靠盘上的 redo 重放恢复。

---

### 阶段六：异步落盘（与提交解耦）

```text
脏页何时真正写回 .ibd — 由后台线程按 checkpoint 时机决定:
  ① redo 快满(75% 异步刷 / 90% 同步刷, 同步刷会拖慢用户线程 → 写入毛刺的来源)
  ② Buffer Pool 空闲页不足(淘汰页时脏页先刷)
  ③ 后台 Master Thread 定期/空闲刷
  ④ 正常关闭前

刷盘路径(不是直接写!):
  脏页 → doublewrite buffer(内存拷贝)
       → 顺序写到 doublewrite 区域(磁盘, 2MB×2)
       → 再写到 .ibd 的真实位置(随机写)

  为什么绕一道: 16KB 页可能"写一半掉电"(torn page,
  底层存储/文件系统的写入原子单位通常远小于 16KB, 不保证整页原子落盘)
  页写烂了 redo 救不了(redo 只能在好页上叠加增量) → 从 doublewrite 拷回完整副本再重放

checkpoint: 刷盘推进到的 redo 位点 — 之前的 redo 不再需要, 文件可循环复用
```

> 注意：刷脏是**后台线程异步做的，与 commit 完全解耦**。commit 返回 OK 时，阶段六可能还没发生。日常没有"手动强制刷盘"的命令，只能通过重启、调小 Buffer Pool 等间接触发。

---

### 核心概念深入

#### 1. Buffer Pool 的默认大小与配置

```text
默认大小: 128MB (innodb_buffer_pool_size, MySQL 5.6.8 起默认值)
查看:     SELECT @@innodb_buffer_pool_size;   -- 134217728 = 128MB
```

- 128MB 只能装约 **8000 个 16KB 的页**，对生产环境几乎不可用，必须手动调。
- 专用数据库服务器一般设为**物理内存的 50%~75%**：

```text
机器 16GB  → BP 10~12GB
机器 32GB  → BP 20~24GB
机器 128GB → BP 64~96GB
```

- 相关参数：

```sql
innodb_buffer_pool_instances = 8  -- BP 切成几个实例, 减少锁竞争(每个≥1GB)
-- 8.0.4+ 支持在线改大小, 按 chunk(默认128MB) 粒度伸缩, 不用重启
SET GLOBAL innodb_buffer_pool_size = 21474836480;  -- 20GB
```

#### 2. Buffer Pool 的数据结构（不是"一个大链表"）

Buffer Pool **不是按"干净/脏"划分物理区域**，脏页和干净页混在同一个内存区里，"脏"是页上的**状态标记**，不是独立地盘。真正的结构是：**存储是一整块预分配内存，管理靠多条双向链表 + 一张哈希表**。

**① 存储层：一整块连续内存，切成固定"页框"**

```text
Buffer Pool 启动时一次性 malloc 一大块内存, 切成一个个 16KB 的页框(frame)
[框0][框1][框2][框3]...[框N]  ← 16KB 一个框, 物理上连续, 不组织成链表
```

**② 元数据层：每页配一个"控制块"(buf_page_t)**

记录这页的"身份档案"：表空间号 space_id、页号 page_no、状态、最老修改 LSN，以及链表指针。**链表串的不是 16KB 页框本身，而是这些控制块**——所以同一个页可以同时挂在多条链表上。

**③ 管理层：多条双向链表分工**

```text
free list   → 空闲页的名单(还没被使用的页)
LRU list    → 所有在用页, 按冷热排序(young 区 5/8 + old 区 3/8)
flush list  → 脏页的名单! 按"最早修改 LSN"从老到新排序
              后台刷脏线程就按这个名单从最老的开始刷
```

关键理解：**flush list 是脏页的"登记簿"**。一个页同时存在于 LRU list（管冷热淘汰）和 flush list（管刷脏），就像一个人既在部门名单上又在加班名单上。刷干净后只是从 flush list 划掉，页本身还留在 LRU list 原地继续服务。

**④ 哈希表：管"查找"**

执行器说"要表空间5的第320号页"，靠 **page hash 表** O(1) 定位，不用遍历 LRU 链表：

```text
key:   (space_id, page_no)
value: 对应的控制块/页框地址
```

> 一句话：**页框是数组（连续内存切槽），控制块是档案，链表是排队的队伍（free/LRU/flush 各管一摊），哈希表是查找索引。**

#### 3. redo 也有内存缓冲区（redo log buffer）

redo 不是直接写磁盘，中间有一层内存缓冲：

```text
默认大小: 16MB (innodb_log_buffer_size)
```

每条 redo 记录先以极快速度追加到这块**连续内存**里（修改路径上完全不碰磁盘），之后再由后台或 commit 时机写入磁盘上的 redo log file。

**从 buffer 刷到磁盘的四个时机**：

```text
① 事务 commit 时
   由 innodb_flush_log_at_trx_commit 控制:
     =1  commit 时写入并 fsync(双1配置, 最安全)
     =2  commit 时写入文件(OS缓存), 不 fsync, 每秒由后台 fsync
     =0  commit 时啥也不做, 每秒由后台线程写入+fsync
② 后台 Master Thread 每秒刷一次(即使没有 commit)
③ buffer 空间不足时(已用量超过总容量一半 → 强制刷盘腾空间)
④ checkpoint 时(8.0 中某些场景)
```

**区分两个容易混的参数**：

```text
innodb_log_buffer_size       = 内存缓冲大小(默认16MB)
innodb_redo_log_capacity     = 磁盘 redo 文件总大小(8.0.30+, 默认100MB; 旧版是 log_file_size×个数)
```

后者决定 checkpoint 的压力：文件太小 → 容易逼近 75%/90% 水位 → 阶段六的"写入毛刺"。

#### 4. 双层覆盖模型（内存看落盘，磁盘看 checkpoint）

redo 从内存到磁盘，每一级覆盖旧数据的资格，都来自"下游已经安全接收"：

```text
redo log buffer (内存)
  │  覆盖条件: 这段日志已写入磁盘 redo log file
  │  (不需要等数据页落盘!)
  ▼
redo log file (磁盘)
  │  覆盖条件: checkpoint 已越过这段日志
  │  (即对应脏页已经刷回 .ibd)
  ▼
.ibd 数据文件 —— 数据的最终归宿
```

- **第 1 层**：buffer 的覆盖只看"日志落盘了没有"。日志一落到 redo file，安全性就由文件接住了——脏页什么时候刷，那是磁盘日志和数据页之间的事，与 buffer 无关。这是 WAL 分层设计的精髓：**每一级只对下一级负责，不越级等待**。
- **第 2 层**：磁盘文件的覆盖以 checkpoint 为界。checkpoint 之前的日志，其对应改动已物理写入数据页，重放它们是多余的，空间可被新日志覆盖。

两层配合的效果：

```text
buffer 转得快 → 只要往文件写一下就能腾内存, 修改路径始终轻快
文件转得稳   → 只有数据真正落盘, 日志空间才回收, 崩溃恢复的底线永远在
```

#### 5. checkpoint 详解

**checkpoint 就是"刷脏推进到的位点"**，一个记账动作："截至这个 LSN，所有改动都已落到数据页上"。

```text
redo log 文件(循环写):
┌────┬────┬────┬────┬────┐
│ ...│ ...│ ...│ ...│ ...│
└────┴────┴────┴────┴────┘
    ↑                ↑
 checkpoint位点     当前写入位置
 (之前redo已落实    (还没刷盘, 不能覆盖!)
  到数据页,可覆盖)
```

三个要点：

1. **因果**：脏页成功写回 `.ibd` → 这些页对应的 redo 完成使命 → checkpoint 位点前移 → 位点之前的空间可被新日志覆盖复用。不是"移动 checkpoint 导致 redo 不需要"，而是刷脏是"因"、checkpoint 前移是"果"。
2. **双向调节**：顺向（后台闲时刷脏 → checkpoint 慢慢前移）；反向（redo 快满 → 被迫加速刷脏 → 才能推进 checkpoint → 腾出 redo 空间，这就是 75%/90% 水位的毛刺根源）。
3. **缩短恢复时间**：没有 checkpoint，掉电重启要把全部 redo 从头重放；有了 checkpoint，只需重放 checkpoint 之后那段，之前的改动已确实在数据页上，直接跳过。**checkpoint 推进得越勤，恢复越快。**

#### 6. "为什么不删掉之前的 redo"——覆盖就是删除

redo 文件是**循环写**的，覆盖旧日志 = 删除旧日志，只是用了最廉价的方式实现"删"：

```text
预分配固定大小的环形空间, 新日志追上来直接盖掉 checkpoint 之前的旧日志
→ 零元数据操作、零空间腾挪、路径永远顺序写
```

不"删文件再重建"的原因：redo 文件是**预分配固定大小、从不增长也不缩小**，写入路径永远不需要"文件扩容"这个昂贵动作。整删整建会把最宝贵的顺序写路径变得零碎。**MySQL 里 redo 的"删"，从来都是"被写脏"，而不是"被移除"。**

#### 7. doublewrite 全流程（打包 → 保险 → 散件回）

**① 从 flush list 挑一批脏页**

```text
从 flush list 头部(最早修改的)往后取一批(一批最多约2MB = 128页)
→ 逐个把页"钉住"(防止刷的过程中被继续改或被淘汰)
→ 这批页仍在 Buffer Pool 原地, 它还是活跃数据的"正本"
```

**② 整页 memcpy 到 doublewrite 内存缓冲**

```text
对每个脏页: memcpy(dblwr内存缓冲, BP里的页框, 16KB)
```

- 拷的是**完整 16KB 页，不是改动的字节**——目的是做完整快照副本
- 拷贝后原页不动，BP 里那份继续服务读请求，它才是正本
- 拷贝瞬间页被短暂锁住，保证这份 16KB 是内部一致的完整镜像

**③ 整批顺序写到磁盘 doublewrite 区域**

```text
一批(≤2MB) 一次顺序写 → 写到磁盘 doublewrite 区域 → fsync
```

**④ 再逐页写到 .ibd 真实位置**

```text
fsync 确认后 → 把这批页逐个写到各自 .ibd 的真实页位置 → fsync
→ 成功后: dblwr 内存里这批副本作废(空间复用给下一批)
         → 页从 flush list 摘除 → checkpoint 前移
         → BP 里的页解除"脏"标记, 回归干净页
```

**两段写的区别**：

```text
第①段 进保险柜(连续): dblwr 内存 → dblwr 磁盘区域, 一次大块顺序写
第②段 各回各家(随机): 页7→偏移7×16K, 页300→偏移300×16K... 每页一次独立写
```

#### 8. 页自带"身份证"（寻址不靠主键）

**定位靠的不是"谁维护了编号表"，而是"页自带编号、整页拷贝时编号随行"。**

每个 16KB 页的开头有固定的一段 FIL Header，其中两个字段就是它的"身份证"：

```text
一个 16KB 页的内部布局:
┌─────────────────────────────┐
│ FIL Header (页头,固定偏移)      │
│   ├─ FIL_PAGE_SPACE_ID → 表空间号 │ ← 属于哪个 .ibd
│   ├─ FIL_PAGE_OFFSET   → 页号    │ ← 第几号页
│   ├─ CHECKSUM          → 校验和  │ ← 是否完好
│   └─ ...                      │
├─────────────────────────────┤
│ 页体: 行数据/B+树节点内容        │ ← id=100 那行住在这里面
└─────────────────────────────┘
```

- dblwr 区域里的每页**不需要外部附加任何"行→位置"映射表**——把页读出来，看它自己的页头就知道该送回哪。
- 恢复时：读页头得 `space_id=5, page_no=320` → 定位表空间 5 的 .ibd → 文件内偏移 `320×16KB` 处写回。
- **页号 × 16KB = 文件内偏移**，每个 .ibd 在逻辑上就是一串连续编号的 16KB 槽位，页号即槽位号，根本不需要按行寻址。

**为什么用页级地址而不是主键**：主键只能定位到"行"，且只有二级索引/数据行里有意义（dblwr 里还有 undo 页、B+树内部节点页、位图页……这些根本没有主键）。`space_id + page_no` 能定位任何类型的页，是文件系统的地址语言。这也呼应了 redo 记录格式 `[类型|表空间号|页号|页内偏移|新值]`——**整个 InnoDB 底层寻址都是这套坐标**。

#### 9. 页与行的关系（一页多行，行绝不跨页）

一个页里住的不是一条记录，而是**很多条**；反过来一条记录大到页装不下，用**溢出页**解决。

**方向一：一个页装很多条记录（常态）**

```text
16KB 页(叶子页为例):
┌──────────────┐
│ 页头(38字节)   │
├──────────────┤
│ ...记录们...   │ ← 几十到几百行, 紧密排列
│ [行头|id=98|..]│
│ [行头|id=99|..]│
│ [行头|id=100|.]│
│ [行头|id=101|.]│
├──────────────┤
│ Page Directory│ ← 槽位目录, 页内二分查找用
└──────────────┘
```

- B+ 树"下钻到叶子页"找到的是**页**，然后在**页内**通过目录+行头链表精确定位到那一行
- **铁律：一行永远完整地住在一个页里，绝不允许跨页拆开**

**方向二：一行大到页装不下（溢出页）**

```text
┌─────────────────┐        ┌──────────────┐
│ 主页(16KB)       │        │ 溢出页链       │
│ [行头|id=100|     │ ─20字节→│ 大字段内容页1  │
│  name短字段|      │  指针   │  ↓           │
│  [20字节指针]]    │        │ 大字段内容页2  │
└─────────────────┘        └──────────────┘
```

- 主页上只留 **20 字节的溢出指针**（链接到溢出页链），大字段内容放到溢出页（可能一串好几页）
- 溢出页也是 16KB、也有同样的页头编号体系
- 什么时候溢出取决于行格式（8.0 默认 DYNAMIC：基本全溢出，主页只留指针）

#### 10. 落盘的粒度与"正本-副本"模型

**落盘粒度 = 完整的 16KB 页**（哪怕只改了 1 行），另外 9 条没变的也一起写回去：

```text
┌──────────────────┐
│ 行1..9 (没变)      │ ┐
│ 行10 (改了)        │ ┘→ 整个16KB页原样写出, 不会只写行10那几十字节
└──────────────────┘
```

原因：写入不原子，16KB 都可能写一半断页，页必须整体完好（页头校验和才能通过）；redo 只保证"改动可重放"、不保证"页完好"，页落盘必须是完整镜像，断页时 dblwr 才能整页救回。

**正本-副本模型（最关键的心智模型）**：

> 落盘不是"把内存的数据送去磁盘然后内存换新"，而是"磁盘追上内存"。

```text
时刻T0  修改后:    内存 = 新值(脏)     磁盘 = 旧值      → 版本不一致, 页标"脏"
时刻T1  刷盘后:    内存 = 新值(干净)   磁盘 = 新值      → 版本一致了!
                                              ↑
                              内存没变, 是磁盘被更新成了内存的样子
```

刷盘前后**内存里那 16KB 一个字节都没动**，它本来就是全系统最新的正确数据（用户线程读的就是它），不存在"更新掉"的需求。落盘成功那一刻，InnoDB 做的是**改标记而非改数据**：

```text
① 从 flush list 摘掉这页
② 清掉页上的"脏"标记(内存页不动)
③ 推进 checkpoint(这段 redo 变成可覆盖)
④ 页留在 LRU list 原位, 继续以"干净页"身份服务读写
```

页后来的两个归宿：

```text
① 继续当热数据用: 谁读 id=100 还是直接从这页拿(本来就是最新值)
② 被淘汰: LRU 轮到它 → 已是干净页, 直接把内存让出, 无需再写盘
   (下次访问再从磁盘读入, 读到的就是新值)
```

淘汰代价与是否脏有关：**干净页淘汰零成本，脏页淘汰前还得先刷盘**。这也是后台线程要勤快刷脏的原因——把淘汰成本提前摊平。

---

### 数据在各位置的状态时间线（最容易懵的地方）

```text
时刻             内存BP中的页     redo file      binlog      .ibd(磁盘数据)
执行修改后        新值(脏)         (buffer里)     无          旧值
commit 完成       新值(脏)         新值✓          新值✓       旧值  ← 但已"持久安全"
后台刷脏后        新值(或已淘汰)    新值✓          新值✓       新值  ← 这才是"到磁盘"
```

---

### 完整七步复述（含常见误区校正）

```text
1. Server层: 连接器(认证) → 分析器(词法/语法) → 优化器(选索引)
             → 执行器(precheck查权限, 调用InnoDB)
2. 定位数据: InnoDB在B+树中按页号找页 → Buffer Pool命中直接用,
             未命中从.ibd按"页号×16KB"加载整页
3. 修改: 先写undo log(记旧值, 供回滚/MVCC) → 再改Buffer Pool里的页 → 页变脏页
4. 记redo: 边改边追加redo log buffer(物理粒度: 页号+偏移+新值)
            → 按时机刷入磁盘redo文件 → 日志落盘后, buffer里那段内存才可复用
5. 提交(2PC): redo刷盘+打prepare标记 → Server层写binlog并fsync → redo打commit标记
              → 返回客户端OK(此刻磁盘数据仍是旧值, 但已持久安全)
6. 异步刷脏: 后台线程在redo快满/BP空间不足/定期/关机时,
            从flush list挑脏页, 整页16KB按序打包进dblwr内存缓冲(约2MB一批)
7. 落盘: dblwr内存一次性顺序写→磁盘dblwr区域(保完整备份)
         → 再按每页页头的编号, 逐页写回.ibd各回各家
         → 成功后: 页摘出脏名单、清脏标记、checkpoint前进, 内存页继续服役
```

**四个常见误区校正**：

| 误区 | 正确理解 |
|------|---------|
| 缺"分析器" | 完整链条是 连接器→分析器→优化器→执行器 |
| "同时记 undo 和改数据" | 是**先写 undo → 再改内存页**，顺序不可颠倒 |
| "redo buffer 落盘后数据页可覆盖" | 落盘后是可复用的是 **redo buffer 里那段日志**，不是数据页 |
| "发数据到 server 层记 binlog" | 是 **Server 层把行变更(逻辑日志)写入 binlog**，与 redo 是两套独立日志 |

---

### 一句话复述

> **UPDATE = Server 解析优化 → 聚簇树定位页（BP 命中或磁盘加载）→ 先写 undo 旧值、再改内存页成脏页（边改边追加 redo buffer）→ commit 走 2PC（redo prepare → binlog 落盘 → redo commit）→ 脏页交给后台按 checkpoint 时机经 doublewrite 异步刷回 .ibd。核心纪律两条：先日志后数据；提交的边界是日志落盘的边界，不是数据落盘的边界——数据安全由 redo 承诺，数据落盘交给异步。**


---

## INSERT 语句全链路详解（从客户端到磁盘）

> 本文抛开锁与并发细节，以一条 INSERT 为主线，把 InnoDB 从收到 SQL 到数据真正落盘的完整过程讲透，重点突出 INSERT 独有的机制：隐式主键、自增锁、Change Buffer、页分裂等。与 UPDATE 共用的机制（redo、2PC、doublewrite、checkpoint、页寻址）会在文中简要带过，详细解释见《update语句全链路.md》。

主线 SQL：

```sql
INSERT INTO td_company_profile (id, name) VALUES (101, 'X');
```

---

### 一图流（整体流程图）

```mermaid
flowchart TD
    A["客户端 SQL：INSERT INTO td_company_profile(id,name) VALUES(101,'X')"] --> B
    B["阶段一 Server层<br/>连接器→分析器→优化器→执行器<br/>自增主键分配 AUTO-INC"]
    B --> C["阶段二 定位插入页<br/>自增主键append最右叶；指定主键按值定位<br/>页满则触发页分裂"]
    C --> D["阶段三 记undo + 插入<br/>先写undo(记主键) → 插入新行 → 页变脏"]
    D --> E["阶段四 记redo(WAL)<br/>边改边顺序追加redo buffer<br/>二级索引可走Change Buffer记账"]
    E --> F["阶段五 commit(2PC)<br/>redo prepare→写binlog→redo commit→返回OK"]
    F --> G["阶段六 异步刷脏<br/>后台按条件刷脏页→doublewrite→.ibd<br/>checkpoint推进"]
    G --> H["磁盘数据=新行已落盘"]
```

> INSERT 与 UPDATE 最大的差异在前两阶段：**不用"找已有行"，而是"找插入位置"**，并且多了自增主键分配、Change Buffer、页分裂这些特有动作。

---

### 总览（六个阶段）

```text
阶段一  Server 层处理:   连接器 → 分析器 → 优化器 → 执行器(含自增主键分配)
阶段二  引擎定位插入位置: 按主键定位叶子页(自增则append最右叶; 页满触发页分裂)
阶段三  记 undo + 插入:   先写 undo(只记主键) → 插入新行 → 页变脏页
阶段四  记 redo:          修改同时顺序追加到 redo log buffer (WAL)
阶段五  commit:           2PC: redo prepare → 写 binlog → redo commit
阶段六  异步落盘:         后台刷脏页 → doublewrite → .ibd; checkpoint 推进
```

---

### 阶段一：Server 层处理

```text
① 连接器: 校验用户名密码(或复用连接), 加载该用户的权限集合
   (具体到"这张表的 INSERT 权限"在执行器 precheck 时才检查)

② 分析器: 词法/语法分析生成 AST → 预处理器确认表存在、列存在、缺省值合法

③ 优化器: INSERT 基本不涉及"选索引", 但要确定插入目标(目标表/分区);
   若是 INSERT ... SELECT 则要为 SELECT 部分做优化器选路

④ 执行器: precheck 查权限 → 调用 InnoDB 接口, 请求插入一行
   (自增主键值若未显式指定, 由引擎在此阶段通过 AUTO-INC 锁分配)
```

> 补充：**连接器 → 分析器 → 优化器 → 执行器** 是完整链条。INSERT 的优化器工作比 UPDATE/SELECT 少很多，核心是自增主键的分配。

---

### 阶段二：引擎定位插入位置

```text
① 确定主键值: 显式给了就用给定值; 没给且是自增主键 → 引擎分配自增值
   (隐式主键: 表完全没主键时, InnoDB 内部生成 6 字节 row_id 作为聚簇键)

② 定位目标叶子页:
   ├─ 自增主键(值递增) → 直接 append 到最右叶子页(顺序写, 最快)
   └─ 指定/乱序主键 → 按主键值在 B+ 树里下钻, 找到应插入的叶子页

③ 页空间检查:
   ├─ 目标页有空位 → 直接插入
   └─ 目标页已满 → 触发"页分裂"(见核心概念), 可能波及父节点甚至树高度+1

④ 二级索引也要定位各自的插入位置(name 上有索引则同样下钻定位)
```

#### 三种主键形态

```text
① 显式主键(自增)   → 引擎分配自增值, append 最右叶, 顺序写
② 显式主键(非自增) → 按值定位, 可能乱序插入, 触发随机写
③ 无主键          → InnoDB 隐式生成 6 字节 row_id 作聚簇键
                     (row_id 全局递增, 存于数据字典, 用户不可见)
```

---

### 阶段三：记 undo + 插入（顺序不可颠倒）

```text
① 写 undo log: INSERT 的 undo 只记录"主键"即可
   回滚时按主键把刚插入的行删掉 → 最小撤销信息
   铁律: 先记日志, 后动数据

② 插入新行: 在目标叶子页的空位写入完整行(id=101, name='X')
   → 内存页 ≠ 磁盘页, 此页成为"脏页"
   → 注意: 此时磁盘上还看不到这行

③ 二级索引同步插入: name 上有索引则也要插入一条(name → 主键)
   (普通索引目标页不在内存 → 走 Change Buffer 记账, 见核心概念)
```

#### INSERT 的 undo 为什么只记主键

对比三种写操作，INSERT 的 undo 最"省"：

| 操作 | undo 记录的内容 | 回滚动作 |
|------|----------------|---------|
| **INSERT** | **主键** | **按主键删掉新行** |
| DELETE | 整行内容 | 整行插回去 |
| UPDATE | 被改列的旧值 | 按旧值改回去 |

因为 INSERT 回滚时只需要"把这条新行移除"，而主键就是唯一定位这条行的钥匙，所以记主键就够。

---

### 阶段四：记 redo（WAL，与修改同步进行）

```text
① 每一步物理修改同时: 顺序追加到 redo log buffer
   记录格式: [类型 | 表空间号 | 页号 | 页内偏移 | 新值]
   — 边改边写, 不是改完再补写
```

INSERT 会产生多条 redo：插入聚簇索引一条、插入每个二级索引一条、写 undo 本身也要一条。物理粒度、WAL 原则、顺序追加，与 UPDATE 完全一致（详见 update 文件阶段四）。

---

### 阶段五：commit（两阶段提交）

```text
① redo prepare:   本事务 redo 写入 redo log file 并 fsync, 打 prepare 标记
② 写 binlog:      Server 层写入 binlog(ROW 格式记插入的行)并 fsync
③ redo commit:    redo 打 commit 标记 → 返回客户端 "OK"
```

2PC 的对账规则、崩溃恢复、双 1 配置，与 UPDATE 完全一致。**提交的边界是日志落盘的边界，不是数据落盘的边界。**

---

### 阶段六：异步落盘（与提交解耦）

与 UPDATE 完全相同：后台线程按 checkpoint 时机（redo 快满 75%/90%、BP 空间不足、定期、关机）把脏页经 doublewrite 刷回 .ibd。INSERT 插入的新页此时才真正落到磁盘。

---

### INSERT 特有概念深入

#### 1. 自增主键与 AUTO-INC 锁

自增值的分配由 `innodb_autoinc_lock_mode` 控制（默认 1，8.0 默认 2）：

```text
= 0 传统模式: 表级 AUTO-INC 锁, 插入期间持有, 保证自增值连续(兼容性最好)
= 1 连续模式(consecutive): 简单插入用轻量互斥量快速分配;
   批量插入(INSERT...SELECT)仍用表级锁保证连续
= 2 交叉模式(interleaved): 全部用轻量分配, 并发最高, 但自增值可能不连续
```

关键理解：**自增值分配不随事务回滚**。事务 A 分配了 id=101 后回滚，id=101 就被"浪费"了，下一个事务从 102 继续。所以自增主键天然会有空洞。

#### 2. Change Buffer（插入缓冲）

二级索引的叶子页是"随机"分布的，插入时若目标页不在 Buffer Pool，正常做法是读磁盘把页载入再插（随机读）。**Change Buffer 把这个随机读省掉了**：

```text
二级索引目标页不在内存
  ├─ 普通做法: 从磁盘读入目标页 → 在页里插入 → 页变脏
  └─ Change Buffer: 不读盘, 把"要往页X插入name=101"记到 Change Buffer
                     (Change Buffer 在系统表空间, 也是脏页, 也有 redo 保护)
                     → 以后该页被读入 BP 时, 再合并(merge)这些缓存改动
```

- **只对二级索引生效**（聚簇索引、唯一索引因要校验唯一性，不能走 Change Buffer）
- 把"随机读"变成"延迟到真正需要时"，大幅提升插入吞吐
- `innodb_change_buffering` 控制是否开启（默认 all）

#### 3. 页分裂（Page Split）

B+ 树叶子页空间有限（16KB，还要留一部分给后续更新，默认留 1/16）。插入时页满了就分裂：

```text
插入前:            [页A: 10,20,30,40,50]  (满了)
插入 25:  → 分裂
            [页A: 10,20,25]      [新页B: 30,40,50]
                     ↑
              父节点需新增一个指针指向新页B
              (父节点也可能满 → 递归向上分裂, 极端时树高度+1)
```

- 自增主键 append 最右叶：分裂只发生在最右叶，且是"一分为二"，代价小
- 乱序主键：任意页都可能分裂，随机 IO 多
- 页分裂会产生**碎片**（页里留了空洞），是空间膨胀和性能下降的来源之一
- 与之相对的是 DELETE 导致的**页合并**（见 delete 文件）

#### 4. 隐式主键（row_id）

表完全没有主键也没有唯一非空索引时，InnoDB 用 6 字节的 `row_id` 作为聚簇索引键：

```text
- row_id 全局单调递增, 保存在全局数据字典里
- 用户看不见, 也查不到
- 强烈建议业务表都显式设主键: row_id 只在单个实例内唯一,
  主从/分库分表场景会出问题, 且无法做跨表关联
```

#### 5. INSERT 的几种特殊形态

```text
INSERT ... VALUES           单行/多行插入(最常规)
INSERT ... SELECT           把查询结果插入(批量, 可能触发 AUTO-INC 表级锁)
INSERT ... ON DUPLICATE KEY UPDATE   主键/唯一键冲突则转更新
REPLACE INTO                冲突则先删后插(等价 DELETE+INSERT)
LOAD DATA INFILE            大批量导入(可关闭二级索引/唯一校验提速)
```

---

### 一句话复述

> **INSERT = Server 解析优化(分配自增值) → 按主键定位插入位置(自增 append 最右叶 / 乱序下钻定位，页满则分裂) → 先写 undo(只记主键) → 插入新行成脏页(二级索引可走 Change Buffer 免随机读) → 边改边追加 redo buffer → commit 走 2PC → 后台按 checkpoint 时机经 doublewrite 异步刷回 .ibd。核心差异：INSERT 是"找位置、造新行"，undo 最省(只记主键)，且独有自增锁、Change Buffer、页分裂三个机制。**


---

## DELETE 语句全链路详解（从客户端到磁盘）

> 本文抛开锁与并发细节，以一条 DELETE 为主线，把 InnoDB 从收到 SQL 到数据真正落盘的完整过程讲透，重点突出 DELETE 独有的机制：标记删除（delete mark）、purge 线程、MVCC 可见性、页合并等。与 UPDATE 共用的机制（redo、2PC、doublewrite、checkpoint、页寻址）简要带过，详细解释见《update语句全链路.md》。

主线 SQL：

```sql
DELETE FROM td_company_profile WHERE id = 100;
```

---

### 一图流（整体流程图）

```mermaid
flowchart TD
    A["客户端 SQL：DELETE FROM td_company_profile WHERE id=100"] --> B
    B["阶段一 Server层<br/>连接器→分析器→优化器→执行器<br/>优化器选索引定位待删行"]
    B --> C["阶段二 定位待删行<br/>B+树下钻到叶子页→页内定位行"]
    C --> D["阶段三 记undo + 标记删除<br/>先写undo(整行) → 打delete mark<br/>行并未真正移除"]
    D --> E["阶段四 记redo(WAL)<br/>边改边顺序追加redo buffer"]
    E --> F["阶段五 commit(2PC)<br/>redo prepare→写binlog→redo commit→返回OK"]
    F --> G["阶段六 异步落盘<br/>后台刷脏页→doublewrite→.ibd"]
    G --> H["阶段七 异步purge<br/>purge线程真正删除+清理undo<br/>页空间可回收, 可能触发页合并"]
```

> DELETE 与 UPDATE 最大的差异在两点：**删除是"标记删除"而非立即移除**（阶段三），以及**多了独立的 purge 阶段**（阶段七）。所以 DELETE 的内存/磁盘状态在很短时间内看起来"没删干净"。

---

### 总览（七个阶段）

```text
阶段一  Server 层处理:   连接器 → 分析器 → 优化器(选索引) → 执行器
阶段二  引擎定位待删行:  B+树下钻到叶子页 → 页内定位到具体行
阶段三  记 undo + 标记删除: 先写 undo(整行) → 打 delete mark(不真删)
阶段四  记 redo:         修改同时顺序追加到 redo log buffer (WAL)
阶段五  commit:          2PC: redo prepare → 写 binlog → redo commit
阶段六  异步落盘:        后台刷脏页 → doublewrite → .ibd
阶段七  异步 purge:      purge 线程真正删除 + 清理 undo + 页空间回收
```

> 注意：前六个阶段与 UPDATE 完全同构，**第七阶段 purge 是 DELETE 独有的**，且发生在 commit 之后的某个时间点。

---

### 阶段一：Server 层处理

```text
① 连接器: 校验用户名密码(或复用连接), 加载权限集合
② 分析器: 词法/语法分析生成 AST → 预处理器确认表/列存在
③ 优化器: 为 WHERE id=100 选索引 → 聚簇索引点查(或走二级索引)
   (DELETE 的优化器工作与 SELECT/UPDATE 相似: 决定怎么定位待删行)
④ 执行器: precheck 查权限 → 调用 InnoDB 接口定位并删除
```

---

### 阶段二：引擎定位待删行

```text
① 按优化器选定的索引路径下钻:
   ├─ 聚簇索引(如 id=100) → 直接到叶子页定位到该行
   └─ 二级索引(如 name='X') → 先在二级索引找到主键, 再回表定位聚簇行

② 每层从 Buffer Pool 取页, 未命中则从 .ibd 加载整页
③ 找到目标行 → 移交删除环节
```

> 如果 WHERE 命中多行（范围条件），则逐行处理；这里以单行点查为主线。

---

### 阶段三：记 undo + 标记删除（DELETE 的核心）

```text
① 写 undo log: DELETE 的 undo 记录【整行内容】
   回滚时把整行原样插回去 → 撤销"删除"这个动作
   铁律: 先记日志, 后动数据

② 标记删除(delete mark): 在这行的行头打一个"已删除"标记位
   → 行还物理地躺在页里, 数据一个字节没少, 只是被标记为"死"
   → 内存页变脏页
   → 注意: 此时磁盘上这行还是活的(连标记都没落盘)

③ 二级索引同步处理: 含该列索引的二级树对应条目也要打 delete mark
```

#### 为什么是"标记删除"而不是"立即删除"

这是 MVCC 的核心设计。如果 DELETE 立即物理移除这行：

```text
问题: 别的事务的快照读(一致性读)可能还需要看到这行的【旧版本】
      立即删除 = 正在读的事务如何自处? 读到的行突然消失?
```

所以聪明的做法是"两步走"：

```text
第 1 步(事务内, 立即): 打 delete mark — 行变"死", 只对"启动更晚"的事务不可见
第 2 步(事务后, 异步): purge 线程真正移除 — 当所有可能读旧版本的事务都结束后
```

**delete mark 的本质**：把"逻辑删除"和"物理删除"解耦。逻辑删除要快（事务路径上）、物理删除可以慢（后台慢慢做）。

#### undo 记录对比

| 操作 | undo 记录的内容 | 回滚动作 |
|------|----------------|---------|
| INSERT | 主键 | 按主键删掉新行 |
| **DELETE** | **整行内容** | **整行插回去** |
| UPDATE | 被改列的旧值 | 按旧值改回去 |

DELETE 的 undo 最"重"——因为要把行完整插回来，就必须记住整行。

---

### 阶段四：记 redo（WAL，与修改同步进行）

与 UPDATE 一致：标记删除的物理改动（行头标记位、二级索引条目）边改边追加 redo log buffer，物理粒度、顺序追加、WAL 原则不变（详见 update 文件阶段四）。

- delete mark 也是页内的物理修改 → 同样产生 redo
- 写 undo 本身产生的 redo 也在其中

---

### 阶段五：commit（两阶段提交）

```text
① redo prepare:   redo 写入 redo log file 并 fsync, 打 prepare 标记
② 写 binlog:      Server 层写入 binlog(ROW 格式记"删除"的行)并 fsync
③ redo commit:    redo 打 commit 标记 → 返回客户端 "OK"
```

2PC 对账规则、崩溃恢复、双 1 配置，与 UPDATE 完全一致。**此刻返回 OK，但数据其实只是"打了删除标记"，还没被物理清除。**

---

### 阶段六：异步落盘（与提交解耦）

后台线程按 checkpoint 时机把脏页（含 delete mark 的页）经 doublewrite 刷回 .ibd。与 UPDATE 完全相同。

> 注意此刻即使刷盘完成，行也只是"带标记的死行"，物理上仍占据空间。

---

### 阶段七：异步 purge（DELETE 独有）

这是 DELETE 与 UPDATE/INSERT 最大的差异点。commit 之后，`purge` 线程在后台做真正的清理：

```text
purge 线程的判定: 这行的"旧版本"是否已没人再需要?
  ├─ 没有更早的、还活跃的快照事务需要它 → 可以物理删
  └─ 还有事务可能需要读旧版本      → 先留着, 下轮再说

可以物理删时:
  ① 从聚簇索引叶子页里真正移除这行(前面的行往后挪, 压实空间)
  ② 从各二级索引里移除对应条目
  ③ 清理对应的 undo log 记录(undo 空间回收)
  ④ 若页内行太少 → 可能触发"页合并"(见核心概念)
```

#### 为什么 purge 要等

因为 MVCC：只要还存在"启动时间早于 DELETE 事务"的活跃快照读，它就可能需要看到这行的旧版本。purge 必须保证所有相关快照都结束，才不会删掉别人还需要的数据。

```text
时间线:
  事务T1(快照读, 已启动) ────────还在读───────────→
  事务T2(执行DELETE)  ──打标记──commit──→
                                    ↑
                  此时 purge 不能删(T1 可能还要读旧版本)
  T1 结束 ─ → purge 判定安全 → 真正物理删除
```

---

### DELETE 特有概念深入

#### 1. delete mark 与 MVCC 可见性

```text
行的可见性由行的"事务id + 回滚指针"决定:
  - 快照读(普通SELECT): 只看到自己快照内已提交的数据,
    被 delete mark 但事务提交在快照之后的行 → 对其不可见(表现为"删了")
  - 当前读(SELECT...FOR UPDATE / UPDATE / DELETE): 读最新版本
```

所以同一时刻，不同事务"看到"的行集合可能不同——这正是 MVCC 的多版本世界。

#### 2. purge 线程

```text
- MySQL 5.6+ 起 purge 独立于 Master Thread, 有专门的 purge 线程组
- innodb_purge_threads 控制线程数(默认4)
- 工作内容: 清理"已 delete mark 且无快照需要"的行 + 清理过期 undo
- 是异步的: DELETE 返回 OK 时它们可能还没做
```

长期不提交的大事务会导致 purge 无法推进 → undo 堆积 → 俗称"长事务拖垮数据库"的元凶之一。

#### 3. 页合并（Page Merge）

DELETE 删除行后页内出现空洞，purge 压实后页可能变得很空：

```text
[页A: 只剩 2 行, 大片空闲]  [相邻页B: 较空]
        ↓ MERGE_THRESHOLD (默认 50%)
若两页合并后能装下 → 合并成一页, 释放一个页, 可能递归调整父节点
```

- 与 INSERT 的页分裂相反，页合并回收 B+ 树空间
- `innodb_fill_factor` 影响初始预留空间；`MERGE_THRESHOLD` 控制合并阈值
- 大量删除后表文件不会立即变小（除非重建表 `ALTER TABLE ... FORCE` / `OPTIMIZE TABLE`）

#### 4. 删除全表 vs 分区删除

```text
DELETE FROM t;           逐行标记删除 + 慢慢 purge, 大表极慢(且占 undo)
TRUNCATE TABLE t;        直接重建表空间, 秒级, 不走 undo/逐行(DDL)
DROP PARTITION / 分区表   直接丢弃分区文件, 也是秒级(推荐大表清理方式)
```

**结论**：大表清空数据，永远优先考虑 TRUNCATE 或分区删除，而不是 DELETE。

#### 5. DELETE 与 UPDATE 在锁与写放大上的差异

```text
- DELETE 也要定位行 → 也要加锁(与 UPDATE 同)
- DELETE 的 undo 更大(整行) → undo 空间压力更大
- 删除不释放磁盘空间(只标记), 需要 purge + 重建表才能真正瘦身
```

---

### 一句话复述

> **DELETE = Server 解析优化(选索引定位待删行) → B+树下钻定位 → 先写 undo(整行) → 对行打 delete mark(逻辑删除，物理上行还在) → 边改边追加 redo → commit 走 2PC → 后台刷脏回 .ibd → 最后 purge 线程在所有快照结束后才真正物理删除并回收空间。核心差异：DELETE 是"两步删除"——事务内标记、事务后清除，中间靠 MVCC 保证快照读的正确性，purge 是它独有的异步收尾阶段。**


---

## SELECT 语句全链路详解（从客户端到磁盘）

> 本文抛开锁与并发细节，以一条 SELECT 为主线，把 MySQL 从收到查询到返回结果的完整过程讲透，重点突出 SELECT 独有的机制：MVCC 快照读、Read View、undo 版本链、索引选择与回表、执行器迭代模型等。与 UPDATE/INSERT/DELETE 不同，SELECT 是**只读路径**——它不产生 undo、不写 redo/binlog、不走 2PC，这是它最本质的特征。

主线 SQL：

```sql
SELECT name, age FROM td_company_profile WHERE id = 100;
```

---

### 一图流（整体流程图）

```mermaid
flowchart TD
    A["客户端 SQL：SELECT name,age FROM td_company_profile WHERE id=100"] --> B
    B["阶段一 连接器<br/>认证 + 权限 + 复用连接"]
    B --> C["阶段二 分析器<br/>词法/语法分析 → AST → 预处理"]
    C --> D["阶段三 优化器<br/>选索引(聚簇/二级) + 估成本<br/>生成执行计划"]
    D --> E["阶段四 执行器<br/>调用引擎接口, 迭代取行<br/>做过滤/排序/聚合"]
    E --> F["阶段五 引擎定位+取数<br/>B+树按页下钻→Buffer Pool命中<br/>未命中从.ibd加载"]
    F --> G["阶段六 MVCC可见性判断<br/>按Read View + undo版本链<br/>决定该行对本事务是否可见"]
    G --> H["返回结果集给客户端<br/>(只读, 不写undo/redo/binlog)"]
```

> SELECT 与写语句的根本区别：**它全程不落盘、不产生事务日志**（除非是 `SELECT ... FOR UPDATE` 这类当前读会加锁，或触发了 Change Buffer 合并）。它只"读"，但读到的可能是内存里的、也可能是拼出来的旧版本。

---

### 总览（六个阶段）

```text
阶段一  连接器:     认证 + 权限 + 连接复用
阶段二  分析器:     词法/语法分析 → AST → 预处理校验
阶段三  优化器:     选索引 + 估算成本 → 生成执行计划
阶段四  执行器:     按执行计划调用引擎, 迭代处理行
阶段五  引擎取数:   B+树下钻 → Buffer Pool 取页 → 定位行
阶段六  可见性判断: Read View + undo 版本链 → 拼出快照版本
```

---

### 阶段一：连接器

```text
① 校验用户名密码(或复用既有连接)
② 加载该用户的权限集合(表级 SELECT 权限在执行器 precheck 时再查)
③ 连接空闲超时由 wait_timeout 控制
```

---

### 阶段二：分析器

```text
① 词法分析: 把 SQL 拆成 token(关键字/表名/列名/运算符)
② 语法分析: 生成语法树 AST, 校验语法是否符合 SQL 规范
③ 预处理: 确认表存在、列存在、别名合法、聚合函数用法正确
```

---

### 阶段三：优化器（SELECT 的重中之重）

```text
① 选择访问路径(access path):
   ├─ 走哪个索引: 聚簇索引(主键) or 某个二级索引 or 全表扫描
   ├─ 是否回表: 二级索引拿到主键后, 是否要回聚簇索引取其他列
   └─ 是否覆盖索引: 查询列全在二级索引里 → 免回表(using index)

② 成本估算成本(cost):
   基于统计信息(索引基数 cardinality、行数、页数)估算
   各候选计划的 IO 成本 + CPU 成本, 选最小者

③ 生成执行计划(EXPLAIN 可以看到):
   table / type(访问类型) / key(用哪索引) / rows(预估行数) / Extra 等
```

#### 访问类型（type，从好到坏）

```text
system > const > eq_ref > ref > range > index > ALL
const/eq_ref: 主键/唯一索引等值(最优)
ref:          普通二级索引等值
range:        索引范围扫描
index:        扫整个二级索引树
ALL:          全表扫描(通常最差, 要避免)
```

#### 覆盖索引与回表

```text
回表(常规):  二级索引查 → 得主键 → 回聚簇索引取 name/age(两次树查找)
覆盖索引:    name/age 都在二级索引里 → 一趟就够(Extra: Using index)
```

#### 优化器可能做的"锦上添花"

```text
- 条件下推、索引条件下推(ICP)
- 子查询/外连接转内连接
- ORDER BY 利用索引避免 filesort
- LIMIT 提前终止扫描
- 选择 Merge/Block Nested Loop 等 Join 算法
```

---

### 阶段四：执行器（迭代器 / Volcano 模型）

```text
① 执行器调用引擎的接口: "打开这张表, 按执行计划取第一行"
② 引擎返回一行 → 执行器做过滤/投影(取 name, age) → 输出
③ 再调"取下一行" → 直到没有更多行
   — 即"火山模型": 每次 next() 拉一行, 逐行串起各算子
④ 若无索引(全表扫描): 引擎逐页扫, 执行器逐行判断 WHERE
```

现代 MySQL 在这基础上做了向量化/批量取(每次取一批行)的优化，但模型思想不变。

---

### 阶段五：引擎取数（B+树 + Buffer Pool）

```text
① 确定要访问的页: 从根页下钻(3~4层)到目标叶子页
② 每层从 Buffer Pool 取页:
   ├─ 页在 BP(命中)   → 直接内存访问, 不碰磁盘
   └─ 页不在 BP(未命中)→ 从 .ibd 读入 16KB 整页(随机读)
                        (BP 满则按 LRU 淘汰一页, 脏页先刷回)
③ 叶子页内通过 Page Directory + 行头链表定位到行
```

Buffer Pool 的"以页为缓存单位"对 SELECT 尤其重要：**读一行会捎带缓存同页相邻行**，范围查询、顺序扫描时命中率极高。SELECT 是 Buffer Pool 的主要受益者和"数据加热者"。

---

### 阶段六：MVCC 可见性判断（SELECT 的灵魂）

这是 SELECT 与写语句最本质的区别点。读到的行不一定"就是磁盘上那行"，而是**按规则拼出来的一个可见版本**。

#### 快照读 vs 当前读

```text
① 快照读(一致性读, 普通 SELECT):
   不加锁, 读的是"事务启动那一刻的快照"版本
   → 可能读到 undo 里的旧版本(见下)

② 当前读(锁定读):
   SELECT ... FOR UPDATE / LOCK IN SHARE MODE / UPDATE / DELETE
   → 读最新版本并加锁, 保证读到的就是当前最新
```

#### Read View（读视图）

事务做快照读时，InnoDB 生成一个 Read View，记录"此刻活跃(未提交)的事务 id 列表"：

```text
Read View 关键字段:
  m_ids          : 生成快照时还活跃(未提交)的事务 id 集合
  min_trx_id     : 上述集合里的最小值
  max_trx_id     : 下一个要分配的事务 id(即集合里的最大值+1)
  creator_trx_id : 生成这个 Read View 的事务 id
```

#### 判断一行是否可见

每行的隐藏字段里有 `DB_TRX_ID`(最后修改它的事务 id) 和 `DB_ROLL_PTR`(回滚指针，指向 undo 里的旧版本)：

```text
对某行, 看它的 DB_TRX_ID(记为 trx_id):
 ① trx_id < min_trx_id       → 该版本在快照前就已提交 → 【可见】
 ② trx_id >= max_trx_id      → 该版本在快照后才产生   → 【不可见】
 ③ min ≤ trx_id < max:
      ├─ trx_id in m_ids      → 快照时它还没提交       → 【不可见】
      └─ trx_id not in m_ids  → 快照时它已提交         → 【可见】

若【不可见】→ 顺着 DB_ROLL_PTR 到 undo 里找旧版本, 重复判断,
              直到找到可见版本, 或没有更旧版本(则该行最终不可见)
```

#### undo 版本链

UPDATE/DELETE 写入的 undo，通过回滚指针串成一条"版本链"：

```text
当前行(最新版本) ──roll_ptr──→ undo旧版本1 ──roll_ptr──→ undo旧版本2 → ...
      ↑                                                          ↑
   磁盘/内存页里                                      越旧越靠后, purge 前还在
```

**SELECT 快照读就在这条链上"回溯"，拼出对它可见的那个版本。** 这就是为什么同一行、同一时刻，不同事务看到的"值"可能不同——它们手里的 Read View 不同。

#### 隔离级别与 Read View 生成时机

```text
READ COMMITTED(RC):        每次 SELECT 都生成新 Read View → 能读到别人刚提交的
REPEATABLE READ(RR, 默认):  事务内第一次 SELECT 生成, 之后复用 → 整个事务看到同一快照
（RR 下"可重复读"正是靠"读视图只建一次"实现的）
```

---

### SELECT 特有概念深入

#### 1. 为什么 SELECT 不写 redo/binlog

```text
SELECT 只是读取, 不改变任何数据页 → 无物理修改 → 无需 redo 重放
也不产生逻辑变更 → 无需 binlog 给从库重放
→ 所以 SELECT 不涉及 undo(除了它去【读】undo)、不涉及 2PC
```

例外：`SELECT ... FOR UPDATE` 等当前读会加锁（行锁/间隙锁），但**加锁不等于改数据**，仍不产生 redo。若它触发了 Change Buffer 合并，那部分页修改才会有 redo。

#### 2. 排序与临时表（filesort）

```text
ORDER BY 若不能利用索引有序性:
  → 把行取到排序缓冲区(sort buffer)里排序
  → 数据量大时落磁盘临时文件(见 Extra: Using filesort)
GROUP BY / DISTINCT 也可能用到临时表
→ 这是 SELECT 少数"会写磁盘"的场景(写临时文件, 非数据文件)
```

#### 3. 全表扫描的连锁反应

```text
WHERE 没命中索引 → 全表扫描 → 把大量页载入 Buffer Pool
  → 可能把热点页挤出(冷数据污染热缓存, 需靠 LRU 的 young/old 分区缓解)
  → 其它查询命中率下降 → 整体变慢
这就是"慢查询拖垮整个库"的常见路径
```

#### 4. JOIN 的几种算法

```text
Nested Loop Join(NLJ):      驱动表逐行 → 被驱动表用索引查(最常用)
Block Nested Loop(BNL):     被驱动表无索引时, 把驱动表行攒进 join buffer 批量比
Hash Join(8.0.18+):         等值连接且无索引时, 建哈希表探测(替代 BNL)
```

#### 5. 只读不落盘，但会"改变"存储引擎状态

```text
SELECT 虽不改数据, 但其副作用:
  - 加载页进 Buffer Pool(改变 LRU)
  - 可能触发 Change Buffer 的 merge(把缓存改动合并进页, 这才是写)
  - 可能清理 purge 需要的东西 / 影响统计信息
```

---

### 与写语句的对比总表

| 维度 | SELECT | INSERT/UPDATE/DELETE |
|------|--------|----------------------|
| 是否改数据页 | 否 | 是 |
| undo | 只去"读"旧版本 | 要"写"undo 记录 |
| redo | 不产生 | 边改边产生 |
| binlog | 不产生 | commit 时写(ROW 格式) |
| 2PC | 不涉及 | 涉及 |
| 锁(普通读) | 不加锁(快照读) | 加行锁/间隙锁 |
| 磁盘落盘 | 仅临时文件/预读 | 脏页经 doublewrite 刷回 |
| 核心机制 | MVCC + Read View + undo版本链 | WAL + 2PC + checkpoint |

---

### 一句话复述

> **SELECT = 连接器(认证) → 分析器(生成 AST) → 优化器(选索引+估成本+定计划) → 执行器(迭代拉行、过滤投影) → 引擎(B+树按页下钻、Buffer Pool 取数、未命中读盘) → MVCC 可见性判断(按 Read View 顺着 undo 版本链拼出对本次快照可见的版本) → 返回结果。它全程只读、不写 undo/redo/binlog、不走 2PC——最本质特征是"读到的可能不是磁盘上的那行，而是按 MVCC 规则拼出来的一个可见旧版本"。**


---

## MySQL 的恢复机制详解

> 本文把 MySQL（InnoDB）内部"崩溃后能自愈"的整套机制讲透：三大日志（redo / undo / binlog）的分工、写入路径上的事前防护（WAL、doublewrite、checksum、2PC）、崩溃恢复（crash recovery）的完整流程、checkpoint、purge，以及 binlog 在复制与按时间点恢复中的作用。

---

### 一、恢复机制全景（目标 → 手段）

MySQL 的"自愈"能力不是靠外部备份工具，而是**内建在写入路径里**——每次写数据的那一刻，redo / undo / checksum 就已经同步生成了。核心思想只有一句：

> **无论在哪一刻崩溃，重启后都能恢复到一个"事务一致"的状态——已提交的不丢，未提交的不留。**

```text
目标                              手段
─────────────────────────────────────────────────
1. 已提交的数据不能丢         →  WAL: redo log 先落盘(2PC 保证)
2. 未提交的数据要能撤销       →  undo log 回滚
3. 页不能写坏(半页/断页)      →  doublewrite + 页 checksum
4. 恢复要快(不用重放全部日志)  →  checkpoint
5. 跨机不丢、能回到过去       →  binlog(主从复制 + PITR)
```

---

### 二、三大日志的分工（先分清三本账）

| | redo log | undo log | binlog |
|---|---|---|---|
| 负责人 | InnoDB 引擎层 | InnoDB 引擎层 | Server 层 |
| 记录内容 | 物理改动(页号+偏移+新值) | 旧值(撤销信息) | 逻辑变更(ROW 格式记行) |
| 作用 | 崩溃后重放，恢复已提交改动 | 回滚未提交事务 + MVCC 读旧版本 | 主从复制 + 按时间点恢复 |
| 方向 | 向前恢复 | 向后回退 | 跨机复制 |
| 写入方式 | 循环写，顺序追加 | 回滚段(也是页) | 追加写 |

一句话区分：

```text
redo   保证"不丢"(向前重放已提交)
undo   保证"可退"(向后撤销未提交)
binlog 保证"跨机能复制、能回到过去"
```

---

### 三、事前防护：写入路径上的保险

这些机制在**数据写入的同时**就"顺手"生效，是恢复能力的根基。

#### 1. WAL（Write-Ahead Logging，先写日志后写数据）

```text
核心: 数据页可以不落盘, 但描述这次修改的日志必须先持久化。

改内存页 → 边改边追加 redo buffer → commit 时 redo fsync 落盘 → 返回成功
(快,不碰磁盘)   (内存,极快)              (唯一的强制磁盘动作)
```

因为 redo 已经落盘，所以**脏页可以放心地异步慢慢刷**——崩溃了靠 redo 重放就能追平。

#### 2. doublewrite（防断页）

写入 `.ibd` 时，16KB 页可能"写一半断电"（torn page）。doublewrite 的流程：

```text
脏页 → ① 顺序写到 dblwr 磁盘区域(完整副本, fsync)
     → ② 再写到 .ibd 真实位置(随机写, fsync)
```

**为什么需要它**：redo 只能在"完好的页"上叠加增量，页写烂了 redo 救不了。doublewrite 保证任何时刻都有完整副本可救。

#### 3. 页 checksum（发现损坏）

```text
每个 16KB 页头都带校验和(checksum)
→ 写入时计算, 读取时校验
→ 校验不符 → 判定该页损坏(torn page), 触发 doublewrite 恢复
```

#### 4. 2PC（redo 与 binlog 同生同死）

redo 和 binlog 是两个独立文件，必须保证"要么都成功、要么都当没发生"：

```text
commit 流程:
  ① redo prepare(刷盘 + 打 prepare 标记)
  ② 写 binlog(fsync)
  ③ redo commit(打 commit 标记)
```

崩溃恢复时靠 prepare 状态 + binlog 是否完整做对账（见下）。

---

### 四、崩溃恢复流程（crash recovery）

重启时 InnoDB 按以下顺序自愈：

```mermaid
flowchart TD
    A["重启, 读取 redo log 找 checkpoint"] --> B["扫描数据页, 校验 checksum"]
    B --> C{"页是否完好?"}
    C -->|完好| E["从 checkpoint 之后重放 redo log<br/>把已提交改动按物理位置重新应用"]
    C -->|损坏 torn page| D["从 doublewrite 区域<br/>取完整副本覆盖烂页"]
    D --> E
    E --> F["遇到 prepare 状态事务, 查 binlog 对账"]
    F --> G{"binlog 完整?"}
    G -->|完整| H["补 commit, 保留该改动"]
    G -->|不完整| I["用 undo 回滚该事务"]
    H --> J["恢复完成, 数据回到一致状态"]
    I --> J
```

#### 逐步说明

```text
① 读 checkpoint 位点: 确定 redo 从哪开始重放(之前的已落实, 不用重放)

② 校验数据页 checksum:
   ├─ 页完好        → 直接用
   └─ 页损坏(torn)  → 从 doublewrite 取完整副本覆盖修复

③ 重放 redo log: 把 commit 过的改动按物理位置重新应用到数据页
   (这一步才是真正"把数据写回磁盘")

④ 2PC 对账: 对 redo 处于 prepare 状态的事务, 查 binlog:
   有 binlog → 补 commit; 无 binlog → 用 undo 回滚

⑤ 恢复完成
```

#### 停电场景分析（doublewrite 的两段写）

```text
脏页 → ①顺序写 dblwr 区域 → ②随机写 .ibd 真实位置
              ↑停电点A          ↑停电点B
```

**停电点 A（写 dblwr 过程中断电）**

```text
.ibd 里的页还没被碰 → 是完好的旧页
dblwr 写了一半是垃圾 → 作废
重启: 页完好, 直接 redo 重放 → 数据恢复 ✓
```

**停电点 B（写 .ibd 过程中断电）——doublewrite 要防的就是这个**

```text
某个页写一半断电 → torn page(页损坏)
但 dblwr 里已有完整副本(fsync 过了)
重启: 校验 checksum 发现损坏 → 从 dblwr 拷回完整副本 → 再 redo 重放 → 数据恢复 ✓
```

#### 关键认知：什么能丢、什么不能丢

```text
能丢的: 内存里的脏页(没刷盘的) —— 有 redo 兜底, 丢了能重放回来
不能丢: redo log(commit 时 2PC 已 fsync)
        doublewrite 副本(写 .ibd 前已 fsync)
```

整个崩溃恢复的底气，正是这两样**在崩溃前就已稳稳落盘**的东西。

---

### 五、checkpoint（缩短恢复时间）

```text
checkpoint = 刷脏推进到的 redo 位点
脏页刷回 .ibd 后, 对应 redo 不再需要 → checkpoint 前移 → 空间可循环复用
```

三个作用：

```text
1. 缩短恢复时间: 没有 checkpoint, 掉电要重放全部 redo;
   有了它, 只需重放 checkpoint 之后那段
2. 释放 redo 空间: checkpoint 之前的 redo 可被新日志覆盖(循环写)
3. 双向调节: redo 快满(75%/90%)时被迫加速刷脏 → 推进 checkpoint → 腾空间
```

---

### 六、purge（清理过期 undo）

```text
作用: 清理"已 delete mark 且无任何快照还需要"的行 + 清理过期 undo
时机: 后台异步, 在 commit 之后的某个时间点
线程: 独立 purge 线程组(innodb_purge_threads, 默认4)
```

**为什么 purge 要等**：MVCC 下，只要还有事务的快照可能读到旧版本，就不能物理删除。长事务会一直"卡住" purge → undo 堆积 → 拖垮性能。这也是"避免长事务"的底层原因。

---

### 七、后台维护线程

```text
Master Thread   → 定期/空闲刷脏、合并 Change Buffer、purge(老版本)
Page Cleaner    → 专职刷脏页(8.0)
Purge Threads   → 专职清理过期 undo / 死行
```

这些线程让"刷脏、purge、checkpoint"在后台持续进行，把恢复成本提前摊平。

---

### 八、binlog 与复制 / 按时间点恢复

binlog 是恢复体系的"跨机延伸"：

```text
主从复制:  从库把主库的 binlog 拉过来重放, 保持数据一致
PITR:      用"全量备份 + 增量 binlog"恢复到某个时间点
           (例如误删数据后, 重放到删除前一刻)
```

binlog 三种格式：

```text
ROW      记录每行被改成什么(精确, 体积大) —— 推荐, 默认
STATEMENT 记录 SQL 语句本身(体积小, 但部分语句不安全)
MIXED     两者混合, 大部分走 STATEMENT, 不安全时切 ROW
```

---

### 九、核心思想总结

> **redo 保证"不丢"，undo 保证"可退"，doublewrite + checksum 保证"页不坏"，checkpoint 保证"恢复快"，binlog 保证"跨机能复制、能回到过去"。**

一张图收尾：

```text
                MySQL 写入路径(每次写都顺手买保险)
                          │
        ┌─────────┬───────┼────────┬─────────┐
        ▼         ▼       ▼        ▼         ▼
      redo      undo   checksum  doublewrite  binlog
      (不丢)   (可退)   (验损)    (防断页)   (复制/回溯)
        │         │       │        │         │
        └─────────┴───────┴────────┴─────────┘
                          │
                   崩溃恢复(crash recovery)
         checksum验损 → doublewrite修页 → redo重放 → undo回滚 → 2PC对账
                          │
                   恢复到"事务一致"状态
```

---

### 一句话复述

> **MySQL 的恢复机制 = 写路径上的四道保险（WAL 先写 redo、doublewrite 防断页、checksum 验损、2PC 保证双日志一致）+ 崩溃后的四步自愈（校验页 → 修复断页 → redo 重放已提交 → undo 回滚未提交）+ 平时的三项保养（checkpoint 缩短恢复、purge 清理 undo、后台线程刷脏）+ 跨机的兜底（binlog 复制与 PITR）。**

---

## 速查卡

```text
问: UPDATE 全链路六阶段?        → Server层(连接器→分析器→优化器→执行器) → B+树定位页(BP命中/未命中读盘) → 先写undo再改页(脏页) → 边改边记redo → 2PC提交 → 后台刷脏经doublewrite落盘
问: INSERT 与 UPDATE 差在哪?    → 不是"找已有行"而是"找插入位置"; undo最省(只记主键); 特有自增分配/Change Buffer/页分裂
问: DELETE 差在哪?              → 两步删除: 事务内打delete mark, commit后purge线程等所有快照结束才物理删; undo最重(记整行)
问: SELECT 为什么不写日志?      → 只读不改页 → 无undo/redo/binlog/2PC; 靠Read View+undo版本链拼出对本事务可见的版本
问: WAL 是什么?                 → 先日志后数据: 数据页可不落盘, 但描述修改的日志必须先持久化 → 脏页才能放心异步慢慢刷
问: 两阶段提交(2PC)怎么做?      → redo prepare → binlog落盘 → redo commit; 崩溃对账: prepare且binlog完整→补提交, 不完整→undo回滚, 保主从一致
问: 双1 是什么?                 → innodb_flush_log_at_trx_commit=1 + sync_binlog=1, 每次提交两次fsync, 最安全也最贵; 放松可能丢最近一秒日志
问: Buffer Pool 怎么取页/淘汰?  → 以16KB页为缓存单位, 命中直接用, 未命中整页读入; 满了按LRU(young 5/8 + old 3/8)淘汰, 脏页先刷回
问: checkpoint 是什么?          → 刷脏推进到的redo位点: 位点前日志可覆盖复用, 恢复只重放其后; redo用到75%/90%被迫强刷 → 写入毛刺根源
问: doublewrite 防什么?         → 防torn page(16KB写一半掉电): 脏页先顺序写dblwr区域(fsync)再写回.ibd; 页写烂了redo救不了, 靠副本整页拷回再重放
问: commit返回OK时磁盘是?       → 还是旧数据! 安全已由盘上redo承诺, 数据落盘是后台异步的事, 与commit完全解耦
问: 三大日志分工?               → redo保证"不丢"(向前重放) / undo保证"可退"(回滚+MVCC) / binlog保证"跨机复制+PITR回到过去"
```

一句话：**全链路的纪律只有两条：先日志后数据，提交的边界是日志落盘而非数据落盘——写路径先 undo 再改页、边改边记 redo、2PC 让 redo 与 binlog 同生同死（双1 最稳），落盘交给后台经 doublewrite 异步完成、由 checkpoint 推进；SELECT 只读不写日志，靠 MVCC 在 undo 版本链上拼出可见版本。**

