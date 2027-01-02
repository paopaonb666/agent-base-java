# Agent-base 生成客户端

客户端与契约同仓维护，提供两套形态：

- `clients/java`：轻量 Java 客户端（JDK 21 HttpClient，无第三方依赖），覆盖 Run/审批/回放/诊断/分叉/用量/审计/隐私/记忆主端点；
- `clients/typescript`：轻量 TypeScript 客户端（fetch + SSE 解析），同样覆盖上述端点。

`scripts/contracts/gen_clients.sh`：

- 环境存在 `openapi-generator-cli` 时，从 `contracts/openapi.yaml` 生成完整客户端到 `clients/*/generated`；
- 否则回退到仓库内维护的轻量 SDK，并执行 `javac` 与 `tsc --noEmit` 编译校验；
- `--check` 仅执行编译校验（CI 用）。

生成产物不手工编辑；契约变更后重新生成并做 diff 检查。
