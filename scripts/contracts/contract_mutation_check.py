#!/usr/bin/env python3
"""契约门禁变异验证（W0）：逐项施加单点变异，断言对应测试必须变红。

用法：
  python scripts/contracts/contract_mutation_check.py [--repo-root .] [--case ID ...]
                                                       [--mvn <mvn 可执行文件>] [--tmp-dir <目录>]

行为：对每个 case，把当前工作树（排除 .git / target）复制到临时目录 → 施加单点变异 →
运行对应 Maven 测试（必须非 0 退出，即"预期红"）→ 清理临时目录 → 汇总。
任一 case 未变红或执行异常，脚本退出 1。只依赖 Python 3 标准库。

环境：需要 JDK 21 + Maven（CI 由 actions/setup-java 提供；Windows 下默认优先 mvn.cmd，
也可用 --mvn 或环境变量 MVN_CMD 指定）。
"""
from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

CASES = {
    "drop-openapi-path": {
        "desc": "删掉 openapi.yaml 中 /v1/triggers/{job_name} 路径",
        "test": "ContractsOpenApiCoverageTest",
        "module": "agent-base",
    },
    "add-unregistered-endpoint": {
        "desc": "给 TriggersRoutes 临时加一个未登记的 @GetMapping(\"/__mutation_probe\")",
        "test": "ContractsOpenApiCoverageTest",
        "module": "agent-base",
    },
    "event-type-flip": {
        "desc": "把 events.schema.json 中 done.termination 类型改成 integer",
        "test": "EventsSchemaTest",
        "module": "agent-base",
    },
    "event-required-drop": {
        "desc": "从 events.schema.json 的 done.required 删除 thread_id",
        "test": "EventsSchemaTest",
        "module": "agent-base",
    },
    "env-add-key": {
        "desc": "给 .env.example 追加假键 __MUTATION_PROBE_KEY__=x",
        "test": "EnvContractTest",
        "module": "agent-base",
    },
    "openapi-core-schema-unstrict": {
        "desc": "删除 openapi.yaml 核心资源 Run 的 required 列表",
        "test": "OpenApiStrictLintTest",
        "module": "agent-base",
    },
}


def find_mvn(explicit: str | None) -> str:
    if explicit:
        return explicit
    env_cmd = os.environ.get("MVN_CMD")
    if env_cmd:
        return env_cmd
    if os.name == "nt":
        for name in ("mvn.cmd", "mvn.bat", "mvn"):
            found = shutil.which(name)
            if found:
                return found
    else:
        found = shutil.which("mvn")
        if found:
            return found
    raise SystemExit("找不到 Maven（可用 --mvn 或环境变量 MVN_CMD 指定）")


def mutate_drop_openapi_path(root: Path) -> None:
    p = root / "contracts/openapi.yaml"
    lines = p.read_text(encoding="utf-8").splitlines(keepends=True)
    target = "  /v1/triggers/{job_name}:"
    start = next((i for i, line in enumerate(lines) if line.rstrip("\r\n") == target), None)
    if start is None:
        raise RuntimeError("变异失败：openapi.yaml 中找不到 " + target.strip())
    end = start + 1
    while end < len(lines):
        line = lines[end]
        if line.startswith("  /") or (line and not line.startswith(" ") and not line.startswith("#")):
            break
        end += 1
    removed = "".join(lines[start:end])
    if "/v1/triggers/{job_name}" not in removed:
        raise RuntimeError("变异失败：未定位到完整路径块")
    p.write_text("".join(lines[:start] + lines[end:]), encoding="utf-8", newline="\n")


def mutate_add_unregistered_endpoint(root: Path) -> None:
    p = root / "agent-base/src/main/java/io/github/paopaonb666/agentbase/entrypoints/server/routes/TriggersRoutes.java"
    text = p.read_text(encoding="utf-8")
    idx = text.rfind("}")
    if idx < 0:
        raise RuntimeError("变异失败：TriggersRoutes.java 找不到类结束花括号")
    probe = (
        "\n    @org.springframework.web.bind.annotation.GetMapping(\"/__mutation_probe\")\n"
        "    public java.util.Map<String, Object> mutationProbe() {\n"
        "        return java.util.Map.of();\n"
        "    }\n"
    )
    p.write_text(text[:idx] + probe + text[idx:], encoding="utf-8", newline="\n")


