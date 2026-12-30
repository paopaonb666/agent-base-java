#!/usr/bin/env python3
"""W6 T3 独立 Oracle e2e（Python 独立抓流器 + 直读 MySQL run_events）。

- off 档（RUN_LIVE_STREAM=off）：断线重连跨两个 app 实例（off-a/off-b），
  after_seq 续传，合并结果与 `SELECT event_type,event_json FROM run_events`
  逐条比对（含 id/顺序/JSON 语义），并验证 after_seq 优先于 Last-Event-ID；
- live 档（RUN_LIVE_STREAM=redis-stream）：从 live app 抓 SSE 实时流，按契约
  合并连续 delta 段后与非 run 提交事件严格有序比对（delta 段拼接文本 +
  tool_call 相对序一致）；
- 用例含多段 delta + tool_call 交错（mock LLM 先文本 → MCP slow_sleep 工具 →
  再文本）。
"""
from __future__ import annotations

import argparse
import json
import os
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request

TERMINAL = {"succeeded", "failed", "cancelled", "resumed"}


def request(method, url, body=None, user="carol", timeout=15.0):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    req.add_header("X-User-Id", user)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            ctype = resp.headers.get("Content-Type", "")
            parsed = json.loads(raw) if raw and "json" in ctype else {}
            return resp.status, parsed
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            parsed = json.loads(raw) if raw else {}
        except Exception:
            parsed = {}
        return e.code, parsed


def wait_health(base, timeout=90.0):
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        try:
            code, body = request("GET", base + "/health", timeout=3)
            if code == 200:
                return
            last = f"{code} {body}"
        except Exception as exc:
            last = str(exc)
        time.sleep(0.5)
    raise SystemExit(f"[t3-oracle] /health 未就绪（{base}）：{last}")


def wait_status(base, run_id, wanted, timeout=45.0):
    deadline = time.time() + timeout
    last = {}
    while time.time() < deadline:
        code, body = request("GET", f"{base}/v1/runs/{run_id}")
        if code == 200:
            last = body
            if body.get("status") in wanted:
                return body
        time.sleep(0.2)
    raise SystemExit(f"[t3-oracle] 等待状态 {wanted} 超时：{last}")


def mcp_env(count_file):
    script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "mock_mcp_slow.py")
    servers = {
        "slow": {
            "transport": "stdio",
            "command": sys.executable,
            "args": [script, count_file],
            "timeout_seconds": 30,
        }
    }
    return {
        "MCP_ENABLED": "true",
        "MCP_SERVERS_JSON": json.dumps(servers, separators=(",", ":")),
        "TOOL_TIMEOUT_SECONDS": "25",
    }


def start_worker(jar, log_path, count_file):
    env = os.environ.copy()
    env.update({
        "RUN_EXECUTION_MODE": "queue",
        "RUN_LEASE_SECONDS": "30",
        "RUN_WORKER_MAINTENANCE_ENABLED": "false",
        "RUN_WORKER_RELAY_ENABLED": "false",
        "RUN_DRAIN_TIMEOUT_SECONDS": "2",
        "RUN_WORKER_CONCURRENCY": "2",
        "LLM_MODEL": "toolfast",
        **mcp_env(count_file),
    })
    cmd = [
        os.environ.get("JAVA_BIN", "java"),
        "-Dloader.main=io.github.paopaonb666.agentbase.entrypoints.worker.RunWorkerMain",
        "-cp", jar,
        "org.springframework.boot.loader.launch.PropertiesLauncher",
    ]
    log = open(log_path, "wb")
    proc = subprocess.Popen(cmd, env=env, stdout=log, stderr=subprocess.STDOUT)
    return proc, log


def wait_log(path, needle, timeout=60.0):
    deadline = time.time() + timeout
    text = ""
    while time.time() < deadline:
        if os.path.isfile(path):
            with open(path, "rb") as fh:
                text = fh.read().decode("utf-8", "replace")
            if needle in text:
                return
        time.sleep(0.25)
    raise SystemExit(f"[t3-oracle] 日志 {path} 未出现 {needle!r}：\n{text[-4000:]}")


def stop_worker(proc, log, timeout=15.0):
    if proc.poll() is None:
        try:
            proc.send_signal(signal.SIGTERM)
        except ProcessLookupError:
            pass
    try:
        proc.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait(timeout=5)
    log.close()


