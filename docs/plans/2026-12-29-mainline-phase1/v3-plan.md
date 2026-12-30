> 存档副本，正式文本随任务附件提供，本文件为仓库内长期引用版本

# agent-base 主干改造方案 v3（第二轮质询整改版）

> 本文是对第二轮「宿敌审稿人」质询（新 P0×2、新 P1×8、新 P2×13、Gate G1–G7、T 矩阵倒挂、七维 17→32 分、裁决"打回重写（定点返修）"）的正式整改。
> **不改 v2 总体架构**（持久化游标 + 节点级单事务提交 + DB 租约 fencing + outbox 唤醒 + 提交视图事件日志 + 用途计量埋点），只做**定点返修**：补归属、拆视图、换投递键、分类心跳、定进程拓扑、原子化计量、校准发布与验收。
> 适用仓库：`D:\agent-base-java`（HEAD `0918f3b`，0.5.0 → 目标 0.6.0）。决策基线 D1/D3/D4 不变；D2、D5 的文本修订见 §11（需确认）。

---

## 0. 裁定与整改索引

| 质询项 | v2 缺陷一句话 | v3 整改落点 |
|---|---|---|
| **G1 / 新 P0-1** | `__run_cursor` 无 run 归属：同线程第二轮走"续跑"分支 `next=END` 直接 finish，0 token；补丁按 attempt 判会毁掉 resume | §2 游标归属信封 + Load 判定表 + 提交 #0 强制覆写 + 旁路清 cursor |
| **G2 / 新 P0-2** | attached 逐 token 实时流与 `EventCollector` 提交视图冲突；合并 delta 相对 `tool_call` 乱序；跨视图拼接规则缺失 | §3 tee 采集器（Live tap / Commit buffer）+ 连续 delta 段合并 + 队列模式 Redis Stream 非持久 live 桥 + 降级为提交视图的显式开关 |
| **G3 / 新 P1-2** | 终态 `PUBLISH` 丢失后 `/events` 永不关闭；跳号回补只在收到下一条消息时触发 | §4 静默超时 DB 对账巡检 + 终态必达关闭条件 + `events_expired`/水印 |
| **G4 / 新 P1-1、P1-5** | `event_id=md5(run+attempt)` 四生产者键冲突自吞消息；THREAD_BUSY 回退撞 `:0`；outbox 无 `available_at`、`insertOutboxEvent` 非 IGNORE、relay 持锁做网络发布 | §5 `dispatch_seq` 独立投递代次 + 统一 enqueue 助手 + outbox 三态两阶段 relay + `available_at`/`claimed_by` + `busy_retries` 列 + 引擎路径弃用 `RunLocks` |
| **G5 / 新 P1-3、P1-6、P1-7** | 心跳把 SQLException 当租约丢失集体自弃；fencing 不挡僵尸外部工具；维护线程进程归属/SIGTERM/`finalized_at='claiming'`/健康位全缺 | §6 心跳分类语义 + 租约临界自弃；工具调用前 DB lease 校验 + 幂等键建议 + 重叠窗诚实声明；worker 进程拓扑、SIGTERM drain 协议、`finalizer_claim_token`、维护 health/metrics、线程删除墓碑表 |
| **G6 / 新 P1-4、P1-8** | 用户配额无原子门；SSE 配额无存储；幂等键语义未定义；跨实例 Finalizer 刷不到死进程内存计量 | §7 `user_run_guards` 行锁配额、Redis ZSET 订阅配额、Idempotency-Key 语义；**用量在 `finish` 事务内原子落库**（废除 `flushRun`）；`memory_capture` 复用既有 TaskQueue/TaskHandlers 派发；压缩上下文归属 |
| **G7 / 新 P1-12 等** | Central 前置缺失、发布后验证不是 gate；env 门禁采集口径；契约工具 W0 未 spike；估算与 W 依赖矛盾 | §8 pom 元数据/GPG/sources/javadoc/flatten、**预发布 staging 本地仓库消费者验证**、`EnvKeyCatalog` 单源、springdoc/MockMvc 降级方案、PIT 变异门、WBS 与估算重排（50–65 人日含 buffer） |
| **P2-1…13** | 分页编码矛盾、`resumed` 无 ended_at、游标白名单误杀业务 extras、steer 无清理与竞态、事件保留期与截断、六处 persist 迁移与事务重试、契约 lint 可绕、env 断言口径、Central、阶段估算、`POST /v1/runs` 请求契约、`after_seq` 边界、outbox 调度列 | 散布 §2–§10，逐项见 §12 销账对照 |
| **T 矩阵倒挂 / DoD 漏洞** | T2/T6 无设计；T1 测不到僵尸；T3 同源自比；T13 孤儿；DoD4/5 可空壳 | §9 新增 T0、T15–T22，T3 改独立 DB 真值，T13 挂入 DoD1，DoD4 加签名身份证据规则，DoD5 加 PIT 与新类覆盖清单 |

---

## 1. v3 增量清单（相对 v2 的改动面）

**表结构（迁移 `0013_run_engine` 内一次性建）**

```sql
-- runs 增列（v3 新增，其余列继承 v2 §2）
ALTER TABLE `runs`
  ADD COLUMN `dispatch_seq` INT NOT NULL DEFAULT 0,               -- 投递代次（仅投递键用，与 attempt 解耦）
  ADD COLUMN `busy_retries` INT NOT NULL DEFAULT 0,               -- THREAD_BUSY 重试计数
  ADD COLUMN `queued_at` TIMESTAMP(6) NULL,                       -- 进入 queued 的时刻（陈旧判定用）
  ADD COLUMN `events_pruned_before_seq` BIGINT NOT NULL DEFAULT 0,-- 事件已裁剪水位
  ADD COLUMN `finalizer_claim_token` VARCHAR(64) NULL,            -- Finalizer 抢占令牌（不写 TIMESTAMP）
  ADD COLUMN `finalizer_claimed_at` TIMESTAMP(6) NULL,
  ADD KEY `idx_runs_status_queued` (`status`, `queued_at`);

-- outbox_events 增列（既有表，v2 称为"直接复用"；v3 明确需要调度列）
ALTER TABLE `outbox_events`
  ADD COLUMN `available_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  ADD COLUMN `claimed_by` VARCHAR(96) NULL,
  ADD COLUMN `claimed_at` TIMESTAMP(6) NULL,
  ADD KEY `idx_outbox_available` (`status`, `available_at`);