def mutate_event_type_flip(root: Path) -> None:
    p = root / "contracts/events.schema.json"
    doc = json.loads(p.read_text(encoding="utf-8"))
    try:
        doc["$defs"]["done"]["properties"]["termination"] = {"type": "integer"}
    except KeyError as exc:
        raise RuntimeError(f"变异失败：events.schema.json 缺少路径 {exc}") from exc
    p.write_text(json.dumps(doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")


def mutate_event_required_drop(root: Path) -> None:
    p = root / "contracts/events.schema.json"
    doc = json.loads(p.read_text(encoding="utf-8"))
    try:
        required = doc["$defs"]["done"]["required"]
        required.remove("thread_id")
    except (KeyError, ValueError) as exc:
        raise RuntimeError(f"变异失败：events.schema.json done.required 无 thread_id（{exc}）") from exc
    p.write_text(json.dumps(doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")


def mutate_openapi_core_schema_unstrict(root: Path) -> None:
    p = root / "contracts/openapi.yaml"
    lines = p.read_text(encoding="utf-8").splitlines(keepends=True)
    try:
        comp = next(i for i, line in enumerate(lines) if line.rstrip("\r\n") == "components:")
        run = next(i for i in range(comp, len(lines)) if lines[i].rstrip("\r\n") == "    Run:")
        req = next(i for i in range(run + 1, len(lines)) if lines[i].rstrip("\r\n") == "      required:")
    except StopIteration as exc:
        raise RuntimeError("变异失败：openapi.yaml 找不到 components.schemas.Run.required") from exc
    end = req + 1
    while end < len(lines) and lines[end].startswith("      - "):
        end += 1
    p.write_text("".join(lines[:req] + lines[end:]), encoding="utf-8", newline="\n")


def mutate_env_add_key(root: Path) -> None:
    p = root / ".env.example"
    text = p.read_text(encoding="utf-8")
    if not text.endswith("\n"):
        text += "\n"
    text += "__MUTATION_PROBE_KEY__=x\n"
    p.write_text(text, encoding="utf-8", newline="\n")


MUTATORS = {
    "drop-openapi-path": mutate_drop_openapi_path,
    "add-unregistered-endpoint": mutate_add_unregistered_endpoint,
    "event-type-flip": mutate_event_type_flip,
    "event-required-drop": mutate_event_required_drop,
    "env-add-key": mutate_env_add_key,
    "openapi-core-schema-unstrict": mutate_openapi_core_schema_unstrict,
}


def copy_repo(src: Path, dst: Path) -> None:
    def ignore(_dir: str, names: list[str]) -> set[str]:
        ignored = {".git", "target", ".idea", ".vscode"}
        return {n for n in names if n in ignored or n.endswith(".log")}

    shutil.copytree(src, dst, ignore=ignore, symlinks=True)


TEST_FAILURE_MARKERS = ("<<< FAILURE!", "<<< ERROR!", "There are test failures.")


def classify(returncode: int, out: str, test_name: str) -> str:
    """只有「非 0 退出且输出明确显示目标测试失败」才算预期红。

    仅看退出码会把编译失败、覆盖率门失败等误判为变异生效；因此额外要求
    输出含 Surefire 测试失败标记且出现目标测试类名。
    """
    if returncode == 0:
        return "GREEN"
    if test_name in out and any(marker in out for marker in TEST_FAILURE_MARKERS):
        return "RED"
    return "ERROR"


def run_case(case_id: str, repo_root: Path, mvn: str, tmp_base: Path | None) -> tuple[str, int, str]:
    meta = CASES[case_id]
    work = Path(tempfile.mkdtemp(prefix=f"ab-contract-mut-{case_id}-", dir=str(tmp_base) if tmp_base else None))
    repo_copy = work / "repo"
    try:
        copy_repo(repo_root, repo_copy)
        MUTATORS[case_id](repo_copy)
        cmd = [
            mvn,
            "-B",
            "-q",
            "-Djacoco.skip=true",
            "-pl",
            meta["module"],
            "-am",
            f"-Dtest={meta['test']}",
            "-Dsurefire.failIfNoSpecifiedTests=false",
            "-DfailIfNoTests=false",
            "test",
        ]
        try:
            proc = subprocess.run(
                cmd,
                cwd=str(repo_copy),
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=600,
            )
            out = proc.stdout or ""
            return classify(proc.returncode, out, meta["test"]), proc.returncode, out
        except subprocess.TimeoutExpired as exc:
            out = (exc.stdout or "") if isinstance(exc.stdout, str) else ""
            return "TIMEOUT", 124, out
    finally:
        shutil.rmtree(work, ignore_errors=True)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--repo-root", default=".", help="仓库根目录（默认当前目录）")
    ap.add_argument("--case", action="append", choices=sorted(CASES), help="只跑指定 case（可重复）")
    ap.add_argument("--mvn", default=None, help="Maven 可执行文件（默认 MVN_CMD 或 PATH 中的 mvn/mvn.cmd）")
    ap.add_argument("--tmp-dir", default=None, help="临时目录基路径（默认系统临时目录）")
    args = ap.parse_args()
    repo_root = Path(args.repo_root).resolve()
    if not (repo_root / "contracts/openapi.yaml").is_file():
        print(f"[mutation] 不是仓库根目录（缺 contracts/openapi.yaml）：{repo_root}", file=sys.stderr)
        return 2
    mvn = find_mvn(args.mvn)
    selected = args.case or list(CASES)
    tmp_base = Path(args.tmp_dir).resolve() if args.tmp_dir else None
    if tmp_base:
        tmp_base.mkdir(parents=True, exist_ok=True)
    print(f"[mutation] repo={repo_root}")
    print(f"[mutation] mvn={mvn}")
    print(f"[mutation] cases={selected}")
    results = []
    for case_id in selected:
        meta = CASES[case_id]
        print(f"[mutation] --- {case_id}: {meta['desc']} -> 期望 {meta['test']} 红")
        status, code, out = run_case(case_id, repo_root, mvn, tmp_base)
        tail = "\n".join(out.strip().splitlines()[-8:]) if out.strip() else ""
        print(f"[mutation] {case_id}: {status} (exit={code})")
        if status != "RED" and tail:
            print(tail)
        results.append((case_id, status, code, meta["test"]))
    failed = [r for r in results if r[1] != "RED"]
    print("[mutation] ===== summary =====")
    for case_id, status, code, test in results:
        print(f"  {case_id}: {status} (exit={code}, test={test})")
    if failed:
        print(f"[mutation] FAILED: {len(failed)} case(s) 未按预期变红：{[r[0] for r in failed]}", file=sys.stderr)
        return 1
    print(f"[mutation] OK: 全部 {len(results)} 个 case 均按预期变红")
    return 0


if __name__ == "__main__":
    sys.exit(main())
