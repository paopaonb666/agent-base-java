# SSE 事件契约说明（W0 基线）

> 权威 Schema：`contracts/events.schema.json`（JSON Schema draft 2020-12，严格：`required` 列全 + `additionalProperties: false`）。
> 字段唯一依据：`agent-base/src/main/java/io/github/paopaonb666/agentbase/extensions/events/Events.java`。
> 本文件描述 W0 现状；W4 将新增 `run` 事件与 `id:`（见文末）。

## 帧格式（W0 现状）

每个事件一帧（`Events.encodeSse`）：

```
event: <type>
data: <Events.dataJson(event)>

```

- W0 **没有 `id:` 行**（无持久事件日志/无断线续传）。
- `data` 是单行 JSON，键序与 `Events.java` 的 `@JsonPropertyOrder` 一致；`JsonInclude.ALWAYS` 下 null 字段保留为 `null`（`DoneEvent.termination`、`ErrorEvent.code` 例外：`NON_NULL`，缺省省键）。
- `ping` 为心跳（15s 量级，防中间环节关闭空闲流），不入库。

## 封闭事件集（8 类型）

| type | Java record | 关键字段 / 枚举 |
|---|---|---|
| `ping` | `Events.PingEvent` | `type` |
| `step` | `Events.StepEvent` | `name`；`status ∈ {running, completed, error}`；`detail: string\|null` |
| `delta` | `Events.DeltaEvent` | `content`（token 增量） |
| `tool_call` | `Events.ToolCallEvent` | `call_id`、`name`、`phase ∈ {start, end}`、`args`、`result`、`status ∈ {ok, timeout, error, invalid, null}`、`duration_ms`、`error` |
| `plan` | `Events.PlanEvent` | `status ∈ {created, progress, replanned, done}`、`plan: PlanTask[]`（`id/goal/status ∈ {pending, running, done, failed}`）、`detail` |
| `sources` | `Events.SourcesEvent` | `sources: [{title, url}]`（基座预留，web_search 等模块可发布） |
| `done` | `Events.DoneEvent` | `thread_id`；可选 `termination ∈ {done, failed, partial, cancelled, recursion_limit, thread_busy, internal_error, paused}` |
| `error` | `Events.ErrorEvent` | `message`；可选 `code`（`ErrorCode` 封闭枚举 15 值） |

## 顺序约定

- 正常一轮：`step(running, <node>) → …delta/tool_call/plan/sources… → step(completed, <node>) → done`。
- 失败一轮：`error` 先于 `done`；`done.termination` 标注终态（`internal_error` / `llm_unavailable` / `cancelled` 等）。
- `ping` 可穿插在任意两次业务事件之间（心跳不改变业务事件相对顺序）。
- 取消/审批暂停等路径以 `done.termination` 收口；`PAUSED`（审批暂停）与 `CANCELLED` 为 additive 枚举值。

## 与代码的对应

- 类型判别：`Events.typeOf(event)`（未知类型抛 `IllegalArgumentException`）。
- 序列化：`Events.dataJson(event)`（唯一序列化器；HTTP `data:` 与持久日志共用口径）。
- 帧编码：`Events.encodeSse(event)`；`SseStreams` 只负责入队/去重/心跳。
- 契约测试：`ContractsOpenApiCoverageTest` 锁 HTTP 面；`EventsSchemaTest` 逐类型/逐枚举校验本 Schema。

## W4 计划（本文件 W0 不包含）

- 新增 `run` 事件（`{type:"run", run_id, attempt, started_at}`，`Events.typeOf` 登记）；
- 持久事件帧增加 `id: <seq>`（提交视图 `/v1/runs/{id}/events`），`ping` 仍无 `id`；
- `done`/`error` 载荷 additive 增 `run_id`；
- `delta` 在提交视图按「连续 delta 段」合并（段拼接文本与非 delta 相对序保持一致）。
