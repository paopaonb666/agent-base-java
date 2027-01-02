#!/usr/bin/env python3
"""从 .env.example 生成/校验环境变量契约与 EnvKeyCatalog 骨架（W0）。

用法：
  python scripts/contracts/gen_env_catalog.py            # 生成 contracts/env.contract.json 与 EnvKeyCatalog.java
  python scripts/contracts/gen_env_catalog.py --check    # 只校验，二者与 .env.example 不一致时退出 1

键集合口径：未注释的 `^[A-Z0-9_]+=` 行（`# KEY=...` 注释示例不计入）。
只依赖 Python 3 标准库。
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

SECTION_RE = re.compile(r"^#\s*─+\s*(.*?)\s*─+\s*$")
KEY_RE = re.compile(r"^([A-Z0-9_]+)=(.*)$")

CONTRACT_REL = Path("contracts/env.contract.json")
CATALOG_REL = Path("agent-base/src/main/java/io/github/paopaonb666/agentbase/core/config/EnvKeyCatalog.java")

# 与默认值不同且能通过 Settings 校验的示例值（JSON/枚举/路径/URL/带范围校验的键）。
SAMPLE_OVERRIDES = {
    "ENV": "probe-invalid",
    "AGENT_MODULES": "planner",
    "AGENT_MODULE_PACKAGES": "io.github.paopaonb666.agentbase.modules",
    "CORS_ORIGINS": "http://127.0.0.1:9999",
    "RATE_LIMIT_PROTECTED_PREFIXES": "/probe/",
    "IDEMPOTENCY_PROTECTED_PREFIXES": "/probe/",
    "PLANNER_VERDICT": "llm",
    "LLM_PROVIDER": "openai",
    "LLM_API_KEY": "probe-key",
    "LLM_BASE_URL": "http://127.0.0.1:1/v1",
    "LLM_MODEL": "probe-model",
    "LLM_FAST_BASE_URL": "http://127.0.0.1:1/v1",
    "LLM_FAST_MODEL": "probe-fast-model",
    "LLM_FAST_API_KEY": "probe-fast-key",
    "LLM_FAST_PROVIDER": "openai",
    "LLM_FALLBACKS": "[{\"model\":\"probe-model\",\"base_url\":\"http://127.0.0.1:1/v1\",\"api_key\":\"probe-key\"}]",
    "MCP_SERVERS_JSON": "{\"probe\":{\"command\":\"echo\",\"args\":[\"hi\"]}}",
    "CHECKPOINTER_BACKEND": "memory",
    "TOOLKIT_ENABLED": "calculator",
    "TOOL_FEWSHOT_PATH": "/probe/",
    "SEARCH_ENGINE_PRIORITY": "probe-invalid",
    "SEARCH_DDGS_BACKEND": "bing",
    "TAVILY_API_KEY": "probe-tavily",
    "MEMORY_PIPELINE_PROFILE": "all_main",
    "MEMORY_BACKEND": "mysql",
    "MEMORY_RECALL_MIN_SCORE": "0.25",
    "MEMORY_DEDUP_SKIP_COSINE": "0.46",
    "MEMORY_SALIENCE_EXEMPT_THRESHOLD": "0.45",
    "MEMORY_COMPACTION_RATIO": "0.35",
    "MEMORY_WEIGHT_VECTOR": "0.2",
    "MEMORY_WEIGHT_KEYWORD": "0.15",
    "MEMORY_WEIGHT_RECENCY": "0.07",
    "MEMORY_WEIGHT_SALIENCE": "0.07",
    "MEMORY_AUTH_SECRET": "probe-secret",
    "MEMORY_AUTH_SECRETS": "probe-secret",
    "LANGSMITH_API_KEY": "probe-key",
    "LOG_QUEUE_BACKEND": "probe-invalid",
    "LOG_QUEUE_URL": "amqp://guest:guest@127.0.0.1:1/%2F",
    "TASK_QUEUE_BACKEND": "probe-invalid",
    "TASK_QUEUE_URL": "amqp://guest:guest@127.0.0.1:1/%2F",
    "TASK_QUEUE_TASK_TYPES": "ingest",
    "TASK_QUEUE_RETRY_DELAYS_SECONDS": "30,120",
    "RUN_EXECUTION_MODE": "queue",
    "RUN_QUEUE_URL": "amqp://guest:guest@127.0.0.1:1/%2F",
    "RUN_QUEUE_NAME": "agent-base.runs.probe",
    "RUN_LIVE_STREAM": "off",
    "REDIS_URL": "redis://127.0.0.1:1/1",
    "REDIS_PASSWORD": "probe-secret",
    "MYSQL_POOL_SIZE": "9",
    "METRICS_TOKEN": "probe-token",
    "HEALTH_PROBE_MODEL": "true",
    "SCHEDULER_JOBS": "[]",
    "RETENTION_ENABLED": "true",
    "TOOL_FEWSHOT_MIN_SCORE": "0.5",
    "TOOL_RETRY_BACKOFF_BASE_SECONDS": "0.25",
    "TOOL_RETRY_BACKOFF_CAP_SECONDS": "9",
    "USAGE_ENABLED": "false",
    "USAGE_FLUSH_INTERVAL_MS": "250",
    "USAGE_BATCH_SIZE": "77",
    "USAGE_QUEUE_CAPACITY": "77",
    "USAGE_WINDOW_SECONDS": "7",
    "AUTH_API_KEYS": '{"probe":{"tenant_id":"t","user_id":"u","roles":["user"]}}',
    "AUTH_ROLE_PERMISSIONS_JSON": '{"reader":["RUN_READ"]}',
    "TOOL_POLICY_RULES_JSON": '[{"id":"probe","tool":"*","action":"ALLOW"}]',
    "LLM_PRICING_JSON": '{"*":{"input":1,"output":2}}',
}

# 已知仅 Python 侧消费/Java 侧显式忽略的键（不参与 Settings 快照变化断言）。
IGNORED_LEGACY_KEYS = {"SEARCH_DDGS_BACKEND"}


def sample_value(key: str, default: str) -> str:
    if key in SAMPLE_OVERRIDES:
        return SAMPLE_OVERRIDES[key]
    d = (default or "").strip()
    if d.lower() in ("true", "false"):
        return "false" if d.lower() == "true" else "true"
    if re.fullmatch(r"-?\d+", d):
        return str(int(d) + 1)
    if re.fullmatch(r"-?\d+\.\d+", d):
        v = float(d)
        if 0.0 <= v <= 1.0:
            return f"{v / 2:.2f}" if v > 0 else "0.5"
        return f"{v + 1.0:g}"
    if d.startswith("["):
        return "[]"
    if d.startswith("{"):
        return "{}"
    if "://" in d or d.startswith("jdbc:"):
        return "http://127.0.0.1:1/probe"
    return "probe"


def parse_env_example(path: Path) -> list[dict]:
    """解析 .env.example，返回按文件顺序排列的 entry 列表。"""
    entries: list[dict] = []
    section = "未分节"
    comment_buf: list[str] = []
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.rstrip()
        m = SECTION_RE.match(line)
        if m:
            section = m.group(1).strip() or section
            comment_buf = []
            continue
        km = KEY_RE.match(line)
        if km:
            key, default = km.group(1), km.group(2)
            note_parts = []
            for c in comment_buf:
                text = c.lstrip("#").strip()
                if text:
                    note_parts.append(text)
            note = " ".join(note_parts)
            if len(note) > 600:
                note = note[:597] + "..."
            entries.append({"key": key, "section": section, "default": default, "note": note})
            comment_buf = []
            continue
        if line.startswith("#"):
            comment_buf.append(line)
            if len(comment_buf) > 12:
                comment_buf = comment_buf[-12:]
        elif line.strip() == "":
            comment_buf = []
    return entries


def build_contract(entries: list[dict]) -> dict:
    sections: list[dict] = []
    index: dict[str, dict] = {}
    for e in entries:
        sec = index.get(e["section"])
        if sec is None:
            sec = {"name": e["section"], "entries": []}
            index[e["section"]] = sec
            sections.append(sec)
        sec["entries"].append({
            "key": e["key"],
            "default": e["default"],
            "note": e["note"],
            "sampleValue": sample_value(e["key"], e["default"]),
            "consumedBySettings": e["key"] not in IGNORED_LEGACY_KEYS,
        })
    return {
        "schemaVersion": 1,
        "source": ".env.example",
        "keyDefinition": "未注释的 KEY=value 行（^[A-Z0-9_]+=）；# KEY=... 注释示例不计入",
        "keyCount": len(entries),
        "sections": sections,
    }


def java_str(value: str) -> str:
    return '"' + value.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n") + '"'


def build_catalog_java(entries: list[dict]) -> str:
    lines: list[str] = []
    lines.append("// 由 scripts/contracts/gen_env_catalog.py 生成；不要手改。")
    lines.append("package io.github.paopaonb666.agentbase.core.config;")
    lines.append("")
    lines.append("import java.util.ArrayList;")
    lines.append("import java.util.Collections;")
    lines.append("import java.util.LinkedHashMap;")
    lines.append("import java.util.LinkedHashSet;")
    lines.append("import java.util.List;")
    lines.append("import java.util.Map;")
    lines.append("import java.util.Set;")
    lines.append("")
    lines.append("/**")
    lines.append(" * 环境变量键清单（W0 骨架 → W5 带示例值）。")
    lines.append(" *")
    lines.append(" * <p>单一事实源为仓库根 {@code .env.example}；本文件与 {@code contracts/env.contract.json}")
    lines.append(" * 均由 {@code scripts/contracts/gen_env_catalog.py} 生成/校验，三方键集合必须一致。")
    lines.append(" * 每个条目携带与默认值不同、可驱动 {@code Settings.load} 的 {@code sampleValue}；")
    lines.append(" * {@code consumedBySettings=false} 表示 Java 侧显式忽略的 Python 专属键。")
    lines.append(" */")
    lines.append("public final class EnvKeyCatalog {")
    lines.append("")
    lines.append("    /** 一个环境变量键、所属分节、示例值与是否由 Settings 消费。 */")
    lines.append("    public record Entry(String key, String section, String sampleValue, boolean consumedBySettings) {}")
    lines.append("")
    lines.append("    /** 全部键（按 .env.example 出现顺序）。 */")
    lines.append("    public static final List<Entry> ENTRIES = List.of(")
    for i, e in enumerate(entries):
        comma = "," if i < len(entries) - 1 else ""
        lines.append(f"            new Entry({java_str(e['key'])}, {java_str(e['section'])}, {java_str(sample_value(e['key'], e['default']))}, {str(e['key'] not in IGNORED_LEGACY_KEYS).lower()}){comma}")
    lines.append("    );")
    lines.append("")
    lines.append("    /** 全部键名集合（保持 .env.example 顺序）。 */")
    lines.append("    public static final Set<String> KEYS = Collections.unmodifiableSet(")
    lines.append("            new LinkedHashSet<>(ENTRIES.stream().map(Entry::key).toList()));")
    lines.append("")
    lines.append("    /** 按分节分组的键名列表（保持文件顺序）。 */")
    lines.append("    public static final Map<String, List<String>> BY_SECTION = buildBySection();")
    lines.append("")
    lines.append("    private EnvKeyCatalog() {}")
    lines.append("")
    lines.append("    private static Map<String, List<String>> buildBySection() {")
    lines.append("        Map<String, List<String>> grouped = new LinkedHashMap<>();")
    lines.append("        for (Entry entry : ENTRIES) {")
    lines.append("            grouped.computeIfAbsent(entry.section(), k -> new ArrayList<>()).add(entry.key());")
    lines.append("        }")
    lines.append("        Map<String, List<String>> frozen = new LinkedHashMap<>();")
    lines.append("        grouped.forEach((k, v) -> frozen.put(k, List.copyOf(v)));")
    lines.append("        return Collections.unmodifiableMap(frozen);")
    lines.append("    }")
    lines.append("}")
    lines.append("")
    return "\n".join(lines)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--repo-root", default=".", help="仓库根目录（默认当前目录）")
    ap.add_argument("--check", action="store_true", help="只校验，不写文件")
    args = ap.parse_args()
    root = Path(args.repo_root).resolve()
    env_path = root / ".env.example"
    if not env_path.is_file():
        print(f"[env-catalog] 找不到 {env_path}", file=sys.stderr)
        return 2
    entries = parse_env_example(env_path)
    contract_text = json.dumps(build_contract(entries), ensure_ascii=False, indent=2) + "\n"
    catalog_text = build_catalog_java(entries)
    contract_path = root / CONTRACT_REL
    catalog_path = root / CATALOG_REL

    if args.check:
        ok = True
        for path, expected in ((contract_path, contract_text), (catalog_path, catalog_text)):
            if not path.is_file():
                print(f"[env-catalog] 缺失文件：{path.relative_to(root)}", file=sys.stderr)
                ok = False
                continue
            actual = path.read_text(encoding="utf-8")
            if actual != expected:
                print(f"[env-catalog] 不一致：{path.relative_to(root)}（请运行 gen_env_catalog.py 重新生成）", file=sys.stderr)
                ok = False
        if not ok:
            return 1
        print(f"[env-catalog] OK：{len(entries)} 个键与 .env.example 一致")
        return 0

    contract_path.parent.mkdir(parents=True, exist_ok=True)
    catalog_path.parent.mkdir(parents=True, exist_ok=True)
    contract_path.write_text(contract_text, encoding="utf-8", newline="\n")
    catalog_path.write_text(catalog_text, encoding="utf-8", newline="\n")
    print(f"[env-catalog] 已生成 {CONTRACT_REL} 与 {CATALOG_REL}（{len(entries)} 个键）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
