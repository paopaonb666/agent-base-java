# SSE 事件契约说明（W4）

> 权威 Schema：`contracts/events.schema.json`（JSON Schema draft 2020-12，严格：`required` 列全 + `additionalProperties: false`）。
> 字段唯一依据：`agent-base/src/main/java/io/github/paopaonb666/agentbase/extensions/events/Events.java`。

## 两种流

| 流 | 端点 | 帧 `id:` | 事件来源 |
|---|---|---|---|
| 直连 attached（旧 UI） | `POST /v1/agents/{m}/invoke` | 无 | live tap 逐条（inline 逐 token；queue 模式 `RUN_LIVE_STREAM=redis-stream` 经 Redis Stream 桥接，at-most-once） |
| 提交视图 | `GET /v1/runs/{id}/events` | 持久事件 `id: <seq>`；`ping` 无 `id` | `run_events` 表（节点级提交；连续 `delta` 段合并） |

`RUN_LIVE_STREAM=off` 或 Redis 不可用时 queue 模式诚实降级：attached 流改走提交视图同款节点级回放（逐 token 直播需 Redis Stream 或改回 inline）。

## 帧格式

- 提交视图持久事件：`id: <seq>\nevent: <type>\ndata: <Events.dataJson(event)>\n\n`；`seq` 单调递增、无空洞。
- 直连 live 帧：`event: <type>\ndata: <json>\n\n`（无 `id`）。
- `ping`：15s 量级心跳，无 `id`、不入库、不阻断静默巡检。
- `data` 是单行 JSON，键序与 `Events.java` 的 `@JsonPropertyOrder` 一致；`JsonInclude.ALWAYS` 下 null 字段保留为 `null`（`DoneEvent.termination`、`ErrorEvent.code`、`DoneEvent.run_id`、`ErrorEvent.run_id` 为 `NON_NULL`，缺省省键）。

## 封闭事件集（9 类型）

| type | Java record | 关键字段 / 枚举 |
|---|---|---|
| `run` | `Events.RunEvent` | `run_id`、`attempt`（≥1）、`started_at`；提交视图首帧（seq=1），live 流首帧无 `id` |
| `ping` | `Events.PingEvent` | `type` |
| `step` | `Events.StepEvent` | `name`；`status ∈ {running, completed, error}`；`detail: string\|null` |
| `delta` | `Events.DeltaEvent` | `content`（token 增量；提交视图按连续段合并） |
| `tool_call` | `Events.ToolCallEvent` | `call_id`、`name`、`phase ∈ {start, end}`、`args`、`result`、`status ∈ {ok, timeout, error, invalid, null}`、`duration_ms`、`error` |
| `plan` | `Events.PlanEvent` | `status ∈ {created, progress, replanned, done}`、`plan: PlanTask[]`（`id/goal/status ∈ {pending, running, done, failed}`）、`detail` |
| `sources` | `Events.SourcesEvent` | `sources: [{title, url}]` |
| `done` | `Events.DoneEvent` | `thread_id`；可选 `termination ∈ {done, failed, partial, cancelled, recursion_limit, thread_busy, internal_error, paused}`；可选 `run_id` |
| `error` | `Events.ErrorEvent` | `message`；可选 `code`（`ErrorCode` 封闭枚举 16 值，含 W4 `run_conflict`）；可选 `run_id` |

## 顺序约定与跨视图切换

- 正常一轮：`run → step(running) → …delta/tool_call/plan/sources… → step(completed) → done`。
- 失败一轮：`error` 先于 `done`；`done.termination` 标注终态。
- 提交视图按「连续 delta 段」合并：遇到任何非 delta 事件封段；非 delta 事件原样原序；段拼接文本与非 delta 事件相对序与直连流一致。
- 跨视图切换：attached 流断线后客户端不重连 live，改用 `GET /v1/runs/{id}/events?after_seq=<已收到的最大已提交 seq>`（无 seq 则 `after_seq=0`）全量回放提交视图；丢弃未提交节点的气泡草稿。`/events` 永不出现半截节点 token。
- `after_seq` 规则：`after_seq` 优先于 `Last-Event-ID`；非法（负数/非整/超长）→ 400 `invalid_after_seq`；`after_seq > last_seq` 按 `last_seq` 截断后进入实时等待（终态立即关流）；`run.events_pruned_before_seq > after_seq` → 410 `events_expired` + `pruned_before_seq`（JSON，不开 SSE）。
- 终态可达：静默巡检 `RUN_SSE_IDLE_PROBE_MS`（默认 2000ms）读 DB `last_seq/status` 补齐并关闭；终态事件缺失时服务端合成 `done`/`error` 帧（无 `id`）。

## 与代码的对应

- 类型判别：`Events.typeOf(event)`（未知类型抛 `IllegalArgumentException`）。
- 序列化：`Events.dataJson(event)`（唯一序列化器；HTTP `data:` 与持久日志共用口径）。
- 提交视图：`entrypoints.server.RunEventStream`；live 桥：`entrypoints.server.RunLiveBridge`。
- 契约测试：`ContractsOpenApiCoverageTest` 锁 HTTP 面；`OpenApiStrictLintTest` 锁核心资源严格 schema；`EventsSchemaTest` 逐类型/逐枚举校验本 Schema。
