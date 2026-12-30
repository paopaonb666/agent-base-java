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
        sec["entries"].append({"key": e["key"], "default": e["default"], "note": e["note"]})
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
    lines.append(" * 环境变量键清单骨架（W0）。")
    lines.append(" *")
    lines.append(" * <p>单一事实源为仓库根 {@code .env.example}；本文件与 {@code contracts/env.contract.json}")
    lines.append(" * 均由 {@code scripts/contracts/gen_env_catalog.py} 生成/校验，三方键集合必须一致。")
    lines.append(" * 本单只提供键清单，不改 {@code Settings} 解析逻辑；W5 将把 Settings 装载改为由")
    lines.append(" * 本 catalog 驱动（键 → 字段 + 解析器 + 示例值 + 默认值 + 条件必填），届时本骨架扩展为完整条目。")
    lines.append(" */")
    lines.append("public final class EnvKeyCatalog {")
    lines.append("")
    lines.append("    /** 一个环境变量键及其所属分节（按 .env.example 出现顺序）。 */")
    lines.append("    public record Entry(String key, String section) {}")
    lines.append("")
    lines.append("    /** 全部键（按 .env.example 出现顺序；W5 改为带解析器的完整条目）。 */")
    lines.append("    public static final List<Entry> ENTRIES = List.of(")
    for i, e in enumerate(entries):
        comma = "," if i < len(entries) - 1 else ""
        lines.append(f"            new Entry({java_str(e['key'])}, {java_str(e['section'])}){comma}")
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
