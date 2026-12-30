# ADR-017：RabbitMQ 任务队列与事件总线（Java 实现）

- 状态：已采纳（Wave 3，对齐 Python 仓库 ADR-017）
- 日期：2026-12-29

## 背景

日志外送队列（ADR-015）只承载日志记录。记忆捕获、文档摄取、调度任务与
保留期清理此前在 API 进程内直接执行，无法在独立 worker 上扩容，也缺少
跨进程的重试/死信语义。Python 侧在 Wave 3 将 RabbitMQ 升级为任务 + 领域
事件总线；Java 侧同步落地。

## 决策

1. **客户端选型**：使用 `com.rabbitmq:amqp-client`（随 Spring Boot BOM，
   无额外安装步骤），不引入 Spring AMQP。`TaskQueue` 懒连接、同步发布、
   手动 ack；`AmqpSupport` 提供 URL 解析/百分号编解码等公共原语。
2. **拓扑**：`agent-base.tasks`（direct）、`agent-base.events`（topic）、
   `agent-base.dlx`（direct）；四个任务队列（`tasks.memory_capture` /
   `tasks.ingest` / `tasks.scheduler` / `tasks.retention`）、`dlq.*` 与
   `retry.<task_type>.<delay>s`（TTL + DLX 回主交换机）。队列/交换机名
   可由 `TASK_QUEUE_*` 覆盖。
3. **默认关闭**：`TASK_QUEUE_ENABLED=false` 时不连 broker、不起线程；
   开启后按 `TASK_QUEUE_TASK_TYPES` 白名单选择走队列的任务类型；payload
   只带引用并脱敏/截断（16 KB 上限）；入队失败回退进程内执行。
4. **D1=A 内嵌 worker**：`TASK_QUEUE_EMBEDDED_WORKER=true`（默认）时 API
   进程在 Spring 生命周期内启动内嵌 `TaskWorker`，关停时先停 worker 再关
   运行时；需要独立扩容时设 `false` 并使用 `TaskWorkerMain`（`--once` /
   `--queues`）或 compose `worker` profile。
5. **消费语义**：手动 ack + `task_idempotency` 消费幂等 + 单任务超时 +
   TTL 重试/死信 + 断线重连 + 优雅停机；消息属性统一 `delivery_mode=2`、
   `content_type=application/json`、`message_id`、`timestamp`、`headers`
   （含 `request_id`/`trace_id`）。
6. **可观测**：`/health` 增加 `rabbitmq` 组件（启用时探活，失败 degraded
   但不阻塞请求）；`/metrics` 增加 `task_queue_*` 与
   `rabbitmq_queue_ready{queue}` / `rabbitmq_queue_consumers{queue}`；
   `GET /v1/ops/status` 返回队列深度与 outbox 积压。

## 后果

- 单机默认形态仍是一个进程（内嵌 worker），不增加部署复杂度；需要扩容
  时独立 worker 与 API 共享同一 MySQL/RabbitMQ。
- 未做真实 RabbitMQ 容器集成测试（本机 Docker daemon 未运行）；单测用
  Mockito 替身覆盖协议适配层，真连语义由 compose/手工验收覆盖。
- DLQ 重放 API、优先级队列、画像合并进 consolidate LLM 等延后项与 Python
  侧一致，登记在 `docs/reference-differences.md`。
