# 多机 / 网络分区 / 时钟漂移 / MySQL 故障转移 Runbook（P2-2 / G3）

本手册面向第二台主机或独立网络命名空间环境；**单机无法替代真实多机验收**，
未满足 G3 时只记录本地等价证据，不伪造多机通过结论。

## 1. 门禁与前置

- 需要：第二台主机（或可创建独立 Linux 网络命名空间的环境）、两机之间网络可达、
  Docker 可用、MySQL 主从/复制或共享存储方案、测试 API 基址与只读/健康凭据。
- 两机时钟需先由 NTP/chrony 同步；记录两机 `date -u +%s` 偏移。
- 不在生产数据上执行故障切换；使用隔离演练栈/临时数据库。

## 2. 本地等价证据（已完成/可复跑）

| 项 | 命令 | 证据 |
| --- | --- | --- |
| 宿主机与容器时钟偏移 + HMAC 时间窗（±窗口/窗口外） | `python scripts/chaos/clock_skew_drill.py` | `gap-closure/clock-skew-drill.json` |
| 双 API 权重切换 + 被动健康回退 + 版本回滚流量 | `python scripts/drills/canary_rollback_drill.py` | `gap-closure/canary-rollback-drill.json` |
| HA 栈单机故障矩阵（停/启 worker、api、Redis、RabbitMQ、冻结 worker） | `python scripts/chaos/ha_fault_matrix.py --out D:/agent-base-evidence/gap-closure/ha-fault-matrix.json` | 运行后生成 |

说明：`clock_skew_drill.py` 只读比较容器与宿主机 epoch 偏移（Docker Desktop 同宿主
预期 0~1s），并用 HMAC 签名验证服务端对窗口内时间戳放行、窗口外过去/未来时间戳
返回 401；不修改系统时钟。`canary_rollback_drill.py` 仅对 HA `/health` 做只读探测。

## 3. 多机演练步骤（需 G3）

1. 配置环境变量并先跑入口脚本（未配置时明确输出 blocked）：
   ```bash
   PRIMARY_HOST=<host1> SECONDARY_HOST=<host2> \
   PRIMARY_API_URL=http://<host1>:18001 SECONDARY_API_URL=http://<host2>:18001 \
     bash scripts/chaos/multi_host_drill.sh
   ```
2. 记录两机时钟偏移；若偏移超过防重放窗口（`MEMORY_AUTH_REPLAY_WINDOW_SECONDS`，
   默认 300s），验证 API 返回 401 并同步 NTP 后重试。
3. 停掉主 API/主节点上的入口流量，验证第二台主机上的 API 接管：
   - 使用反向代理/负载均衡把流量切到第二台主机；
   - 检查 `/health` 核心组件（checkpointer/mysql/run_worker/run_outbox/run_lease）；
   - 检查 outbox 积压、lease 过期与 worker 重新认领。
4. MySQL 主从切换（按实际架构执行）：
   - 确认复制延迟/GTID 位置；
   - 停止主库写入/切换只读，提升从库；
   - 更新 API 连接串并滚动重启（隔离演练栈）；
   - 验证已提交数据不丢、旧主恢复后重新加入不双写。
5. 网络分区：
   - 在隔离网络命名空间/防火墙阻断 API↔MySQL、API↔Redis、API↔RabbitMQ；
   - 验证健康检查 degraded、请求快速失败/重试、恢复后 outbox/lease 自愈；
   - 记录恢复时间与数据一致性检查结果。
6. 将实际输出写入 `gap-closure/multi-host-drill.json`（脚本自动生成部分字段，
   切换步骤人工补充命令输出摘要与时间线）；未实际执行前保持 `blocked`/`partial`。

## 4. 判定与残余风险

- 通过条件：双机 API 健康、时钟偏移在窗口内、故障切换后已提交数据完整、
  outbox/lease 无死信/无永久卡死、恢复后 `/health` 核心组件回到 `ok`。
- 未完成前，私有生产发布结论仍以 G3 待环境/待授权记录；不得用单机演练冒充多机。
