"""SQL 注入静态审计锁（WP4 条目 127，Java 等价实现）。

扫描 Java 源码中「SQL 字符串字面量 + 变量」的拼接：允许拼接的只能是静态
标识符常量（全大写字段/常量）或白名单局部变量（table/sets/placeholders/
marks/columns/select/clauses/where/order/limit/sql）；任何其它表达式视为
潜在 SQL 注入并报错退出 1。

用法::

    python scripts/audit_sql_injection.py [paths...]

默认扫描 ``agent-base/src/main/java`` 与 ``agent-base-memory/src/main/java``。
脚本只做静态文本检查，不执行代码。
"""

from __future__ import annotations

import argparse
import re
import sys
from dataclasses import dataclass
from pathlib import Path

_SQL_KEYWORD_RE = re.compile(
    r"^\s*(?:SELECT\s|INSERT\s|UPDATE\s|DELETE\s|REPLACE\s|CREATE\s|ALTER\s|"
    r"DROP\s|WHERE\s|ORDER\s+BY|LIMIT\s|VALUES\s|SET\s)",
    re.IGNORECASE,
)
_SQL_API_RE = re.compile(
    r"\b(?:execute|fetchAll|prepareStatement|createStatement|query|update)\s*\("
)
# 字符串字面量后紧跟 + 变量（或变量 + 字符串字面量）的拼接点。
_CONCAT_RE = re.compile(
    r'"((?:[^"\\]|\\.)*)"\s*\+\s*([A-Za-z_][A-Za-z0-9_]*)'
)
_SAFE_NAMES = frozenset(
    {
        "table",
        "sets",
        "placeholders",
        "marks",
        "columns",
        "select",
        "clauses",
        "where",
        "order",
        "limit",
        "sql",
        "OP_COLUMNS",
        "BLOCK_COLUMNS",
        "SUMMARY_COLUMNS",
        "VERSION_COLUMNS",
        "NODE_COLUMNS",
        "THREAD_COLUMNS",
        "PLAN_COLUMNS",
        "FILE_COLUMNS",
        "COLUMNS",
        "String",
    }
)


@dataclass(frozen=True)
class Violation:
    path: str
    line: int
    expression: str
    sql: str

    def __str__(self) -> str:
        return f"{self.path}:{self.line}: unsafe SQL string concatenation: {self.expression}"


def _is_safe(name: str) -> bool:
    if name in _SAFE_NAMES:
        return True
    if name.endswith("Columns") or name.endswith("columns"):
        return True
    # 全大写（含数字/下划线）视为静态常量标识符。
    return bool(re.fullmatch(r"[A-Z][A-Z0-9_]*", name))


def scan_source(source: str, *, path: str = "<string>") -> list[Violation]:
    violations: list[Violation] = []
    for lineno, line in enumerate(source.splitlines(), start=1):
        if not _SQL_API_RE.search(line) and not _SQL_KEYWORD_RE.search(line):
            continue
        for match in _CONCAT_RE.finditer(line):
            literal, name = match.group(1), match.group(2)
            if not _SQL_KEYWORD_RE.search(literal) and not _SQL_API_RE.search(line):
                continue
            if _is_safe(name):
                continue
            violations.append(Violation(path, lineno, name, literal))
    return violations


def scan_paths(paths: list[Path]) -> list[Violation]:
    violations: list[Violation] = []
    for root in paths:
        files = [root] if root.is_file() else sorted(root.rglob("*.java"))
        for file_path in files:
            if "target" in file_path.parts:
                continue
            try:
                source = file_path.read_text(encoding="utf-8")
            except OSError:
                continue
            violations.extend(scan_source(source, path=str(file_path)))
    return violations


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Audit Java SQL string concatenation for injection risks.")
    parser.add_argument("paths", nargs="*", type=Path)
    args = parser.parse_args(argv)
    roots = args.paths or [
        Path("agent-base/src/main/java"),
        Path("agent-base-memory/src/main/java"),
    ]
    violations = scan_paths(roots)
    for violation in violations:
        print(violation, file=sys.stderr)
    if violations:
        print(f"audit_sql_injection: {len(violations)} violation(s)", file=sys.stderr)
        return 1
    print("audit_sql_injection: ok")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