-- 新增两张小表
CREATE TABLE IF NOT EXISTS `user_run_guards` (       -- 用户级串行门（配额原子性的锁行）
  `user_id` VARCHAR(64) NOT NULL,
  PRIMARY KEY (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `thread_deletions` (      -- 线程删除墓碑（P1 缺项 3 / T6 的落点）
  `thread_id` VARCHAR(190) NOT NULL,
  `deleted_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`thread_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- usage_records 增一列（按 attempt 归因成本）
ALTER TABLE `usage_records` ADD COLUMN `attempt` INT NOT NULL DEFAULT 0;
```

**新增/改写类（文件级）**

| 类 | 包 | 职责 |
|---|---|---|
| `RunCursor` | `core.run` | 游标信封 `{v, run_id, attempt, next, input_applied}` 读写与归属判定 |
| `RunCommitter` / `TxRunner` | `core.run` | 节点提交事务（fencing + last_seq + 事件批 + checkpoint + cursor）；**整事务重试**（1213/1205 包裹整个事务，非单语句重试） |
| `RunDispatch` | `core.run` | 唯一 `enqueue(txConn, runId, reason)`：`dispatch_seq+1` → 读回 → `INSERT IGNORE outbox(md5(run_id:dispatch_seq))` |
| `RunEventCollector` | `core.run` | 节点级 tee：`live(event)`（可空）+ `buffer(event)`；连续 `delta` 段合并、顺序保持 |
| `RunLease` | `core.run` | 租约对象（owner/epoch/本地到期时刻），心跳由 `HeartbeatLoop` 维护；**新引擎不再使用 `RunLocks`** |
| `RunExecutor` | `core.run` | 顶层生命周期：Load（按 §2 判定表）→ 执行 → finish 事务（含 ledger 计量落库）→ Finalizer |
| `HeartbeatLoop` | `core.run` | 独立线程池（4）+ 失败分类（§6.1） |
| `RunOutboxRelay` | `core.run` | 两阶段 relay：`pending→inflight→published/pending(重试)/dead` |
| `RunQueueConsumer` / `RunWorkerMain` | `entrypoints.worker` / `extensions.runqueue` | 独立 worker 主类：consumer + relay + maintenance 三合一，带 SIGTERM drain |
| `RunMaintenance` | `core.run` | reaper（限流批）+ 陈旧 queued 重发 + interrupted 过期 + 保留期 + Finalizer 补跑 |
| `RunLiveBridge` | `entrypoints.server` | 队列模式 attached 实时流桥：读 Redis Stream `run:{id}:live` 从 0 开始 → HTTP SSE；失败降级提交视图 |
| `RunEventStream` | `entrypoints.server` | `/events` 回放 + 先订阅后回放 + **静默巡检** + 关闭判定（§4） |
| `EnvKeyCatalog` | `core.config` | env 键单一事实源（键→字段+解析器）；`Settings` 装载、`env.contract.json` 生成、参数化测试共用 |
| `UsageLedger` | `core.run` / `core.llm` | 挂在 `RunExecutionContext` 上的本次 run 计量批次（线程安全），`finish` 事务内落库 |

---

## 2. G1 游标归属（修新 P0-1）

### 2.1 游标信封与归属判定

```json
"__run_cursor": {
  "v": 1,
  "run_id": "018f...-uuidv7",
  "attempt": 2,
  "lease_epoch": 7,
  "next": "tools",
  "input_applied": true
}
```

- **归属只看 `run_id`，不看 `attempt` 相等**（重要纠正：若按 `attempt == cursor.attempt` 判，同 run 重试 claim 后 attempt 已 +1，会把自己的游标判成"别人的"，重试反而从入口重跑——第二轮反方案里 `attempt == c.attempt()` 的写法本身有此缺陷，v3 不采用）。`attempt`/`lease_epoch` 仅作审计与调试。
- 游标由 `RunCommitter` 独占写入，业务节点对 `extra` 中 `__run_*` 前缀键无写权限（`GraphStateJson` 只校验 `__run_` 前缀的保留键结构，**不再对未知业务键一概拒绝**，保留 `attachments/pending_approval/MinerState.*/plan seed` 等既有 extras）。

### 2.2 `RunExecutor.Load` 判定表（唯一入口，禁止在别处读 cursor 做分支）

| 情形 | 判定条件 | 动作 |
|---|---|---|
| A 本 run 续跑 | 快照存在 `__run_cursor` 且 `cursor.run_id == 本 run_id` | `next = cursor.next`；**不 apply input**；不额外写 #0（上次提交已写） |
| B 审批恢复 | 游标不属于本 run（或旧快照无游标），但 `kind == resume` 且快照含 `pending_approval.resume_node` | `next = pending_approval.resume_node`；**不 apply input**；消费 `pending_approval`（沿用既有审批决策校验/回填结果的代码路径，不重写）；执行**提交 #0** 覆写游标归属 |
| C 继续运行（miner 等） | 游标不属于本 run，`kind == continue` | 不 apply input；`next = graph.entry`（miner 由自身 `stage` 路由节点续跑）；提交 #0 覆写游标 |
| D 全新一轮 | 其余（含：旧线程已有上一轮 cursor、无 pending_approval） | **剥离旧 `__run_cursor`** → `apply(input)` → `next = graph.entry`；提交 #0 覆写游标 |

- **提交 #0 强制**：A 以外的任何首 claim 路径，都在进入节点循环前用 `RunCommitter.commit0` 写：状态（含新 apply 的输入或消费后的 pending 状态）+ `cursor={run_id: 本 run, attempt: 1, next: 表内值, input_applied: true}` + `run` 事件（seq=1）+ `last_seq` 递增 + 租约续期，同一事务。**同线程第二轮 invoke 必落 D 分支**（其 `run_id` 与上一轮不同），`next=entry`、`apply(input)`、`llm_calls>0`——空转路径从结构上不存在。
- `kind == resume` 的 `attempt` 由 claim 置 1（新 run），不继承父 run 的 attempt；父 run 在创建新 run 的同一事务里已 `paused→resumed, consumed_by_run_id=新id, ended_at=NOW(6), outcome='resumed'`（补 v2 漏的 `ended_at/outcome`，修 P2-2）。
- 旧 0.5.0 快照（无 `__run_cursor`）：走 D（普通 invoke 重新开始）或 B（审批暂停快照凭 `pending_approval` 恢复）；`entryOverride` 仅保留为旧代码路径参数，新引擎不依赖。
- 游标 `next` 指向当前图定义不存在的节点（版本升级后节点被删）：Load 时校验节点存在性，不存在 → 不续跑；若 run 尚在 `running` 则 finish `failed`，`error_code='cursor_node_removed'`（新增枚举），提示运维走 `/resume`/新 invoke；不静默重跑。

### 2.3 清 cursor 的三条旁路（v2 漏网）

1. `TreeService.materializeBranch` 重建 `GraphState` 时对 `extra` 执行 `remove("__run_cursor")`；
2. `CompactionService.compactionExtra` 中删除 `__run_cursor` 后再放 `compaction` 元数据；
3. `CompactionService` 触发条件改为**仅 `succeeded`（`DONE`/`PARTIAL`）终态**；失败/待重试/取消/暂停不压缩；压缩后台线程构造显式上下文 `{source:"compaction", user_id, module, thread_id, run_id:null}`，其 LLM 调用计入 `usage_records`（`source='compaction'`）。

**验收**：T0（同线程连续 3 轮 invoke，每轮 `runs.llm_calls>0` 且真实 `delta`；中途 paused→resume，新 run 首个 `step` 名为 `resume_node` 而非入口；每次提交后 `SELECT JSON_EXTRACT(state_json,'$.extra.__run_cursor.run_id')` 等于当前运行 `run_id`；`materializeBranch`/compaction 后快照无 cursor）。

---

## 3. G2 双视图流式与事件顺序（修新 P0-2）

### 3.1 采集器：Tee 语义 + 连续 delta 段合并

`RunEventCollector`（每节点实例，由 `RunExecutor` 注入 `NodeContext`）：

- **Live tap**（可空）：节点内每个事件立即回调 `liveListener`（inline=当前进程 `SseStreams` 队列；queue=Redis Stream，见 3.3）；**不写库、无 seq、无 `id:`**；
- **Commit buffer**：按到达顺序记录事件，规则：
  - `step`：沿用既有去重（同节点名 `running` 只取首见，pair `completed`）；
  - `delta`：**仅合并"连续出现的 delta 段"**——遇到任何非 delta 事件（`tool_call`/`step`/`plan`/`sources`）即封段；每段一条 `delta`，`content=该段拼接文本`，**位置 = 该段第一帧 delta 的位置**；
  - `tool_call`/`plan`/`sources`：原样、原序。
- 合并后一个 `chat` 节点（"先说一句 → 调工具 → 再总结"）的提交批次顺序为：`step(running,chat) → delta(前言) → tool_call(start) → tool_call(end) → delta(总结) → step(completed,chat)`，与真实直连流相对顺序一致；**不再把整节点文本挪到批次开头**。
- **顺序契约**：`run_events` 内事件相对顺序 = 直连 live 流的相对顺序（delta 以段为单位合并，非 delta 逐条）；验收比较"delta 按段拼接后的文本 + 非 delta 事件数组"严格有序相等，且 `tool_call` 与文本段的相对位置必须一致。

### 3.2 两种执行模式下的 attached 流（写死，二选一不再含糊）

| 模式 | `POST /v1/agents/{m}/invoke`（attached） | 说明 |
|---|---|---|
| `inline` | 与 0.5.0 完全同路径：Live tap 直接写 `SseStreams` 队列逐 token；节点提交时 buffer 写 `run_events`（含合并段） | 旧 UI 行为零变化 |
| `queue` | 默认 `RUN_LIVE_STREAM=redis-stream`：worker 的 Live tap 逐条 `XADD run:{id}:live MAXLEN ~4096`（`EXPIRE 3600`）；app 侧 `RunLiveBridge` 对每个 attached 会话 **`XREAD` 从 `0-0` 起读**（晚订阅也能取到早先 token，无订阅竞态），逐条转 HTTP SSE；worker 在 finish 提交后向 stream 追加 `done/error` 终态标记；app 同时起 1s 巡检读 DB 终态兜底，确保流必关。若 Redis 不可用或 `RUN_LIVE_STREAM=off`：**诚实降级为提交视图**——attached 流改走 `/events` 同款节点级回放（`step`/合并 `delta`/`tool_call`…），`CHANGELOG`/文档/OpenAPI 注明"queue 模式下 `invoke` 实时流为节点粒度，逐 token 直播需 Redis Stream 或改回 inline" | 旧 UI 无需改代码即可消费（它只读 `event:`/`data:`）；live 流 at-most-once、不重放、不保证；Redis Stream 仅作非持久传输，丢了由提交视图兜底 |

- **跨视图切换规则（只约束新客户端，旧 UI 不涉及）**：`invoke` 直连 live 流断线后，客户端不重连 live；改用 `GET /v1/runs/{id}/events?after_seq=已收到的最大已提交 seq`（若从未收到 seq 则从 `after_seq=0` 全量回放**提交视图**）。客户端必须**丢弃未提交节点对应的气泡草稿**，以 `/events` 的提交事件和 `run` 事件为重建基准——`/events` 永远不出现半截节点的 token（这是 v2 原则 1 的延续，写进 `contracts/events.md` 与 SSE schema 说明）。
- **契约不再声称**：`invoke` 直连流"逐字节等价"持久流；`delta` 合并后段数一致；只承诺"段拼接文本 + 非 delta 有序相等 + 段与工具的相对序一致"。

**验收**：T3 用**独立 Oracle**（直接 `SELECT event_json FROM run_events WHERE run_id=? ORDER BY seq`，不经 `/events`）与"客户端按断线—重连协议组装出的合并结果"比对；再用第二个独立实现（Python 小脚本从 HTTP 抓流按契约拼接）验证；用例含多段 delta + tool_call 交错的 chat 节点（mock LLM 先文本→工具→再文本）；queue 模式分别测 Redis Stream 与 `RUN_LIVE_STREAM=off` 降级两档。

---

## 4. G3 终态可达与事件保留（修新 P1-2、P2-5）

### 4.1 `/events` 流循环：订阅 + 回放 + **静默巡检**

```
onConnect(runId, afterSeq):
  1) 鉴权/属主；afterSeq 校验（int >= 0；非法 → 400 invalid_after_seq）
  2) 若 run.events_pruned_before_seq > afterSeq → 返回 410 {"code":"events_expired","pruned_before_seq":...}（JSON，不开 SSE）
  3) 可选 Redis SUBSCRIBE run:{id}:events → 缓冲（有界 256）
  4) highWatermark = SELECT last_seq, status FROM runs WHERE run_id=?
     if afterSeq is null → afterSeq = 0（或 Last-Event-ID；after_seq 优先于 Last-Event-ID）
  5) 分页回放 seq in (afterSeq, highWatermark]，每批 RUN_SSE_REPLAY_BATCH；每批/每 15s 穿插 ping；记录 lastSent
  6) 进入统一循环（不区分"实时/轮询"，都是这一条）：
       取出 Redis 缓冲（若有）中 seq > lastSent 的事件 → 发送并按序更新 lastSent；
       若缓冲出现 seq > lastSent+1 → 立即 SELECT 缺失区间补齐（at-least-once，按 seq 去重）；
       若 ≥ RUN_SSE_IDLE_PROBE_MS（默认 2000ms，≈2×poll）内未发送任何事件（或 Redis 断开）→
           SELECT last_seq, status FROM runs WHERE run_id=?；
           if last_seq > lastSent → 回 DB 拉 (lastSent, last_seq] 逐条发送；
           if 终态 且 lastSent >= last_seq → 发送完成（若终态事件未在回放中送出则本轮必已带出 done/error）→ complete 关闭；
       else 继续；每 15s 发 ping（不入库、无 id）
  7) 客户端收到 done/error 后主动 close 幂等（服务端重复 close 忽略）
