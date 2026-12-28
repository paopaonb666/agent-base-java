# Changelog

本文件格式遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [Semantic Versioning](https://semver.org/lang/zh-CN/)。

## [Unreleased]

独立仓库基线：由 `agent-base` 的 `feat/java-rewrite` 分支拆分而来（保留 240 个
Java 提交历史）。双 Maven 模块 `agent-base`（基座）与 `agent-base-memory`
（记忆子系统，对应 Python 独立包），特性面与 Python 0.3.0 对齐，HTTP wire
契约逐字节兼容（业务表 DDL 一致，可与 Python 版共用同一 MySQL 库；对话状态
快照表两侧各自管理）。权威清单：`README.md`（模块/配置/边界）与
`docs/java-differences.md`（有意差异、Java 扩展、逐条锚点）。

### Added（Java 侧扩展，择要）

- 检索质量：keyword/vector 证据通道加权 RRF 融合（#53，golden 门
  recall@5 0.9167 / MRR 0.8658）、两段式召回精排（#37，默认关，
  短名单 min-max 归一 + spread 信息门）、高显著度召回豁免（#181）、
  去重余弦预筛（#38）、关键词/向量下推（#326/#327/#324）。
- LLM 弹性：回落链（#71）、自研熔断器（#72）、流式 idle 看门狗、
  per-model 窗口（#4）、token 修正系数（#340/L88）、上下文窗口压力仪表
  （#19）。
- 治理与护栏：per-user 限流（#78）、全局 run 并发闸门（#79）、
  SSE 可选超时（L82）、工具循环检测（#5）、工具结果外置 + 分页回读
  （#6/#23）、不可信结果标记（#84）、四域上下文预算（#15）、
  会话历史压缩（#328/#330）、敏感内容红线（#48）。
- 服务面：结构化错误码（#91）、审计过滤与复合游标（#160/#176/L89）、
  /health 组件化（MCP 可见 #29、pools 观测段 #81）、CORS 暴露
  X-Request-ID / Retry-After（#227）。

### Changed

- 成本治理模块整体下线（对齐 Python `44c5883`）：删除 `extensions/costmeter`
  （CostGovernor / CostMeter / CostLedger / RedisCostCounters）、`COST_*` 配置节
  与 `cost_usage` 表、invoke 的 429 `budget_blocked` 预算门、`/health` 的 `cost`
  组件、`/metrics` 的 `llm_cost_cny_total` 与 `estimated_input` 指标；残留
  `COST_*` env 按 Python `extra=ignore` 语义静默忽略。新增纯观测计数器
  `LlmMetrics`：`llm_tokens_total{profile,direction}` 与
  `llm_calls_total{profile}`（profile 封闭枚举 main/fast，direction 封闭枚举
  input/output，非法 profile 抛 `IllegalArgumentException`），`build_llm` /
  fallback 链 / 快档视图无条件挂载 `UsageSinks.llmMetricsSink`（只记不限）。
- ADR-014 miner 数据挖掘管线（对齐 Python `44c5883` / `69b9a83` / `9ce76d4`）：
  新增 `modules/miner/`（`MinerModule` + 五阶段图 `scope → discover → extract →
  merge → report`，入口 `route` 节点按 `stage`/`__continue__` 路由支持断点续跑）；
  `MINER_*` 配置节（`max_candidates=40` / `seed_query_count=6` /
  `extract_concurrency=4` / `fetch_max_chars=20000` / `fetch_tool_name=web_fetch` /
  `artifact_dir=./artifacts/miner` / `thin_extract_retry=true`）；结构化输出经
  JSON Schema 提示 + 平衡括号解析（`MinerStructured`）；抽取有界并发、同 URL
  抓取共享、锚定窗口、垃圾文本防护、薄记录补源、候选级旁路落表与收割；
  merge NFKC 去重 + `[冲突]` 披露 + 组内最低置信度；report 写 CSV（utf-8-sig）/
  JSON / Markdown 产物，空产出不写产物不标 `finished`；`POST
  /v1/agents/{module}/threads/{thread_id}/continue` 断点续跑端点（未知线程 404、
  忙线程 409、完成态空转零模型调用）；`TASK_ROUTING_*` 配置节与
  `core/TaskRouting` 规则判定，`mode=auto` 优先级 miner > planner > chat，
  `mode=chat` 显式绕过，miner 缺席静默降级；regenerate 空 message 回溯树上
  human 原文路由（账本 C5/C6），附件 id 去重（C8）且 regenerate 忽略新附件（C9）；
  invoke 空消息由 422 改为 400「消息不能为空」（对齐 Python，regenerate 放行）。
  同步新增 `SCHEDULER_*` / `RETENTION_*` 配置节（调度器实现见后续 W1.5 条目）。
- W1.3 token 效率目录（对齐 Python `1c027d0` / `615df7b` / `c5e3a82` / `266ea41` /
  `7adc9ca` / `bf89d5f` / `7c566ad`）：
  - 上下文引擎：`buildModelInput` 修剪边界轮对齐（#18）+ 工具边界向后扩界纳入配对
    `AIMessage(tool_calls)`；旧 `ToolMessage` 超出最近 2 轮折叠为占位副本（#32）；
    非末尾悬挂 `ai(tool_calls)` 剥除（parity-05）；`countMessageTokens` 计入
    `tool_calls` JSON（#20），tool 消息走 ASCII 0.3 系数（#21，仅字符估算器生效）；
    `EstimatingTokenCounter` 覆盖 CJK 七区段（C2）；新增 `MEMORY_SUMMARY_PREFIX` 与
    摘要贴尾块（#19，注入顺序 `[frozen, summary, recall, attachment, human]`）；
    `MemoryPort.composeContext` 删除死参数 `query`（#102）。
  - planner：execute 输入改为 `[恒定纪律前缀, 原始 human 对象, 变量贴尾]`（#3/#31/#54），
    `produced` 单独过 `buildModelInput`；synth 只发 `[SYNTH_SYSTEM, 子任务清单+原始 goal]`
    （#4/#55）；goal 恒取最后一条 human（#29）；check 空输出/过短原地重试一次（#47）；
    plan goal 截 2000 字符（#50）。
  - 记忆后台：`consolidateBatch` ≤5 候选单次 LLM 调用 + 序号 JSON 解析 + 单对象容错 +
    解析失败逐候选回退（#74，保留敏感红线/去重预筛扩展）；滚动摘要按
    `covered_message_count` 增量切片并写回新覆盖数（#76），新增
    `MEMORY_SUMMARY_MIN_NEW_MESSAGES` 门槛（#77）；画像合并紧凑 JSON（#78）；
    `EXTRACTION_PROMPT` 压缩（#83）；转写工具行截 120（#84）。
  - 装配与工具：writer 显式 `tools=[]`（#51）；`CHAT_ECHO_TOOL=true` 显式开启 echo
    样板工具（#13）；附件头只留文件名+格式（#15）；`web_search` docstring 压缩（#11）；
    `formatWebContext` 单条摘要截 240 + 总预算 4000 且去除 engine 标签（#30/#34）。
  - 质量基线：全量测试 1066 全绿（851 基座 + 215 记忆包）；JaCoCo 行覆盖门 0.78
    （双 bundle 实测 0.8189 / 0.8187）；`Version.VERSION` 语义化版本格式由测试守护（#115）。

### 显式未迁移（启动期专项报错，非静默缺席）

- `python_repl` 工具（exec 级隔离语义未承诺）、DuckDuckGo 搜索引擎
  （走 Tavily）、MCP websocket transport（stdio / streamable HTTP /
  SSE 可用）。