def collect_sse(base, run_id, user="carol", after_seq=None, last_event_id=None,
                limit=None, timeout=45.0):
    url = f"{base}/v1/runs/{run_id}/events"
    if after_seq is not None:
        url += f"?after_seq={after_seq}"
    req = urllib.request.Request(url)
    req.add_header("Accept", "text/event-stream")
    req.add_header("X-User-Id", user)
    if last_event_id is not None:
        req.add_header("Last-Event-ID", str(last_event_id))
    frames = []
    finished = False
    deadline = time.time() + timeout
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        event, eid, data_lines = None, None, []
        while time.time() < deadline:
            line = resp.readline()
            if not line:
                break
            text = line.decode("utf-8", "replace").rstrip("\r\n")
            if text == "":
                if data_lines:
                    frames.append((event or "message", eid, "\n".join(data_lines)))
                    if event in ("done", "error"):
                        finished = True
                        break
                    if limit is not None and len(frames) >= limit:
                        break
                event, eid, data_lines = None, None, []
                continue
            if text.startswith("event:"):
                event = text[len("event:"):].strip()
            elif text.startswith("id:"):
                eid = text[len("id:"):].strip()
            elif text.startswith("data:"):
                data_lines.append(text[len("data:"):].lstrip(" "))
    return frames, finished


def mysql_oracle(run_id):
    try:
        import pymysql  # type: ignore
    except ImportError as exc:
        raise SystemExit("[t3-oracle] 需要 pymysql（CI e2e 已安装；本地可 pip install pymysql）") from exc
    conn = pymysql.connect(
        host=os.environ.get("CHECKPOINTER_MYSQL_HOST", "127.0.0.1"),
        port=int(os.environ.get("CHECKPOINTER_MYSQL_PORT", "3306")),
        user=os.environ.get("CHECKPOINTER_MYSQL_USER", "root"),
        password=os.environ.get("CHECKPOINTER_MYSQL_PASSWORD", "agent_test_pw"),
        database=os.environ.get("CHECKPOINTER_MYSQL_DATABASE", "agent_base_test"),
        charset="utf8mb4",
        cursorclass=pymysql.cursors.DictCursor,
    )
    try:
        with conn.cursor() as cur:
            cur.execute(
                "SELECT seq, event_type, event_json FROM run_events"
                " WHERE run_id = %s ORDER BY seq", (run_id,))
            rows = cur.fetchall()
        return [(int(r["seq"]), r["event_type"], json.loads(r["event_json"])) for r in rows]
    finally:
        conn.close()


def create_run(base):
    thread_id = f"e2e-t3-{int(time.time() * 1000)}"
    code, created = request("POST", base + "/v1/runs", {
        "module": "chat", "thread_id": thread_id, "message": "T3 oracle multi-delta tool"})
    if code != 202:
        raise SystemExit(f"[t3-oracle] 创建 run 失败：{code} {created}")
    return created["run_id"]


def normalize(events):
    out = []
    for event, data in events:
        if event == "delta":
            content = data.get("content", "")
            if out and out[-1][0] == "delta":
                out[-1] = ("delta", {"type": "delta", "content": out[-1][1]["content"] + content})
            else:
                out.append(("delta", {"type": "delta", "content": content}))
        else:
            out.append((event, data))
    return out


def assert_tool_order(events):
    types = [e[0] for e in events]
    if "tool_call" not in types or "delta" not in types:
        raise SystemExit(f"[t3-oracle] 事件缺少 delta/tool_call：{types}")
    first_delta = types.index("delta")
    tool_indices = [i for i, t in enumerate(types) if t == "tool_call"]
    last_delta = len(types) - 1 - types[::-1].index("delta")
    if not (first_delta < tool_indices[0] and tool_indices[-1] < last_delta):
        raise SystemExit(f"[t3-oracle] delta 与 tool_call 相对序不符：{types}")