```

- 关键改动：关闭条件不再依赖"必须收到 Redis 消息"；`done`/`error` 的 PUBLISH 丢失时，最坏 `RUN_SSE_IDLE_PROBE_MS + 一次 DB 读取` 内补发并关流。`ping` 只防传输层超时，不阻断巡检。
- 事件裁剪改为**保留期 + 单 run 水位**：取消 v2 `RUN_EVENTS_MAX_PER_RUN=5000 停写截断`；改为在提交事务内当某 run 的 `run_events` 行数超过 `RUN_EVENTS_PRUNE_KEEP`（默认 2000，正常 run 数条到数十条，几乎不触发）时按 `seq` 最旧成批删除，并把 `runs.events_pruned_before_seq` 推进到被删最大 seq；之后 `after_seq < 该水位` 的请求返回 `410 events_expired`（不开 SSE）。**封闭事件集保持不变，无需新增"截断标记"事件**。
- 保留期对齐：`RUN_EVENTS_RETENTION_DAYS` 默认改为 **30**（≥ `RUN_RETENTION_DAYS=30`）；清理时 `runs` 与 `run_events` 按同一批 `run_id` 删除（先子表后父表），不再出现"run 在详情在、events 却没了"；单表超期且 runs 已删的残留 `run_events` 按 `created_at` 兜底清。
- `after_seq` 边界：负数/非整/超长字符串 → 400 `invalid_after_seq`；`after_seq > last_seq` 按 `last_seq` 截断后进入实时等待（若 run 已终态立即关流）；`Last-Event-ID` 与 `after_seq` 同时存在 → 用 `after_seq`（文档写明），`Last-Event-ID` 解析失败且无 `after_seq` → 400。

**验收**：T16（阻断 PUBLISH：测试用 `FakeLivePublisher` 丢指定 seq，或停 Redis；断言 `/events` 在 `≤ 2×RUN_SSE_IDLE_PROBE_MS + 1s` 内收到补发的 `done` 并 complete；DB 终态 + 客户端只收到 `last_seq−2` 的最坏用例）；T16b（`events_expired`：把 cut 水位推高后旧 `after_seq` 得 410；retention 30/30 后 15 天 run 详情与事件同时在位）。

---

## 5. G4 投递代次、outbox 调度与 THREAD_BUSY（修新 P1-1、P1-5、P2-13）

### 5.1 `dispatch_seq` 独立投递代次（attempt 不再参与键）

所有"需要让 worker 再来领一次"的路径，**只准**调用 `RunDispatch.enqueue(txConn, runId, reason)`，它在调用方事务内：

```sql
-- (1) 同事务原子递增代次并读回
UPDATE `runs` SET `dispatch_seq` = `dispatch_seq` + 1 WHERE `run_id` = ?;
SELECT `dispatch_seq` FROM `runs` WHERE `run_id` = ?;          -- 同连接同事务，读到刚改的值
-- (2) 用新代次造确定性键；INSERT IGNORE 保幂等（同一次入队重试不重复）
INSERT IGNORE INTO `outbox_events`
  (`event_id`, `event_type`, `payload_json`, `status`, `attempts`, `created_at`, `available_at`)
VALUES (MD5(CONCAT('run.execute:', ?, ':', :dispatchSeq)), 'run.execute',
        JSON_OBJECT('run_id', ?), 'pending', 0, NOW(6), NOW(6));
```

- `attempt` 只表示"实际被 claim 执行的次数"（claim 时 +1；`THREAD_BUSY`/优雅让出时 -1），**不再出现在任何键里**：四条生产者（创建、reaper 重排、stale-queued 补发、busy 重试）各自 `dispatch_seq+1` 得到互不相同的键；同一生产者内部重试同代次 → 同键 `INSERT IGNORE` 幂等。**v2 的 `stale` 提前烧键、reaper 撞键、busy 撞 `:0` 三个吞消息场景全部消失**。
- `CoreStore` 新增 `insertOutboxEventIgnore(OutboxEvent)`（`INSERT IGNORE`）；因现有 `insertOutboxEvent` 全仓无调用方，直接将其 SQL 统一为 `INSERT IGNORE` 并在 javadoc 记语义变化，回归锁断言重复 event_id 不抛 1062。
- **陈旧 queued 重发判据改 `queued_at`**（不再用 `created_at`，正常排队慢的行不会误判）：`status='queued' AND COALESCE(queued_at, created_at) < NOW(6) - INTERVAL :stale SECOND` → `enqueue()`（新 `dispatch_seq` 即新键，不再有"已 published 的同键吞掉"问题；重复唤醒的代价是 consumer claim 0 行后 ack，无害）。所有进入 `queued` 的迁移（创建、reaper、busy、drain 让出）必须同位 SET `queued_at=NOW(6)`。

### 5.2 outbox 状态机与两阶段 relay（网络发布不持行锁）

- 状态：`pending → inflight → published`；失败回 `pending`（`attempts+1`，`available_at = NOW(6) + LEAST(60, 1 << LEAST(attempts,6)) 秒`）；`attempts >= 20` → `dead`。
- **TX1（领批，短事务）**：
  ```sql
  SELECT event_id, event_type, payload_json FROM outbox_events
   WHERE status='pending' AND available_at <= NOW(6)
   ORDER BY created_at, event_id LIMIT :batch FOR UPDATE SKIP LOCKED;
  UPDATE outbox_events SET status='inflight', claimed_by=:instance, claimed_at=NOW(6)
   WHERE event_id IN (:ids);
  COMMIT;
  ```
- **发布（事务外）**：逐条 `basicPublish`（`message_id=event_id`，持久化消息，publisher confirm 5s 超时）。
- **TX2（结算，短事务）**：成功 `UPDATE ... SET status='published', published_at=NOW(6) WHERE event_id IN (:ok) AND status='inflight' AND claimed_by=:instance`；失败按上式回 `pending` 或 `dead`。
- **残留自愈**：`status='inflight' AND claimed_at < NOW(6) - INTERVAL 120 SECOND` → 重置 `pending`（crash 在 TX1 与 TX2 之间）。
- 语义：outbox 只保证"最终会有一条唤醒消息送达某活着的 consumer"；重复/乱序/重投全部由 `runs` 的 claim CAS 吸收（`claim` 仅 `status='queued'` 成功）。`run_events` 不变。
- 健康：`/health` 组件 `run_outbox`：`oldest pending age > 60s` 或 `dead > 0` 判 degraded；`/metrics` 增 `run_outbox_pending`、`run_outbox_dead_total`、`run_outbox_publish_failures_total`、`run_outbox_oldest_pending_seconds`。

### 5.3 THREAD_BUSY 与 `RunLocks` 的去留（修 P1-5 的根）

- **新引擎（inline 与 queue）完全不再获取 `RunLocks`**：同一线程同时只有一个 occupying run 由 I1（`thread_index` 行锁 + `runs` occupying 查询）在创建/resume 时保证；执行期互斥由 DB 租约（`lease_owner/lease_epoch`）保证。`RunLocks` 标记 `@Deprecated`，只留在旧子图/旧调用路径，不进新 run 路径（v2 的"保留 RunLocks 导致 30s/60s 错位与 THREAD_BUSY"随之消失）。
- **防御性映射保留**（混合版本窗口若撞到 `THREAD_BUSY`）：`finish(THREAD_BUSY)` 单事务：`status='queued', attempt=GREATEST(attempt-1,0), busy_retries=busy_retries+1, dispatch_seq 经 RunDispatch 递增入队, queued_at=NOW(6), lease_owner=NULL, lease_expires_at=NULL`（`lease_epoch` 不回退，保持单调）；`busy_retries >= RUN_BUSY_MAX_RETRIES(10)` → `failed, error_code='thread_busy'`。**§3.3 的 `run_busy_retries_exhausted` 枚举删除，统一 `thread_busy`**。
- `RUN_BUSY_RETRY_SECONDS` 的延迟由 outbox `available_at` 实现：busy 入队时 `available_at = NOW(6) + INTERVAL :busyRetry SECOND`（`RunDispatch.enqueue` 增加可选延迟参数）。
- 混合版本部署协议（补 v2 缺项 1，见 §6.5）：升级顺序闸门保证 0.5.0 旧进程先排空，不允许旧进程与新引擎同线程并发。

**验收**：T17（① 首次创建→stale 触发→`dispatch_seq` 单调且每个 outbox event_id 唯一，正常排队 90s 后只产生 1 条 pending/已发布行；② 模拟 `THREAD_BUSY` 后重投消息真到、attempt 净不变、`busy_retries=1`；③ `insertOutboxEvent` 重复键不抛 1062；④ 停 broker 时 pending 行按 `available_at` 退避，恢复后送达；⑤ inflight 残留 120s 后自动回 pending）。

---

## 6. G5 心跳、租约、进程拓扑、SIGTERM 与删除墓碑

### 6.1 心跳失败分类（修新 P1-3）

```java
// HeartbeatLoop：每 run 任务跑在共享池（4 线程）；每 RUN_HEARTBEAT_SECONDS(15) tick
int n = UPDATE runs SET lease_expires_at = DATE_ADD(NOW(6), INTERVAL :lease SECOND),
                        heartbeat_at = NOW(6)
        WHERE run_id=? AND lease_owner=? AND lease_epoch=? AND status='running';  -- JDBC 查询超时 3s
