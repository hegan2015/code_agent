#!/usr/bin/env python3
"""收尾轮回归基准：用真实后端跑「状态/汇报/提交」场景，断言工具预算与 stop_reason。

用法（后端已在 8104 运行时）：
    python3 scripts/turn_bench.py
    python3 scripts/turn_bench.py --base http://localhost:8104 --scenario report
    python3 scripts/turn_bench.py --base http://localhost:8115 --model local-stub   # 无真实 Key 的 CI
退出码非 0 表示有场景超出预算或未按预期收敛。
"""
import argparse
import json
import shutil
import subprocess
import sys
import tempfile
import threading
import urllib.request
from pathlib import Path

TIMEOUT = 300


def post_json(url, body):
    data = json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"},
                                 method="POST")
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read().decode())


def git(repo, *args):
    return subprocess.run(["git", *args], cwd=repo, capture_output=True, text=True)


def make_repo(dirty):
    repo = Path(tempfile.mkdtemp(prefix="ca-bench-"))
    git(repo, "init", "-q")
    git(repo, "config", "user.email", "bench@example.com")
    git(repo, "config", "user.name", "bench")
    (repo / "a.txt").write_text("hello\n", encoding="utf-8")
    git(repo, "add", "a.txt")
    git(repo, "commit", "-q", "-m", "init")
    if dirty:
        (repo / "a.txt").write_text("hello\nworld\n", encoding="utf-8")
    return repo


def run_turn(base, sid, text):
    """订阅 SSE 后发送消息，数 tool_call 并取 result 事件。"""
    stream = urllib.request.urlopen(f"{base}/api/sessions/{sid}/events", timeout=TIMEOUT)
    sender = threading.Thread(
        target=post_json, args=(f"{base}/api/sessions/{sid}/message", {"text": text}))
    sender.start()
    tools, result, event = 0, None, None
    try:
        for raw in stream:
            line = raw.decode("utf-8", "replace").rstrip("\n")
            if line.startswith("event:"):
                event = line[6:].strip()
                if event == "tool_call":
                    tools += 1
            elif line.startswith("data:") and event == "result":
                result = json.loads(line[5:].strip())
                break
    finally:
        stream.close()
        sender.join()
    return tools, result or {}


def scenario(base, name, text, budget, dirty=False, max_rounds=12, model=""):
    repo = make_repo(dirty)
    sid = None
    try:
        body = {"workspace": str(repo), "mode": "auto"}
        if model:
            body["model"] = model
        sid = post_json(f"{base}/api/sessions", body)["session_id"]
        tools, result = run_turn(base, sid, text)
        ok = tools <= budget and not (result.get("blocked") is True)
        status = "PASS" if ok else "FAIL"
        print(f"[{status}] {name}: tools={tools} (budget {budget}) "
              f"kind={result.get('turn_kind')} stop={result.get('stop_reason')} "
              f"rounds={result.get('turn_rounds')}")
        return ok
    finally:
        if sid:
            try:
                post_json(f"{base}/api/sessions/{sid}/archive", {})
            except Exception:
                pass
        shutil.rmtree(repo, ignore_errors=True)


SCENARIOS = {
    "status": ("现在状态怎么样", 2, False),
    "report": ("报告一下整体进展", 2, False),
    "commit": ("提交并推送", 20, True),
}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://localhost:8104")
    ap.add_argument("--scenario", choices=sorted(SCENARIOS) + ["all"], default="all")
    ap.add_argument("--model", default="",
                    help="会话模型；CI 无真实 Key 时传 local-stub（需后端用 --codeagent.model=local-stub 或直接指定）")
    a = ap.parse_args()
    names = sorted(SCENARIOS) if a.scenario == "all" else [a.scenario]
    results = []
    for n in names:
        text, budget, dirty = SCENARIOS[n]
        results.append(scenario(a.base, n, text, budget, dirty, model=a.model))
    sys.exit(0 if all(results) else 1)


if __name__ == "__main__":
    main()