def run_off_tier(off_a, off_b, user="carol"):
    run_id = create_run(off_a)
    wait_status(off_a, run_id, TERMINAL)
    merged = []
    after_seq = 0
    finished = False
    for i in range(30):
        base = off_a if i % 2 == 0 else off_b
        limit = (i % 2) + 1
        frames, finished = collect_sse(base, run_id, user, after_seq=after_seq, limit=limit)
        merged.extend(frames)
        if frames:
            if frames[-1][1] is None:
                raise SystemExit(f"[t3-oracle] off 档帧缺少 id：{frames[-1]}")
            after_seq = int(frames[-1][1])
        if finished:
            break
    if not finished:
        frames, finished = collect_sse(off_a, run_id, user, after_seq=after_seq)
        merged.extend(frames)
    if not finished:
        raise SystemExit("[t3-oracle] off 档重连后仍未收到终态")
    oracle = mysql_oracle(run_id)
    oracle_ids = [str(seq) for seq, _, _ in oracle]
    oracle_types = [etype for _, etype, _ in oracle]
    oracle_data = [data for _, _, data in oracle]
    merged_ids = [eid for _, eid, _ in merged]
    merged_types = [name for name, _, _ in merged]
    merged_data = [json.loads(data) for _, _, data in merged]
    if merged_ids != oracle_ids:
        raise SystemExit(f"[t3-oracle] off id 序列与 Oracle 不一致：merged={merged_ids} oracle={oracle_ids}")
    if merged_types != oracle_types:
        raise SystemExit(f"[t3-oracle] off 事件类型与 Oracle 不一致：merged={merged_types} oracle={oracle_types}")
    if merged_data != oracle_data:
        raise SystemExit(f"[t3-oracle] off 事件 JSON 与 Oracle 不一致：merged={merged_data} oracle={oracle_data}")
    if merged_types.count("done") != 1:
        raise SystemExit(f"[t3-oracle] off done 应恰一次：{merged_types}")
    assert_tool_order([(t, d) for t, d in zip(merged_types, merged_data)])

    # after_seq 优先于 Last-Event-ID：after_seq=1 应首先返回 seq=2（不是 6）。
    conflict_frames, _ = collect_sse(off_a, run_id, user, after_seq=1, last_event_id="5", limit=1)
    if not conflict_frames or conflict_frames[0][1] != "2":
        raise SystemExit(f"[t3-oracle] after_seq 未优先于 Last-Event-ID：{conflict_frames}")
    print(f"[t3-oracle] off OK run={run_id} frames={len(merged)} reconnects={max(0, len(merged) - 1)}",
          flush=True)


def run_live_tier(live, user="carol"):
    run_id = create_run(live)
    wait_status(live, run_id, TERMINAL)
    frames, finished = collect_sse(live, run_id, user, after_seq=0, timeout=45.0)
    if not finished:
        raise SystemExit("[t3-oracle] live 档未收到终态")
    if any(eid is not None for _, eid, _ in frames):
        raise SystemExit(f"[t3-oracle] live 帧不应带 id：{frames}")
    live_events = [(name, json.loads(data)) for name, _, data in frames]
    oracle = mysql_oracle(run_id)
    oracle_events = [(etype, data) for _, etype, data in oracle if etype != "run"]
    live_norm = normalize(live_events)
    oracle_norm = normalize(oracle_events)
    if live_norm != oracle_norm:
        raise SystemExit(
            f"[t3-oracle] live 归一事件与 Oracle 不一致：\n live={live_norm}\n oracle={oracle_norm}")
    assert_tool_order(live_events)
    if [e[0] for e in live_events].count("done") != 1:
        raise SystemExit(f"[t3-oracle] live done 应恰一次：{live_events}")
    print(f"[t3-oracle] live OK run={run_id} frames={len(frames)}", flush=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--base-url-off-a", required=True)
    ap.add_argument("--base-url-off-b", required=True)
    ap.add_argument("--base-url-live", required=True)
    ap.add_argument("--worker-jar", required=True)
    args = ap.parse_args()
    off_a = args.base_url_off_a.rstrip("/")
    off_b = args.base_url_off_b.rstrip("/")
    live = args.base_url_live.rstrip("/")
    for base in (off_a, off_b, live):
        wait_health(base)
    log_dir = os.environ.get("E2E_LOG_DIR", ".")
    count_file = os.path.join(log_dir, "t3-oracle-tool-count.jsonl")
    if os.path.exists(count_file):
        os.remove(count_file)
    log_path = os.path.join(log_dir, "t3-oracle-worker.log")
    worker, log = start_worker(args.worker_jar, log_path, count_file)
    try:
        wait_log(log_path, "run-consumer: 已启动")
        run_off_tier(off_a, off_b)
        run_live_tier(live)
    except SystemExit:
        if os.path.isfile(log_path):
            print(f"----- {log_path} tail -----", flush=True)
            with open(log_path, "rb") as fh:
                print(fh.read()[-4000:].decode("utf-8", "replace"), flush=True)
        raise
    finally:
        stop_worker(worker, log)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