if (n == 0) { exec.abort(LeaseLost); return; }        // 影响 0 行 = 确定易主/已终止 → 立即自弃
// 成功：lastRenewedMono = System.nanoTime()
catch (SQLException e) {                              // 连接失败 ≠ 租约丢失
    if (nowMono - lastRenewedMono > (lease - grace))  // grace = min(5s, lease/6)
        exec.abort(LeaseUnreachable);                 // 只有本地估算的租约临界才放弃
    else 记 WARN 后下个 tick 重试（可短退避 1s，不改变 tick 节奏）
}
```

- 30–45s 的 DB 抖动（lease 60s、grace 5s）→ 心跳持续重试不放弃，DB 恢复后继续续约，**不会集体自弃**；只有真易主（0 行）或本地缓存的租约刻将耗尽（`lease - grace`）才中止。
- 池化：4 线程共享池 + 单次 UPDATE 3s 超时；每 run 独立 `ScheduledFuture`；池满时 tick 顺延但在临界自弃判断上用单调时钟兜底。

### 6.2 工具调用的租约栅栏与诚实边界（修新 P1-6）

- **工具调用前栅栏**：`ToolPool` 在每个工具体真正发出前（拿到执行许可后、发 HTTP 之前）执行 `LeaseGuard.assertHeld()`——一条短查询
  `SELECT 1 FROM runs WHERE run_id=? AND lease_owner=? AND lease_epoch=? AND status='running' AND lease_expires_at > NOW(6)`（1s 超时；失败按"无法确认"处理 → 中止，不调用工具）。`assertHeld` 失败 → 抛 `LeaseLostException` → 节点中止，不写任何落库内容。
- **幂等键透传**：工具调用上下文新增 `idempotencyKey = "run:" + run_id + ":" + attempt + ":" + node + ":" + toolSeq`；`ToolPool` 将其写入 HTTP header `Idempotency-Key`（若工具体支持）与 `tool_call` 事件 `args` 旁的 `meta.run_attempt`；文档建议有副作用的外部工具服务按其去重。
- **诚实边界（写进 ADR-018 与用户文档）**：栅栏把重叠窗缩到"检查通过后、请求发出前"的微秒级；若旧进程在请求**发出后**才停顿（SIGSTOP/GC 恰在请求在途），该单个在途工具调用**无法被 fencing 拦截**——fencing 挡的是数据库写，不是已发出的 HTTP。承诺：**单次外部调用至多重叠 1 次**（不是无限重放）；建议所有副作用工具使用幂等键；对不能幂等的工具，文档标注 `RUN_TOOL_LEASE_CHECK=db`（默认）不构成外部分布式事务保证。
- T15（僵尸测试）：worker A 在"即将调工具"的测试钩子处 `SIGSTOP` → 等 `lease+reaper` → worker B claim 并跑完 → `SIGCONT` worker A：断言 A 恢复后首次 `LeaseGuard.assertHeld()` 失败、A **未再发出任何工具请求**（外部计数文件只出现 B 的 1 次）、A 的 `appendEvent/finish` 全部 0 行被拒（`LeaseLost` 日志）、B 的 `attempt=2` 且 `lease_epoch` 递增。

### 6.3 进程拓扑、默认开关、SIGTERM drain（修新 P1-7、缺项 2）

| 进程 | `inline` 模式 | `queue` 模式 |
|---|---|---|
| `agent-base`（app：HTTP/SSE） | 请求线程内执行 RunExecutor；**不启动** RunMaintenance/relay/consumer；`RUN_ENGINE` 相关线程不建 | 只创建 run/outbox、提供 `/v1/runs*`、`/events`、attached live 桥（`RunLiveBridge`）；**不执行图**；起 `RunOutboxRelay`（`RUN_OUTBOX_RELAY_ENABLED`，worker 没配时兜底，默认 true） |
| `agent-base-run-worker`（新主类 `RunWorkerMain`；compose 新 service `run-worker`，`stop_grace_period: 45s`） | 不启动（无 queue 模式不跑） | 三合一：`RunQueueConsumer`（并发=`RUN_WORKER_CONCURRENCY`）+ `RunOutboxRelay` + `RunMaintenance`；每个角色都按条件 UPDATE/行锁自协调，多副本安全 |

- **配置口径修正**：删除 v2 自相矛盾的 `RUN_MAINTENANCE_ENABLED`；改为仅 worker 内生效的 `RUN_WORKER_MAINTENANCE_ENABLED=true` / `RUN_WORKER_RELAY_ENABLED=true`（只在 `RunWorkerMain` 读；app 不读）。`RUN_AUTO_TAKEOVER` 只在 `queue` 模式有意义（默认 true，inline 忽略），并在 CHANGELOG/ADR-018 写明"仅 queue 模式承诺接管"（D2 文本修订见 §11）。启动校验 fail-fast：`RUN_EXECUTION_MODE=queue` ⇒ `RUN_QUEUE_URL` 非空；app 检测到 queue 模式但本机无 worker 属正常（worker 可独立部署）。
- **SIGTERM drain 协议（worker）**：注册 JVM shutdown hook（或 Spring lifecycle）：
  1. `draining=true`，`basicCancel` 停止拉新消息；relay/maintenance 停止领新任务（当前批做完即退）；
  2. 等待在途 run 至 `RUN_DRAIN_TIMEOUT_SECONDS`（默认 25s，**必须 < compose `stop_grace_period: 45s`**）；
  3. 仍存活的在途 run：撤销本地执行 token（协作式中止，不写 cancelled），并逐一**优雅让出**（单事务）：
     ```sql
     UPDATE runs SET status='queued', attempt=GREATEST(attempt-1,0),
            dispatch_seq=dispatch_seq+1, queued_at=NOW(6),
            lease_owner=NULL, lease_expires_at=NULL
      WHERE run_id=? AND status='running' AND lease_owner=? AND lease_epoch=?;
     -- 读到新 dispatch_seq 后 INSERT IGNORE outbox(run.execute, md5(run:dispatch_seq), available_at=NOW(6))
     COMMIT;
     ```
     （`attempt-1` 使优雅让出不消耗 attempt；已提交的 cursor 保证下一 worker 从 `cursor.next` 续跑；`lease_epoch` 不回退，旧进程立即自弃不得再写）
  4. 剩余时间退出进程（≤ 25s + 余量 < 45s）；compose 为 app 也加 `stop_grace_period: 20s`。
- **线程删除墓碑（补缺项 3/T6 设计）**：`DELETE /v1/agents/{m}/threads/{tid}` 改为单事务编排（复用 store 连接）：
  1. `INSERT IGNORE thread_deletions(thread_id, deleted_at)` 写墓碑；
  2. 对该线程所有 occupying run 逐个状态迁移到 `cancelled`（`running` 的另发本地/Redis 取消信号尽力中断）；
  3. 删 `ab_thread_states`、`thread_index`（顺序同旧 `ThreadDataPurger`，但**先墓碑后删状态**）；
  4. 提交。`RunCommitter.commit` 的事务前置条件加 `NOT EXISTS (SELECT 1 FROM thread_deletions WHERE thread_id=?)`（存在则整事务回滚，`RunExecutor` 收到 `ThreadDeleted` 中止，不落任何事件/快照）；`Finalizer` 的树回写在墓碑存在时跳过；`thread_retention` 走同一删除服务（不再直接 `purge`）。旧路径 `ThreadDataPurger.purge` 改为调用该服务，禁止绕过。
- **维护健康位**：`/health` 增组件：`run_worker`（三者心跳时间：maintenance 最后成功轮次、relay 最后轮次、consumer 最后消息/轮询时间，超过 3×周期判 degraded）、`run_outbox`（§5.2）、`run_lease`（`expired_leases_gauge` 持续 >0 判 degraded）；`/v1/ops/status` 暴露：`active_runs{status}`、`oldest_queued_age`、`outbox_pending/dead`、`last_maintenance_at`、`inflight_runs`。

### 6.4 `finalized_at` 不再写字符串

`finalizer_claim_token`/`finalizer_claimed_at` 两列（§1）：Finalizer 补跑以
`UPDATE runs SET finalizer_claim_token=:me, finalizer_claimed_at=NOW(6) WHERE run_id=? AND ended_at IS NOT NULL AND finalized_at IS NULL AND (finalizer_claimed_at IS NULL OR finalizer_claimed_at < NOW(6) - INTERVAL 60 SECOND)` 抢占（1 行胜出），做完 `UPDATE runs SET finalized_at=NOW(6) WHERE run_id=? AND finalizer_claim_token=:me`。Finalizer 各步保持幂等（树 tail 幂等、capture 幂等键、计量已不在 Finalizer——§7.4）。

### 6.5 混跑滚动升级协议（补缺项 1）

写入 `docs/releasing.md` 与 ADR-018，作为 0.6.0 硬性部署顺序：
1. 停旧流量：先滚动**排空/停掉全部 0.5.0 实例**（旧进程不认识 `__run_cursor`、不写 `runs`；混跑会让旧进程的 `REPLACE` 与 `RunLocks` 覆盖新引擎状态）；
2. 跑迁移（单实例 leader `GET_LOCK`，或 app 启动自迁）→ 校验 `core_schema_versions` 到 `0014`；
3. 起新版本 `agent-base`（`RUN_EXECUTION_MODE=inline` 或 `queue`）与 `agent-base-run-worker`（queue 时）→ 健康检查 `run_worker` 组件 ok；
4. 回滚：反向顺序——先停 worker（drain 让出）→ 降 app → 如需回 0.5.0 则只能回滚**代码**，数据库新表/新列保留（0.5.0 不认它们但不冲突）；`runs` 中未消费数据由新版本恢复后再降级，禁止 0.5.0 与 0.6.0 同时接流量。

**验收**：T2 重写为"真 SIGTERM + 在途长工具 run：worker 在 `RUN_DRAIN_TIMEOUT_SECONDS` 内退出、compose `docker stop`（默认不发 -t，按 45s grace）后 `runs.status='queued'` 且 `attempt` 净不变、新 worker 从 cursor 续跑成功"；T20（drain 期间外部工具被协作中止的计数约束）；T21（删除线程墓碑：running/paused 两态下删除→run 变 `cancelled`、迟到提交被 `NOT EXISTS` 拒绝、重启后 `ab_thread_states` 无新行）；T19（DB 抖动 30s：心跳不放弃、无接管、run 继续完成；真易主 0 行场景立即自弃）。

---

## 7. G6 配额、幂等与原子计量（修新 P1-4、P1-8、P2-4/12）

### 7.1 用户配额原子门：`user_run_guards`

`createRun` / `resume`（新建 run 的那一半）在同一事务内：

```sql
INSERT IGNORE INTO user_run_guards(user_id) VALUES (?);                 -- 幂等建门
SELECT user_id FROM user_run_guards WHERE user_id=? FOR UPDATE;         -- 用户级串行化（跨线程有效）
SELECT COUNT(*) FROM runs
 WHERE user_id=? AND status IN ('queued','running','paused','interrupted');  -- 用一个走 idx_runs_user_created 的等价计数或 (user_id,status) 索引
-- count >= RUN_MAX_ACTIVE_PER_USER 且本次要新增 occupying 行（新建）→ 回滚 429 rate_limited
-- resume：旧 paused→resumed(不再 occupying) 与新 run queued 一增一减，净不变；仍在该锁内完成
INSERT INTO runs (...) ;  -- + RunDispatch.enqueue(txConn, ...)
COMMIT;
```

同一用户的并发创建被 `user_run_guards` 行锁串行化，`COUNT` 与 `INSERT` 之间无窗口；不同用户互不阻塞（锁粒度=用户行）。I1 的 `thread_index` 行锁仍保留（线程维互斥）。新增索引 `(user_id, status)`（并入 0013 迁移）。

### 7.2 SSE 每用户订阅配额（多实例）

- Redis：`ZSET sse:sub:{user_id}`，member=连接唯一 token，score=到期毫秒；连接建立/每次 15s ping 时 `ZADD` score=NOW+120000；登记前 `ZREMRANGEBYSCORE key -inf NOW` 后 `ZCARD`，`>= RUN_SSE_MAX_PER_USER` → 429 `rate_limited` + `Retry-After`；断开 `ZREM`。进程崩→条目 120s 后自动过期清理。Redis 不可用/未启用：退化为单进程 `Semaphore`（文档注明仅单实例精确）。
- `/health`/`metrics`：`run_sse_subscribers{user}` 不聚合高基数字标签；只报总数 `run_sse_subscribers_total`。
- 订阅许可仍先于配额检查，`SubscriptionLimitException` 统一 429（沿用 v2）。

### 7.3 `Idempotency-Key` 在 `/v1/runs` 类端点的语义

- 仅 `POST /v1/runs`（创建）消费幂等键，作用域 `(user_id, "POST /v1/runs", key)`：首个请求完成创建后存 `run_id` 指针；同 key 重放返回**同一** 202 body（`run_id/thread_id/status` 按当前真实状态返回）；同 key 不同请求体 → 409 `idempotency_conflict`；执行中重复键 → 409/等待（沿用现有 `IdempotencyMiddleware` 语义，文档化）。`POST /cancel`、`/steer`、`/resume` 自身按状态幂等/409 定义，不强制幂等键（带键则同样走中间件）。
- 现有 `IdempotencySettings` 默认 `IDEMPOTENCY_ENABLED=false` 不变（默认关闭纪律）；DoD 的幂等验收在开启该开关下跑。

### 7.4 用量原子化：finish 事务内落库，废除 `flushRun`

- `RunExecutionContext` 持有 `UsageLedger`（本次 run 的**已提交尝试**计量缓冲，上限 500 条，超过记 `usage_ledger_overflow_total` 并丢弃最旧，防异常节点刷爆内存）。
- `LlmCallObserver.onCallEnd(LlmCallEnd end)`（v2 §7.1，含真实 `durationMs/ok/fallbackIndex/errorKind`）写入 `RunContext.ledger`；**非 run 来源**（`memory_capture` / `internal` / `compaction`）走进程级 `UsageRecorder` 周期批刷（`USAGE_FLUSH_INTERVAL_MS`，单 flusher，窗口化健康判定不变）。
- **`RunExecutor.finish` 单事务**（同一 `TxRunner`/连接）：
  1. fencing 状态迁移（`status/outcome/error_code/ended_at/version...`）；
  2. 批量 `INSERT INTO usage_records (run_id, user_id, ..., attempt, source='run', ok, duration_ms, ...)` 写入 `ledger` 全量；
  3. `UPDATE runs SET prompt_tokens=prompt_tokens+:dp, completion_tokens=completion_tokens+:dc, llm_calls=llm_calls+:lc WHERE run_id=?`（`dp/dc/lc` 来自同一 ledger）；
  4. `last_seq` 分配 + 终态 `done/error` 事件行；必要时 checkpoint（取消）；提交；
  5. 成功才清空 ledger（失败重试整事务）。**可重试 outcome（重排）也照此提交**：该 attempt 已发生的 LLM 成本计入汇总与明细（`attempt` 列区分），累计口径 = 各已提交 attempt 之和（含失败候选 `ok=0`）。
- **删除** `recorder.flushRun` 与 Finalizer 的执量职责：Finalizer 只做树 tail + capture 派发 + `finalized_at`。死进程在 finish 前被杀 → 该 attempt 的 LLM 调用无记录（未提交尝试不计账，写入文档）；finish 提交成功后任何时刻被杀 → 状态、汇总、明细、终态事件**同时已在库**，另一实例补跑 Finalizer 不丢也不重复。汇总与 `SUM(usage_records WHERE run_id=? AND source='run')` 恒等（同一事务写入，且合计列只加不减）。
- `memory_capture` 派发不再用 outbox：Finalizer 调 `MemoryCaptureDispatcher.dispatch(runId, userId, module, threadId)`——`TASK_QUEUE_ENABLED=true` 时用**既有**任务队列白名单里的 capture 类型发布（复用 `TaskHandlers.memoryCapture` 的既有路由/幂等键 `capture:{run_id}`）；否则本地 `Background.spawn`（0.5.0 行为）。`memory_capture` 的 LLM 调用由 `UsageRecorder` 记录 `source='memory_capture'`、`user_id=真实用户`。
- `CompactionService`：仅成功终态触发；显式上下文 `source='compaction'`；`compactionExtra` 去 cursor（§2.3）。

**验收**：T18（finish 后立刻 `SELECT SUM` 与 `runs` 汇总相等，无需等待；在 finish COMMIT 后、Finalizer 前 `kill -9`，另一实例补跑 Finalizer 后汇总/明细仍相等、树 tail 只出现一次；失败重试两次的 run，汇总=两 attempt 之和且 `attempt` 列可区分；`memory_capture` 任务真被既有 handler 消费一次）；T8 增加"mock LLM 断流/取消/多候选回落"的 `duration_ms/ok` 断言；T9 保持窗口化健康。

---

## 8. G7 契约门禁、env 单源、Central 前置与验收有效性

### 8.1 env 契约：`EnvKeyCatalog` 单源（修 P2-8、v1 四店登记）

- 新增 `core.config.EnvKeyCatalog`：**每个环境变量一条记录** `(envKey, section, field, parser, sampleValue, defaultSupplier, requiredWhen)`；`Settings.load` 从 catalog 驱动的解析器赋值（取代手写 `SECTION_NAMES`+`prefixes`+`applyXxx` 三处易漏登记）；`contracts/env.contract.json` 由同一 catalog 的测试生成/比对（不再用 `exportForDiagnostics` 反推）；参数化测试遍历 catalog：对每键 `sampleValue`（与默认值不同，JSON 类键给示例 JSON）调 `Settings.load` 断言**对应 getter** 变到期望值，根字段（`ENV` 等）与别名键同样覆盖。这样"漏登记被静默忽略"从根上消失（单源）。

### 8.2 OpenAPI / SSE 契约门禁的 W0 spike 与降级方案（修 P2-7）

- **W0 先做 2 天 spike 定路线**：(a) springdoc 对 `/{module}` 动态路径与 `SseEmitter` 的导出实验；(b) `@SpringBootTest(webEnvironment=RANDOM_PORT)` 真实 HTTP 抓 SSE 原始字节 vs `MockMvc asyncDispatch` 抓多帧的可靠性对比。
- **确定性方案（不依赖 springdoc 导出质量）**：
  - OpenAPI 以手维护 `contracts/openapi.yaml` 为准；**路由覆盖测试用 `RequestMappingHandlerMapping` 反射**生成 `(method, path pattern, produces)` 集合与 yaml 双向比对（含 `agent-base-memory` 的 `/v1/memory*` 全量、`/v1/usage`、`/v1/runs/*`）；响应校验用真实端口中每个端点的代表性 2xx/4xx 请求抓**真实 bytes** 喂 JSON Schema 校验器（SSE 端点按 §8.3 单独抓流）。
  - `contracts/lint` 递归解析本地 `$ref`，核心资源（`Run/RunList/RunEvent/Usage` 等显式清单）对象在**任意嵌套深度**都必须列 `required` 且 `additionalProperties=false`；禁止用 `oneOf/anyOf/allOf` 包裹核心资源来绕过（遇到组合子要么递归满足要么 lint 报错并记录豁免清单文件）。
  - SSE 契约校验：对真实端口抓完整流（含 `run/step/delta/tool_call/plan/sources/done/error/ping` 全部类型，`done`/`error` 至少各一例），逐帧 `(event,id,data)` 对照 `events.schema.json`；测试用测试时钟/短 `RUN_SSE_IDLE_PROBE_MS` 避免 15s ping 拖时长。
  - 6 连变异脚本放进临时 git worktree 逐项执行（每次 `git worktree add` 隔离、`mvn -q` 子进程跑对应测试，断言退出码非 0），任何一项未抓住总退出 1。

### 8.3 发布前验证（修 P1-12/P2-9）

- `pom.xml` 根补齐：`<url>`、`<licenses>`、`<developers>`、`<scm>`、`<distributionManagement>` 走 Central Portal；新增插件：`maven-gpg-plugin`（CI secret 私钥，profile `release`）、`maven-source-plugin`、`maven-javadoc-plugin`（`<doclint>none</doclint>`，避免百文件 doclint 阻断）、`flatten-maven-plugin`（`resolveCiFriendliesOnly`，并写消费者测试核实 flattened POM 无 `${project.version}` 残留）。
- **Gate 前移**：发布前 CI job：`mvn -Prelease -Drevision=0.6.0 install` 到**临时本地仓库目录**（`-Dmaven.repo.local=/tmp/stage-repo`）→ 在空目录放只含 `pom.xml` 的消费者项目（依赖 `io.github.paopaonb666:agent-base:0.6.0` 与 `agent-base-memory:0.6.0`，`<repositories>` 指向 `file:///tmp/stage-repo`）→ `mvn -q dependency:resolve` 成功 + javadoc/sources jar 存在 + `java -cp` 打印版本 == tag（剥 `v` 前缀由 workflow 脚本 `REV="${GITHUB_REF_NAME#v}"` 统一做）。**通过才允许打 Central tag**；发布后的匿名下载 job 仅为确认（失败升 0.6.1，文档写明不可撤回）。命名空间验证（GitHub 账号 `paopaonb666` 认领 `io.github.paopaonb666`）与 GPG key 作为 W0 清单首项先行确认。

### 8.4 验收有效性补强（修 DoD4/DoD5 漏洞）

- **DoD4 增**：安全验收证据**必须在已配置 `MEMORY_AUTH_SECRET` 的签名身份下产生**；未签名 dev 模式仅限单机开发，不得作为交付证据，并在 `/v1/ops/status` 显式 `identity_mode:"unsigned-dev"` + 启动 WARN（测试断言）；越权矩阵覆盖**全部 8 个** `/v1/runs*`+`/v1/usage` 端点（list/get/events/cancel/steer/resume/retry/usage）且对 `/steer` 用两个真实签名用户互测。
- **DoD5 增**：JaCoCo 除全局 0.78→0.80 外，对**新类显式 includes 列表**（`core/run/**`、`entrypoints/worker/RunWorkerMain`、`entrypoints/server/routes/RunsRoutes`、`entrypoints/server/RunEventStream`、`entrypoints/server/RunLiveBridge`、`extensions/runqueue/**`、`core/config/EnvKeyCatalog`）加规则 LINE ≥0.85 / BRANCH ≥0.75（防止把难测类挪包绕过）；新增 **PIT 变异门**（pitest-maven，仅 `core.run` 包，阈值 `MUTATION_SCORE ≥ 60`，越界即红）作为"断言有效性"的对抗检查；T 场景断言必须带**特异错误码/日志标记**（"失败可定位"落成 `error_code` 字段断言，不写空话）；`docs/releasing.md` 的每条命令由 CI `release-dry-run` job 实跑（stage 本地仓库方式，不触网发布）。

---

## 9. T 矩阵补强与 DoD v3

### 9.1 新增/重写用例

| 编号 | 场景 | 关键断言 | 挂入 |
|---|---|---|---|
| **T0** | 同线程连续 3 轮 invoke；中途 paused→resume | 每轮 `llm_calls>0` 有 `delta`；cursor.run_id == 当前 run_id；resume 新 run 首 `step` 为 `resume_node`；`materializeBranch`/compaction 后无 cursor | DoD1 |
| **T15** | 僵尸 worker（`SIGSTOP`→租约过期→B 接管→`SIGCONT`） | A 的 `LeaseGuard` 拒绝后不再发任何工具；A 写库 0 行被拒；B `attempt=2`、`epoch` 递增；外部工具计数 ≤1（B） | DoD1 |
| **T16** | 终态 PUBLISH 丢失 / Redis 停；`events_expired` 水印 | `/events` ≤ `2×IDLE_PROBE+1s` 收到补发的 `done`/`error` 并关闭；旧 `after_seq` 返回 410（JSON）；事件与 run 保留期同窗（30/30） | DoD1 |
| **T17** | 投递键与 outbox 调度 | 见 §5 验收①–⑤ | DoD1 |
| **T18** | 计量原子性 | 见 §7.4 验收 | DoD3 |
| **T19** | 心跳分类：DB 断 30s；真易主 0 行 | 抖动不放弃不接管；DB 恢复续约；0 行立即自弃 | DoD1 |
| **T20** | SIGTERM drain + 长工具 | compose 无 `-t` 的 `docker stop` 后 status=queued、attempt 净不变、新 worker 从 cursor.next 续跑成功 | DoD1 |
| **T21** | 删除线程墓碑 | 见 §6.3 验收 | DoD1 |
| **T22** | 配额与幂等 | 5 并发异线程创建同用户 → 恰 3 成功 2 个 429；`Idempotency-Key` 重放返回同 run_id、异体 409；SSE 第 4 条同用户连接 429；多实例（2 app）总配额仍生效 | DoD4 |

- **T3 重写**：基线 = 独立 Oracle（直读 `run_events` 表 + 独立 Python 抓流器），非 `/events` 自比；断线重连跨 2 个 app 实例；`Last-Event-ID`/`after_seq` 冲突用例；`queue` live stream 与 `RUN_LIVE_STREAM=off` 降级两档；含多段 delta 与 tool_call 交错的顺序断言（段与工具相对序）。
- **T1 保留 kill -9 测接管**，另由 T15 覆盖"旧进程复活+fencing+工具栅栏"（补 v2 T1 不可达的断言）。
- **T13** 挂入 **DoD1**（迁移双实例并发与条件 DDL），不再是孤儿。
- **T2/T6** 已在 §6.3 给出机制（drain 协议 / 墓碑表），验收与设计对齐。

### 9.2 DoD v3（五条，全部可机检）

- **DoD1 Run 引擎**：`RUN_EXECUTION_MODE=queue`（独立 `agent-base-run-worker` + app×2）下 **T0/T1/T2/T3/T4/T5/T6/T7/T13/T14/T15/T16/T17/T19/T20/T21** 全过；`inline` 仅承诺落库/取消/暂停恢复/原子计量，不承诺崩溃接管（文档+ADR-018 明示）；配置 `RUN_EXECUTION_MODE=queue` 缺 `RUN_QUEUE_URL` 启动 fail-fast 有用例。
- **DoD2 版本与发布**：`pom` `${revision}=0.6.0` 驱动 pom/Version/JAR manifest/镜像 label/README 标记一致（`VersionInfoIT` failsafe + `java -cp jar`）；**预发布 staging 本地仓库 → 空目录消费者解析成功的 gate 全绿后**才可打 tag；tag workflow 的 `REV` 剥 `v` 前缀；Central 元数据/签名/javadoc/sources/flatten 校验通过；OSV 门（SBOM：CycloneDX 插件生成 + osv-scanner 扫 `agent-base` 与 `agent-base-memory` 全部 compile/runtime 依赖，HIGH/CRITICAL 非 0）；文档不得再称"`mvn verify` 四门含依赖审计"。
- **DoD3 计量**：T8（含流断/取消/回落链 duration/ok 断言）+ T9 + **T18**；finish 事务内原子落库；`runs` 汇总 ≡ `SUM(usage_records WHERE run_id=? AND source='run')`；`/health` 窗口组件可自愈；`/v1/usage` 与 `/v1/runs/{id}/usage` 签名身份下仅返当前用户；**跨实例 Finalizer 补跑不丢计量**有用例。
- **DoD4 契约与安全**：`contracts/` 自 W0 起 CI 生效（OpenAPI 反射双向覆盖 + 递归 lint + 真端口 SSE 字节校验 + env catalog 逐键参数化 + 6 变异全红）；T10/T22 过；安全证据仅签名身份产出（未签名 dev 不得作证）；越权矩阵覆盖 8 端点；`reference-differences.md` 待修清零；Python 冻结横幅 + `freeze-policy.md` + Python CI 绿。
- **DoD5 质量与文档**：`mvn verify` 全绿 + JaCoCo 0.80 全局 + 新类显式 includes LINE≥0.85/BRANCH≥0.75 + **PIT `core.run` 变异分 ≥60**；surefire 禁 rerun；T 矩阵每条有实测试且断言特异 `error_code`；`CHANGELOG[0.6.0]`（含 D2/D5 文本修订、线程独占行为变化、queue 模式流式降级说明）、`docs/releasing.md`（CI dry-run 实跑）、ADR-018/019、README 重写；`scripts/e2e/` 清单全跑。

---

## 10. 配置项修订表（相对 v2，只列新增/改名/删除）

| 键 | v3 取值 | 变更说明 |
|---|---|---|
| `RUN_EXECUTION_MODE` | `inline`（默认）/`queue` | 不变；`queue` 需 `RUN_QUEUE_URL` |
| `RUN_AUTO_TAKEOVER` | `true`（仅 queue 生效；inline 忽略） | 语义收窄，ADR 写明 |
| `RUN_HEARTBEAT_SECONDS` / `RUN_LEASE_SECONDS` | 15 / 60 | 不变；心跳分类语义 §6.1 |
| `RUN_WORKER_CONCURRENCY` | 2 | 仅 `RunWorkerMain` 读 |
| `RUN_WORKER_MAINTENANCE_ENABLED` / `RUN_WORKER_RELAY_ENABLED` | true / true | 取代自相矛盾的 `RUN_MAINTENANCE_ENABLED`（仅 worker 进程内生效） |
| `RUN_DRAIN_TIMEOUT_SECONDS` | 25 | worker SIGTERM drain；compose `stop_grace_period: 45s` |
| `RUN_QUEUE_STALE_SECONDS` | 60 | stale 判定用 `queued_at` |
| `RUN_REAPER_BATCH` | 50 | 每轮最多处理 50 个过期租约（限流防风暴雨） |
| `RUN_BUSY_MAX_RETRIES` / `RUN_BUSY_RETRY_SECONDS` | 10 / 3 | 由 `busy_retries` 列 + outbox `available_at` 实现 |
| `RUN_LIVE_STREAM` | `redis-stream`（默认）/ `off` | queue 模式 attached 实时流传输；off=提交视图降级 |
| `RUN_SSE_IDLE_PROBE_MS` / `RUN_SSE_MAX_PER_USER` | 2000 / 3 | 静默巡检；Redis ZSET 配额 |
| `RUN_EVENTS_PRUNE_KEEP` | 2000 | 取代 `RUN_EVENTS_MAX_PER_RUN` 停写截断；按水位裁剪 + 410 |
| `RUN_EVENTS_RETENTION_DAYS` / `RUN_RETENTION_DAYS` | 30 / 30 | 对齐（v2 错配 14/30） |
| `USAGE_FLUSH_INTERVAL_MS` / `USAGE_BATCH_SIZE` / `USAGE_QUEUE_CAPACITY` | 1000 / 200 / 4096 | 仅非 run 来源（memory_capture/internal/compaction）批刷；run 来源 finish 事务原子写 |
| `IDEMPOTENCY_ENABLED` | false（默认） | `/v1/runs` 幂等语义在开启时生效（§7.3） |
| 删除：`RUN_EVENTS_MAX_PER_RUN`、`RUN_MAINTENANCE_ENABLED`、`RUN_BUSY_*` 以外 v2 中 `interrupted` 相关旧名保留 | — | — |

---

## 11. 需决策层确认的两处口径修订（v3 提案）

1. **D2 文本修订**：由原「Run 落库 + worker 自动接管 + SSE 按 run_id 重连」改为「Run 落库（两种模式都有）＋ **`queue` 模式**下 worker 自动接管；`inline` 模式仅落库/取消/暂停恢复，不承诺崩溃接管（文档与 ADR-018 明示）＋ SSE 按 `run_id` 从 `/events` 重连提交视图」。理由：单进程内联执行没有第二个执行者可接管，这是物理事实，不是设计保守。
2. **D5 文本修订**：明确「Python 冻结 = 仅修安全/阻断缺陷；其 CI 保留 lint/mypy/pytest/pip-audit 以守护对照实现自身不腐化；**取消跨语言契约哨兵**，契约以 Java 仓 `contracts/` 为唯一权威」。v2 两节表述矛盾，v3 统一为此一条。

另：`D4 一期四项` 的边界按 v3 维持在 v2 范围（`run_steers`、`/v1/usage`、`/v1/runs`、契约门禁是四项的必要组成或同 PR 修复；PIT/Central/JitPack 属发布修复项，不新增功能面）。

---

## 12. 第二轮销账对照（v3 落点速查）

| 编号 | v3 落点 |
|---|---|
| 新 P0-1 游标归属 | §2（信封 + Load 判定表 + 提交 #0 必写 + 三旁路清 cursor + T0） |
| 新 P0-2 双视图流式 | §3（tee + 连续段合并 + queue Redis Stream live 桥/off 降级 + 跨视图规则 + T3 独立 Oracle） |
| 新 P1-1 outbox 键冲突 | §5.1–5.2（dispatch_seq 单源 + enqueue 助手 + INSERT IGNORE + 两阶段 relay + available_at + T17） |
| 新 P1-2 终态丢失挂死 | §4.1（静默巡检 + 关闭判定 + T16） |
| 新 P1-3 心跳误自弃 | §6.1（0 行 vs SQLException 分类 + 本地租约临界 + grace + T19） |
| 新 P1-4 配额/幂等未定义 | §7.1–7.3（user_run_guards 行锁、Redis ZSET、Idempotency-Key 语义 + T22） |
| 新 P1-5 THREAD_BUSY 未闭合 | §5.3（新引擎弃用 RunLocks、busy_retries 列、单一 `thread_busy` 码、attempt 回退 SQL） |
| 新 P1-6 僵尸工具双发 | §6.2（LeaseGuard DB 校验 + 幂等键 + 重叠 1 次声明 + T15 SIGSTOP） |
| 新 P1-7 进程拓扑/drain/finalized_at/健康 | §6.3–6.4（RunWorkerMain 三合一、开始条件、drain 协议、compose 45s、claim token 列、health/metrics） |
| 新 P1-8 跨实例计量/捕获无消费者 | §7.4（finish 事务内 ledger 落账、废除 flushRun、复用 `TaskHandlers.memoryCapture`、compaction 上下文 + T18） |
| P2-1 分页 | §2.1 选择 keyset `(created_at, run_id)` 不透明游标；加 `(user_id, created_at, run_id)` 索引（并入 0013）；删除 `base64(id)>run_id` 矛盾表述 |
| P2-2 `resumed` 行清理 | `paused→resumed` 同事务 SET `ended_at=NOW(6), outcome='resumed'`（§2.2） |
| P2-3 游标白名单/旁路 | §2.1–2.3（只校验 `__run_` 前缀 + 三旁路清 cursor） |
| P2-4 steer 清理与竞态 | 保留期清理 `run_steers`（`consumed_at < NOW()-7d` 或随 run 保留期）；steer 插入先 `SELECT run_id FROM runs WHERE run_id=? FOR UPDATE` 再计数（≤16）+ INSERT；旧路由 404/429 沿用、409 映射文案写明 |
| P2-5 事件保留期/截断 | §4（30/30 对齐 + 水位裁剪 + 410，无新事件类型） |
| P2-6 六处 persist 迁移/取消/事务重试 | §1 `RunCommitter`/`TxRunner` 接管：start/steer/node/pause/cancel/结束 六个提交点全部走 committer；取消不写节点内容，仅剥离悬挂 tool_calls 后写终态快照+事件；`TxRunner` 整事务重试 1213/1205 |
| P2-7 契约实现风险 | §8.2（W0 spike + 反射路由覆盖 + 真端口抓流 + 递归 lint 禁组合绕过） |
| P2-8 env 采集/断言口径 | §8.1（`EnvKeyCatalog` 单源，含 sampleValue/requiredWhen） |
| P2-9 Central 前置 | §8.3（pom 元数据 + GPG/sources/javadoc/flatten + 预发布 staging 消费者 gate） |
| P2-10 估算/依赖/T13 | §13（新估算 50–65 人日含 buffer；W 依赖线性化；T13 挂 DoD1） |
| P2-11 `POST /v1/runs` 契约 | §6.4 补充：body=`{module, thread_id?(raw), message/attachments/mode/profile/parent_node_id/regenerate}`（复用 `InvokeRequest` 校验器）；`graph_module` 在 create tx 前用同一路由判定算出写库；`thread_id` 响应返回完整 `<module>:<raw>`；`treePrepare` 以 `run_id` 派生确定性 human node id，先于 create tx 调（幂等），失败重试复用，孤儿 node 由保留期清理 |
| P2-12 `after_seq` 边界 | §4.1（非法 400、越界截断、参数优先级、重复 close 幂等；`retry: 3000` 为可选字段） |
| P2-13 outbox 调度/relay 锁 | §5.2（available_at/claimed_by/claimed_at、两阶段、inflight 120s 自愈、attempts 上限 20 + dead + 指标） |
| T 矩阵倒挂 | §9（T0/T15–T22 新增；T3 独立 Oracle；T13 挂 DoD1；T2/T6 机制落 §6.3） |
| DoD 漏洞 | §9.2（DoD4 签名身份证据 + 8 端点；DoD5 新类 includes + PIT 变异门 + 文档 dry-run 实跑 + 错误码断言） |
| 缺项 1 混跑升级 | §6.5 部署顺序协议（先排空 0.5.0 → 迁移 → 起新版本；回滚顺序；禁止混接流量） |
| 缺项 2 SIGTERM | §6.3 drain 协议 + compose grace |
| 缺项 3 删除墓碑 | §6.3 墓碑表 + 删除服务事务 + 提交前置条件 + Finalizer 跳过 |
| 缺项 5 compaction | §2.3（仅成功终态触发 + 清 cursor + 上下文归属） |
| 缺项 6 慢客户端背压 | `/events` 发送队列 256，队列满或单帧发送超时 10s → 主动 complete 关闭连接（客户端按最后 `id:` 重连续传）；绝不静默丢业务帧；回放批次 ≤200；`RUN_SSE_MAX_PER_USER` 限并发 |

---

## 13. WBS 与估算修订（消除 v2 依赖矛盾）

| 阶段 | 内容（含 v3 增量） | 依赖（冻结物） | 净人日 |
|---|---|---|---|
| W0 | 冻结口径文档（§11 两项）、contracts 骨架 + **既有面先行门禁**（反射路由 + 真端口 SSE 抓流 spider 探针）、CI 三容器、`EnvKeyCatalog` 骨架、**Central 元数据/GPG/javadoc/flatten/命名空间验证 spike**、Python 冻结修复 | — | 4–5 |
| W1 | 迁移 0013/0014（GET_LOCK + 条件 DDL + 新增列/表/索引）、`RunStore`/`MysqlRunStore`/`MemoryRunStore`、状态机、`RunService`、`RunDispatch`+outbox 工具、`user_run_guards` 配额事务、`thread_deletions` | W0；**W1 结束冻结 RunStore/RunService/RunDispatch 接口** | 8–10 |
| W2 | `RunCursor`+`RunCommitter`/`TxRunner`、`CompiledGraph` 六提交点改造、`RunEventCollector`（tee+段合并）、`RunExecutor`/`HeartbeatLoop`/`RunLease`/`LeaseGuard`、finish 事务内 `UsageLedger` 落账、Finalizer（tree/capture/claim token） | W1 冻结接口 | 10–13 |
| W3 | `RunOutboxRelay`（两阶段）、`RunQueueConsumer`/`RunWorkerMain`、`RunMaintenance`（reaper 限流/queued 重发/interrupted TTL/保留期/Finalizer 补跑）、SIGTERM drain、health/metrics | W1 冻结接口（与 W2 并行，文件所有权隔离：W3 不碰 `CompiledGraph`/`RunExecutor`） | 7–9 |
| W4 | `/v1/runs*` 八端点、`RunEventStream`（回放+巡检）、`RunLiveBridge`（Redis Stream/降级）、`after_seq` 规则、旧路由委托、OpenAPI/SSE 契约与 lint/变异门、`POST /v1/runs` 请求契约 | W2+W3 | 7–9 |
| W5 | `LlmCallObserver` 接线（`LangChain4jRuntime`/`ResilientModelRuntime` 每候选计时）、非 run 来源 `UsageRecorder` 批刷、`/v1/usage`、`/health` 窗口、`CompactionService` 触发与上下文、`memory_capture` 派发、`socketTimeout/池` | W1+W2（observer 挂 W2 的 RunExecutor 前先在 W2 内留接口） | 4–6 |
| W6 | 版本单源/失败暴露、Docker `ARG REVISION`、staging 消费者 gate、Central 发布、OSV+CycloneDX、PIT 门、README/ADR-018/019、部署顺序文档、e2e 全量入 CI | W4+W5 | 6–8 |
| **B 缓冲** | 评审/联调/返工 | — | **+30%** |

- 净人日 ≈ **46–60**；含 30% 缓冲 ≈ **60–78 人日**（**单人约 12–16 周；双人 7–9 周**）。较第二轮质询建议的 45–65 再留出余量（新增 live 桥、guard 表、PIT、staging 发布门等）。
- 依赖线性化：`W0 → W1 → (W2 ∥ W3) → W4 → (W5 可与 W4 并行，若 W2 内已预留 observer 接口) → W6`；**不再出现"W5 依赖 W4 却又说 W2/W5 并行"的循环**；T13 归 DoD1。

---

## 14. 一句收尾

v2 的钢筋是真的，v3 把三处没打标签的钢筋补了铭牌——**游标认主（run_id）、投递认代（dispatch_seq）、计量认事务（finish 原子落账）**；把两张图纸合成一张（tee + 连续段合并 + 双视图契约），把"丢了终态就挂死"换成静默巡检兜底，把"心跳一抖全自弃"换成先分类再看租约临界，把"配额/幂等/发布/验收"里的软话换成了行锁、列、SQL 与可机检 Gate。架构不动，语义钉死；下一轮该带"带条件放行"的章来了。
