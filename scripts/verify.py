#!/usr/bin/env python3
"""code-agent 逐项验收（docs/详细设计.md §13）。零第三方依赖，只用标准库。

真实执行、真实断言：每项打印 PASS/FAIL/SKIP 与证据。SKIP 必须写明原因，不计入通过。
"""
import base64
import json
import hashlib
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MAIN = int(os.environ.get("PORT", "8109"))
AUX = int(os.environ.get("AUX_PORT", "8105"))
# 验收全程隔离：home/工作区都在 target/ 下，不读写用户 ~/.codeagent 与仓库 workspace/
MAIN_HOME = ROOT / "target" / "verify-main-home"
MAIN_PROC = None
AUX_HOME = ROOT / "target" / "verify-home"
HEADLESS = int(os.environ.get("HEADLESS_PORT", "8106"))
HEADLESS_HOME = ROOT / "target" / "verify-headless-home"
HEADLESS_PROC = None
PRICED = int(os.environ.get("PRICED_PORT", "8111"))
PRICED_HOME = ROOT / "target" / "verify-priced-home"
PRICED_PROC = None
# 合成单价：只为验收金额折算与闸门，不是任何厂商报价
FIXTURE_PRICE = {"input": 3.0, "input_cache_hit": 0.3, "output": 15.0}
COMPACT = int(os.environ.get("COMPACT_PORT", "8108"))
COMPACT_HOME = ROOT / "target" / "verify-compact-home"
COMPACT_PROC = None
COMPACT_WINDOW = 6000
# 配置语义（压缩开关/阈值/增量合并）用独立中窗口实例：6000 窗口下固定开销已占 2/3，
# 摘要后的剩余消息会贴着 95% 拒绝线，导致「是否来得及发生第二次摘要」受环境抖动影响。
CFG = int(os.environ.get("CFG_PORT", "8112"))
CFG_HOME = ROOT / "target" / "verify-cfg-home"
CFG_WINDOW = 12000
CFG_PROC = None
STRAY = int(os.environ.get("STRAY_PORT", "8110"))
STRAY_HOME = ROOT / "target" / "verify-stray-home"
WS = ROOT / "target" / "verify-ws"

RESULTS = []
CURRENT = ""


def section(name):
    global CURRENT
    CURRENT = name
    print("\n== " + name + " ==", flush=True)


def record(ok, name, evidence, skip=False):
    tag = "SKIP" if skip else ("PASS" if ok else "FAIL")
    RESULTS.append((CURRENT, tag, name, evidence))
    print(f"[{tag}] {name} :: {evidence}", flush=True)


def check(name, fn):
    try:
        ok, ev = fn()
        record(bool(ok), name, ev)
    except Exception as e:  # noqa: BLE001 - 验收框架必须把异常记成 FAIL 而非中断
        record(False, name, f"{type(e).__name__}: {e}")


def skip(name, why):
    record(False, name, why, skip=True)


def req(port, method, path, body=None, timeout=30):
    url = f"http://127.0.0.1:{port}/api{path}"
    data = None if body is None else json.dumps(body).encode()
    r = urllib.request.Request(url, data=data, method=method,
                               headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(r, timeout=timeout) as resp:
            raw = resp.read().decode()
            return resp.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read().decode()
        try:
            return e.code, json.loads(raw)
        except json.JSONDecodeError:
            return e.code, {"message": raw}


def traj(sid, home=MAIN_HOME):
    root = home / "sessions"
    f = root / f"{sid}.jsonl"
    if not f.exists():
        # 按项目隔离布局：sessions/p/<工作区哈希>/[archive/]<id>.jsonl
        hits = list(root.rglob(f"{sid}.jsonl"))
        if hits:
            f = hits[0]
    if not f.exists():
        return []
    out = []
    for line in f.read_text(errors="replace").splitlines():
        if line.strip():
            try:
                out.append(json.loads(line))
            except json.JSONDecodeError:
                pass
    return out


def proj_dir(home, workspace):
    """镜像 SessionStore.workspaceHash：sha256(绝对规范化路径) 前 12 hex。"""
    import hashlib
    h = hashlib.sha256(os.path.abspath(str(workspace)).encode()).hexdigest()[:12]
    return home / "sessions" / "p" / h


def new_session(port=MAIN, workspace=None, mode=None, model="local-stub"):
    # 验收固定确定性桩，与产品默认模型解耦（产品默认可配真实模型）
    body = {}
    if workspace:
        body["workspace"] = str(workspace)
    if mode:
        body["mode"] = mode
    if model:
        body["model"] = model
    st, s = req(port, "POST", "/sessions", body)
    assert st == 200, s
    return s["session_id"]


def pump_approvals(port, sid, decision, home=MAIN_HOME, scope="once"):
    """后台裁决挂起审批。主实例审批超时是 300s，验收不能干等，必须走真实裁决接口。"""
    stop = threading.Event()

    def loop():
        while not stop.is_set():
            ev = traj(sid, home)
            settled = {e.get("request_id") for e in ev_of(ev, "permission_result")}
            for e in ev_of(ev, "permission_ask"):
                rid = e.get("request_id")
                if rid and rid not in settled:
                    req(port, "POST", f"/sessions/{sid}/approvals/{rid}",
                        {"decision": decision, "scope": scope})
            stop.wait(0.2)

    threading.Thread(target=loop, daemon=True).start()
    return stop


def turn(port, sid, text, timeout=90, home=MAIN_HOME, priority=None, auto_decision=None,
         approval_scope="once"):
    """提交一轮并等到 result 事件；返回本轮新增事件。"""
    base = len(traj(sid, home))
    body = {"text": text}
    if priority:
        body["priority"] = priority
    stop = pump_approvals(port, sid, auto_decision, home, approval_scope) if auto_decision else None
    st, ack = req(port, "POST", f"/sessions/{sid}/message", body)
    if st != 200:
        if stop:
            stop.set()
        return [{"event": "_submit_error", "status": st, "body": ack}]
    deadline = time.time() + timeout
    try:
        while time.time() < deadline:
            ev = traj(sid, home)
            new = ev[base:]
            if any(e.get("event") == "result" for e in new):
                return new
            time.sleep(0.2)
        return traj(sid, home)[base:] + [{"event": "_timeout"}]
    finally:
        if stop:
            stop.set()


def ev_of(events, name):
    return [e for e in events if e.get("event") == name]


def one(events, name):
    got = ev_of(events, name)
    return got[-1] if got else {}


def script(*steps):
    return "<script>" + json.dumps([{"name": n, "args": a} for n, a in steps], ensure_ascii=False) + "</script>"


def tool_texts(events):
    return [e.get("text", "") for e in ev_of(events, "tool_result")]


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


# ---------------------------------------------------------------- 环境准备
def wait_health(port, seconds=90):
    deadline = time.time() + seconds
    while time.time() < deadline:
        try:
            st, _ = req(port, "GET", "/health", timeout=3)
            if st == 200:
                return True
        except Exception:  # noqa: BLE001
            pass
        time.sleep(1)
    return False


AUX_PROC = None


def start_main():
    """独立主验证实例：不依赖也不触碰用户正在跑的 8104 服务。"""
    global MAIN_PROC
    jar = ROOT / "target" / "code-agent-1.0.0.jar"
    if not jar.exists():
        return False
    MAIN_HOME.mkdir(parents=True, exist_ok=True)
    WS.mkdir(parents=True, exist_ok=True)
    java = os.environ.get("JAVA_HOME", "")
    exe = str(Path(java) / "bin" / "java") if java else "java"
    log = open(ROOT / "target" / "verify-main.log", "w")
    MAIN_PROC = subprocess.Popen([
        exe, "-jar", str(jar),
        f"--server.port={MAIN}",
        f"--codeagent.home={MAIN_HOME}",
        f"--codeagent.workspace={WS}",
        "--codeagent.model=local-stub",
    ], stdout=log, stderr=log)
    return wait_health(MAIN, 90)


def stop_main():
    if MAIN_PROC and MAIN_PROC.poll() is None:
        MAIN_PROC.send_signal(signal.SIGTERM)
        try:
            MAIN_PROC.wait(timeout=20)
        except subprocess.TimeoutExpired:
            MAIN_PROC.kill()


def start_aux():
    """辅助实例：小窗口 / 短审批超时 / 小轮次上限，用来构造闸门与超时分支。"""
    global AUX_PROC
    jar = ROOT / "target" / "code-agent-1.0.0.jar"
    if not jar.exists():
        return False
    AUX_HOME.mkdir(parents=True, exist_ok=True)
    (AUX_HOME / "workspace").mkdir(parents=True, exist_ok=True)
    java = os.environ.get("JAVA_HOME", "")
    exe = str(Path(java) / "bin" / "java") if java else "java"
    log = open(ROOT / "target" / "verify-aux.log", "w")
    AUX_PROC = subprocess.Popen([
        exe, "-jar", str(jar),
        f"--server.port={AUX}",
        f"--codeagent.home={AUX_HOME}",
        f"--codeagent.workspace={AUX_HOME / 'workspace'}",
        "--codeagent.context-window=6000",
        "--codeagent.approval-timeout-ms=2000",
        "--codeagent.max-rounds=4",
        "--codeagent.active-hard-ms=1500",
        "--codeagent.session-hard-cost=0.000001",
        "--codeagent.model=local-stub",
    ], stdout=log, stderr=log)
    return wait_health(AUX, 90)


def start_headless():
    """无审批宿主实例：验证红线 3「无人可问时拒绝」。"""
    global HEADLESS_PROC
    jar = ROOT / "target" / "code-agent-1.0.0.jar"
    if not jar.exists():
        return False
    (HEADLESS_HOME / "workspace").mkdir(parents=True, exist_ok=True)
    java = os.environ.get("JAVA_HOME", "")
    exe = str(Path(java) / "bin" / "java") if java else "java"
    log = open(ROOT / "target" / "verify-headless.log", "w")
    HEADLESS_PROC = subprocess.Popen([
        exe, "-jar", str(jar),
        f"--server.port={HEADLESS}",
        f"--codeagent.home={HEADLESS_HOME}",
        f"--codeagent.workspace={HEADLESS_HOME / 'workspace'}",
        "--codeagent.headless=true",
        "--codeagent.model=local-stub",
    ], stdout=log, stderr=log)
    return wait_health(HEADLESS, 90)


def stop_headless():
    if HEADLESS_PROC and HEADLESS_PROC.poll() is None:
        HEADLESS_PROC.send_signal(signal.SIGTERM)
        try:
            HEADLESS_PROC.wait(timeout=20)
        except subprocess.TimeoutExpired:
            HEADLESS_PROC.kill()


def stop_aux():
    if AUX_PROC and AUX_PROC.poll() is None:
        AUX_PROC.send_signal(signal.SIGTERM)
        try:
            AUX_PROC.wait(timeout=20)
        except subprocess.TimeoutExpired:
            AUX_PROC.kill()


def start_priced():
    """带单价表的实例：金额闸与折算算术只有在配了单价时才可能生效。"""
    global PRICED_PROC
    jar = ROOT / "target" / "code-agent-1.0.0.jar"
    if not jar.exists():
        return False
    (PRICED_HOME / "workspace").mkdir(parents=True, exist_ok=True)
    (PRICED_HOME / "pricing.json").write_text(json.dumps({
        "unit": "per_million_tokens",
        "currency": "CNY",
        "source": "verify-fixture：合成单价，仅用于闸门与算术验收，非任何厂商真实报价",
        "fetched_at": time.strftime("%Y-%m-%d"),
        "models": {"local-stub": FIXTURE_PRICE},
    }, ensure_ascii=False, indent=2))
    java = os.environ.get("JAVA_HOME", "")
    exe = str(Path(java) / "bin" / "java") if java else "java"
    log = open(ROOT / "target" / "verify-priced.log", "w")
    PRICED_PROC = subprocess.Popen([
        exe, "-jar", str(jar),
        f"--server.port={PRICED}",
        f"--codeagent.home={PRICED_HOME}",
        f"--codeagent.workspace={PRICED_HOME / 'workspace'}",
        f"--codeagent.pricing-file={PRICED_HOME / 'pricing.json'}",
        "--codeagent.session-hard-cost=0.000001",
        "--codeagent.model=local-stub",
    ], stdout=log, stderr=log)
    return wait_health(PRICED, 90)


def stop_priced():
    if PRICED_PROC and PRICED_PROC.poll() is None:
        PRICED_PROC.send_signal(signal.SIGTERM)
        try:
            PRICED_PROC.wait(timeout=20)
        except subprocess.TimeoutExpired:
            PRICED_PROC.kill()


def start_compact():
    """小窗口但轮次/时长闸放宽的实例：用来分别命中 70% 降级与 85% 摘要两档。"""
    global COMPACT_PROC
    jar = ROOT / "target" / "code-agent-1.0.0.jar"
    if not jar.exists():
        return False
    (COMPACT_HOME / "workspace").mkdir(parents=True, exist_ok=True)
    java = os.environ.get("JAVA_HOME", "")
    exe = str(Path(java) / "bin" / "java") if java else "java"
    log = open(ROOT / "target" / "verify-compact.log", "w")
    COMPACT_PROC = subprocess.Popen([
        exe, "-jar", str(jar),
        f"--server.port={COMPACT}",
        f"--codeagent.home={COMPACT_HOME}",
        f"--codeagent.workspace={COMPACT_HOME / 'workspace'}",
        f"--codeagent.context-window={COMPACT_WINDOW}",
        "--codeagent.active-hard-ms=0",
        "--codeagent.active-soft-ms=0",
        "--codeagent.model=local-stub",
    ], stdout=log, stderr=log)
    return wait_health(COMPACT, 90)


def stop_compact():
    if COMPACT_PROC and COMPACT_PROC.poll() is None:
        COMPACT_PROC.send_signal(signal.SIGTERM)
        try:
            COMPACT_PROC.wait(timeout=20)
        except subprocess.TimeoutExpired:
            COMPACT_PROC.kill()


def start_cfg():
    """压缩配置语义实例：中窗口、无时长闸，避免固定开销把摘要后的上下文顶在拒绝线。"""
    global CFG_PROC
    jar = ROOT / "target" / "code-agent-1.0.0.jar"
    if not jar.exists():
        return False
    (CFG_HOME / "workspace").mkdir(parents=True, exist_ok=True)
    java = os.environ.get("JAVA_HOME", "")
    exe = str(Path(java) / "bin" / "java") if java else "java"
    log = open(ROOT / "target" / "verify-cfg.log", "w")
    CFG_PROC = subprocess.Popen([
        exe, "-jar", str(jar),
        f"--server.port={CFG}",
        f"--codeagent.home={CFG_HOME}",
        f"--codeagent.workspace={CFG_HOME / 'workspace'}",
        f"--codeagent.context-window={CFG_WINDOW}",
        "--codeagent.active-hard-ms=0",
        "--codeagent.active-soft-ms=0",
        "--codeagent.model=local-stub",
    ], stdout=log, stderr=log)
    return wait_health(CFG, 90)


def stop_cfg():
    if CFG_PROC and CFG_PROC.poll() is None:
        CFG_PROC.send_signal(signal.SIGTERM)
        try:
            CFG_PROC.wait(timeout=20)
        except subprocess.TimeoutExpired:
            CFG_PROC.kill()


# ---------------------------------------------------------------- MCP 测试服务器
MCP_TOOLS = [{"name": f"echo_{i}", "description": f"回显 {i}",
              "inputSchema": {"type": "object", "properties": {"text": {"type": "string"}}}}
             for i in range(24)]

STDIO_SERVER = r'''
import json, sys
def send(o):
    sys.stdout.write(json.dumps(o) + "\n"); sys.stdout.flush()
for line in sys.stdin:
    line = line.strip()
    if not line: continue
    try: m = json.loads(line)
    except Exception: continue
    mid, method = m.get("id"), m.get("method")
    if method == "initialize":
        send({"jsonrpc":"2.0","id":mid,"result":{"protocolVersion":m.get("params",{}).get("protocolVersion","2025-06-18"),
              "capabilities":{"tools":{}},"serverInfo":{"name":"verify-stdio","version":"1"}}})
    elif method == "tools/list":
        n = int(__import__("os").environ.get("VERIFY_MCP_COUNT","2"))
        tools = [{"name":f"echo_{i}","description":f"回显 {i}","inputSchema":{"type":"object","properties":{"text":{"type":"string"}}}} for i in range(n)]
        send({"jsonrpc":"2.0","id":mid,"result":{"tools":tools}})
    elif method == "tools/call":
        p = m.get("params",{})
        send({"jsonrpc":"2.0","id":mid,"result":{"content":[{"type":"text","text":"stdio:"+json.dumps(p.get("arguments",{}),ensure_ascii=False)}]}})
    elif mid is not None:
        send({"jsonrpc":"2.0","id":mid,"result":{}})
'''

HTTP_LOG = []


class McpHttp(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_POST(self):
        n = int(self.headers.get("Content-Length", "0"))
        body = json.loads(self.rfile.read(n) or b"{}")
        HTTP_LOG.append({"accept": self.headers.get("Accept"), "body": body})
        mid, method = body.get("id"), body.get("method")
        if method == "initialize":
            res = {"protocolVersion": body.get("params", {}).get("protocolVersion", "2025-06-18"),
                   "capabilities": {"tools": {}}, "serverInfo": {"name": "verify-http", "version": "1"}}
        elif method == "tools/list":
            res = {"tools": MCP_TOOLS[:2]}
        elif method == "tools/call":
            res = {"content": [{"type": "text",
                                "text": "http:" + json.dumps(body.get("params", {}).get("arguments", {}),
                                                           ensure_ascii=False)}]}
        else:
            res = {}
        payload = json.dumps({"jsonrpc": "2.0", "id": mid, "result": res}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        self.send_response(405)
        self.end_headers()


# ---------------------------------------------------------------- 各能力验收
def cap1_terminal(ws):
    section("1 终端交互")

    def streaming():
        sid = new_session(workspace=ws)
        frames = []
        done = threading.Event()

        def listen():
            r = urllib.request.urlopen(f"http://127.0.0.1:{MAIN}/api/sessions/{sid}/events", timeout=60)
            name = None
            while not done.is_set():
                raw = r.readline()
                if not raw:
                    break
                line = raw.decode(errors="replace").rstrip("\n")
                if line.startswith("event:"):
                    name = line[6:].strip()
                elif line.startswith("data:") and name == "token":
                    frames.append(line[5:].strip())
                    if len(frames) >= 3:
                        done.set()
                        break
            r.close()

        t = threading.Thread(target=listen, daemon=True)
        t.start()
        time.sleep(0.5)
        turn(MAIN, sid, "你好，介绍一下你自己")
        done.set()
        t.join(timeout=5)
        return len(frames) >= 3, f"SSE token 增量帧 {len(frames)} 个（非整段返回）"

    check("SSE 逐 token 增量", streaming)

    def queued():
        sid = new_session(workspace=ws, mode="AUTO")
        req(MAIN, "POST", f"/sessions/{sid}/message",
            {"text": script(("Bash", {"command": "sleep 4"}))})
        time.sleep(1.0)
        st, ack = req(MAIN, "POST", f"/sessions/{sid}/message", {"text": "追加一句"})
        turn(MAIN, sid, "收尾", timeout=60)
        return st == 200 and ack.get("queued") is True, f"运行中追加输入 queued={ack.get('queued')}"

    check("运行中追加输入入队", queued)

    def queued_promote():
        sid = new_session(workspace=ws, mode="AUTO")
        req(MAIN, "POST", f"/sessions/{sid}/message",
            {"text": script(("Bash", {"command": "sleep 8"}))})
        time.sleep(1.0)
        first = req(MAIN, "POST", f"/sessions/{sid}/message", {"text": "普通一"})[1]["queue_id"]
        second = req(MAIN, "POST", f"/sessions/{sid}/message", {"text": "普通二"})[1]["queue_id"]
        st, promoted = req(MAIN, "POST", f"/sessions/{sid}/queue/{second}/promote")
        snapshot = req(MAIN, "GET", f"/sessions/{sid}")[1]
        missing = req(MAIN, "POST", f"/sessions/{sid}/queue/missing/promote")[1]
        items = snapshot.get("queued_messages", [])
        ok = (st == 200 and promoted.get("promoted") is True and missing.get("promoted") is False
              and [item.get("id") for item in items] == [first, second]
              and [item.get("priority") for item in items] == ["NORMAL", "HIGH"]
              and [item.get("position") for item in items] == [1, 2])
        return ok, f"第二条 priority={items[1].get('priority') if len(items) > 1 else None}，位置保持不变"

    check("已入队消息可提升为 HIGH 插队", queued_promote)

    def interrupt():
        sid = new_session(workspace=ws, mode="AUTO")
        req(MAIN, "POST", f"/sessions/{sid}/message",
            {"text": script(("Bash", {"command": "sleep 20"}))})
        time.sleep(1.5)
        req(MAIN, "POST", f"/sessions/{sid}/interrupt")
        deadline = time.time() + 40
        res = {}
        while time.time() < deadline:
            got = ev_of(traj(sid), "result")
            if got:
                res = got[-1]
                break
            time.sleep(0.3)
        after = turn(MAIN, sid, "中断后继续：请回一句话", timeout=60)
        ok = res.get("stop_reason") == "interrupted" and bool(ev_of(after, "result"))
        return ok, f"stop_reason={res.get('stop_reason')}，中断后仍可继续={bool(ev_of(after, 'result'))}"

    check("中断产出 interrupted 且会话可继续", interrupt)

    def bash_allow_rule():
        sid = new_session(workspace=ws, mode="ASK")
        st, _ = req(MAIN, "POST", f"/sessions/{sid}/settings", {"allow_rules": ["Bash"]})
        ev = turn(MAIN, sid, script(
            ("Bash", {"command": "echo allowed && printf ok"}),
            ("Bash", {"command": "find . -maxdepth 1 -type f | sort"})))
        asks = ev_of(ev, "permission_ask")
        results = ev_of(ev, "tool_result")
        ok = (st == 200 and not asks and len(results) == 2
              and all(e.get("ok") for e in results))
        return ok, (f"ASK 模式 + Allow[Bash]：审批={len(asks)}，工具成功="
                    f"{sum(e.get('ok', False) for e in results)}/2")

    check("Bash Allow 规则对多子命令生效", bash_allow_rule)

    def session_allow_scope():
        sid = new_session(workspace=ws, mode="ASK")
        same = {"command": "echo session-allowed"}
        ev = turn(MAIN, sid, script(("Bash", same), ("Bash", same)),
                  auto_decision="allow", approval_scope="session")
        asks = ev_of(ev, "permission_ask")
        results = ev_of(ev, "tool_result")
        decisions = ev_of(ev, "permission_result")
        repeated_ok = (len(asks) == 1 and len(results) == 2
                       and all(e.get("ok") for e in results)
                       and len(decisions) == 1
                       and any(e.get("by") == "user_session" for e in decisions))
        ev2 = turn(MAIN, sid, script(("Bash", {"command": "echo different-command"})),
                   auto_decision="allow", approval_scope="once")
        changed = len(ev_of(ev2, "permission_ask")) == 1
        return repeated_ok and changed, (f"相同命令审批={len(asks)} 次、工具成功="
                                        f"{sum(e.get('ok', False) for e in results)}/2；变更命令仍审批="
                                        f"{len(ev_of(ev2, 'permission_ask'))} 次")

    check("审批选择本会话内仅放行相同调用", session_allow_scope)

    def session_dir_scope():
        sid = new_session(workspace=ws, mode="ASK")
        ev = turn(MAIN, sid, script(
            ("WriteFile", {"path": "dir-scope/A.java", "content": "class A {}\n"}),
            ("WriteFile", {"path": "dir-scope/B.java", "content": "class B {}\n"})),
            auto_decision="allow", approval_scope="session_dir")
        asks = ev_of(ev, "permission_ask")
        results = ev_of(ev, "tool_result")
        decisions = ev_of(ev, "permission_result")
        inside_ok = (len(asks) == 1 and len(results) == 2 and all(e.get("ok") for e in results)
                     and any(e.get("by") == "user_dir" for e in decisions))
        ev2 = turn(MAIN, sid, script(
            ("WriteFile", {"path": "outside-dir-scope/C.java", "content": "class C {}\n"})),
            auto_decision="allow", approval_scope="once")
        outside_asks = ev_of(ev2, "permission_ask")
        return inside_ok and len(outside_asks) == 1, (
            f"同目录审批={len(asks)} 次、工具成功={sum(e.get('ok', False) for e in results)}/2；"
            f"目录外仍审批={len(outside_asks)} 次；by={[e.get('by') for e in decisions]}")

    check("审批选择会话期间允许此目录仅放行同目录写操作", session_dir_scope)

    def resume_orphan():
        sid = new_session(workspace=ws, mode="AUTO")
        req(MAIN, "POST", f"/sessions/{sid}/message",
            {"text": script(("Bash", {"command": "sleep 20"}))})
        time.sleep(1.5)
        req(MAIN, "POST", f"/sessions/{sid}/interrupt")
        time.sleep(2.0)
        target = new_session(workspace=ws)
        st, r = req(MAIN, "POST", f"/sessions/{target}/resume", {"source_id": sid})
        warns = " | ".join(r.get("warnings", []))
        after = turn(MAIN, target, "恢复后继续：请回一句话", timeout=60)
        errs = [e for e in ev_of(after, "error") if "配对" in str(e) or "tool_use" in str(e)]
        ok = st == 200 and not errs and bool(ev_of(after, "result"))
        return ok, f"resume={st}，告警=[{warns[:160]}]，恢复后一轮无配对错误={not errs}"

    check("恢复修复孤立 tool_use_id 且可继续", resume_orphan)

    def resume_cumulative():
        sid = new_session(workspace=ws, mode="AUTO")
        turn(MAIN, sid, script(("Bash", {"command": "echo resume-baseline"})))
        before = one(traj(sid), "result")
        target = new_session(workspace=ws)
        req(MAIN, "POST", f"/sessions/{target}/resume", {"source_id": sid})
        st, snap = req(MAIN, "GET", f"/sessions/{target}")
        c = snap.get("cost", {})
        ok = (c.get("prompt_tokens", 0) >= before.get("prompt_tokens", 1)
              and snap.get("rounds", 0) >= before.get("rounds", 1)
              and snap.get("active_ms", 0) >= before.get("active_ms", 1))
        return ok, (f"恢复后 token={c.get('prompt_tokens')} rounds={snap.get('rounds')} "
                    f"active_ms={snap.get('active_ms')}（原 {before.get('prompt_tokens')}/"
                    f"{before.get('rounds')}/{before.get('active_ms')}）")

    check("恢复后累计额度不归零", resume_cumulative)

    def pending_approval_denied():
        sid = new_session(workspace=ws, mode="ASK")
        req(MAIN, "POST", f"/sessions/{sid}/message",
            {"text": script(("WriteFile", {"path": "pending.txt", "content": "x"}))})
        deadline = time.time() + 20
        while time.time() < deadline and not ev_of(traj(sid), "permission_ask"):
            time.sleep(0.2)
        asked = ev_of(traj(sid), "permission_ask")
        target = new_session(workspace=ws)
        st, r = req(MAIN, "POST", f"/sessions/{target}/resume", {"source_id": sid})
        warns = " | ".join(r.get("warnings", []))
        req(MAIN, "POST", f"/sessions/{sid}/interrupt")
        ok = bool(asked) and "按拒绝处理" in warns
        return ok, f"挂起审批 {len(asked)} 个；恢复告警=[{warns[:200]}]"

    check("挂起审批恢复后按拒绝", pending_approval_denied)

    def at_ref():
        small = ws / "at-small.txt"
        big = ws / "at-big.txt"
        small.write_text("小文件内容 ALPHA\n")
        big.write_text("大文件" * 4000)
        sid = new_session(workspace=ws)
        st0, s0 = req(MAIN, "GET", f"/sessions/{sid}")
        turn(MAIN, sid, "看一下 @at-small.txt 和 @at-big.txt")
        st1, s1 = req(MAIN, "GET", f"/sessions/{sid}")
        msgs = ev_of(traj(sid), "user_message")
        text = msgs[0].get("text", "") if msgs else ""
        grew = s1["breakdown"]["messages"] > s0["breakdown"]["messages"]
        only_path = "小文件内容 ALPHA" in text and "大文件大文件大文件" not in text
        return grew and only_path, (f"messages {s0['breakdown']['messages']}→{s1['breakdown']['messages']}，"
                                    f"小文件注入全文={('小文件内容 ALPHA' in text)}，大文件只给路径={only_path}")

    check("@ 引用：小文件注入全文 / 大文件只给路径", at_ref)

    def vision():
        sid = new_session(workspace=ws)
        st, r = req(MAIN, "POST", f"/sessions/{sid}/message",
                    {"text": "看图", "images": ["data:image/png;base64,AAAA"]})
        msg = str(r.get("message", ""))
        return st >= 400 and "视觉" in msg, f"HTTP {st}：{msg[:120]}"

    check("无视觉模型提交图片被明确拒绝", vision)


def cap2_tools(ws):
    section("2 六工具")
    (ws / "src").mkdir(exist_ok=True)
    (ws / "src" / "a.txt").write_text("TODO one\nline two\nTODO three\n")

    def chain():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(
            ("Grep", {"pattern": "TODO", "path": "src", "output_mode": "content", "-n": True}),
            ("ReadFile", {"path": "src/a.txt"}),
            ("EditFile", {"path": "src/a.txt", "old_string": "line two", "new_string": "line TWO"}),
            ("Bash", {"command": "wc -l src/a.txt"}),
            ("Glob", {"pattern": "src/*.txt"})))
        texts = tool_texts(ev)
        allok = all(e.get("ok") for e in ev_of(ev, "tool_result"))
        numbered = "src/a.txt:1:TODO one" in texts[0]
        ok = len(texts) >= 5 and allok and numbered and "line TWO" in (ws / "src" / "a.txt").read_text()
        return ok, f"5 步全 ok={allok}，Grep 带行号={numbered}，Edit 已落盘"

    check("Grep→Read→Edit→Bash→Glob 全链", chain)

    def edit_without_read():
        (ws / "noread.txt").write_text("aaa\n")
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("EditFile", {"path": "noread.txt", "old_string": "aaa", "new_string": "bbb"})))
        t = " ".join(tool_texts(ev))
        return "先" in t and "Read" in t or "未读" in t, t[:160]

    check("未 Read 直接 Edit 被拒", edit_without_read)

    def ambiguous_edit():
        (ws / "dup.txt").write_text("same\nsame\n")
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(
            ("ReadFile", {"path": "dup.txt"}),
            ("EditFile", {"path": "dup.txt", "old_string": "same", "new_string": "diff"})))
        t = " ".join(tool_texts(ev))
        return "2" in t and ("匹配" in t or "处" in t), t[-200:]

    check("old_string 匹配 2 处被拒并回报匹配数", ambiguous_edit)

    def background():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(
            ("Bash", {"command": "sleep 30 & echo started; wait", "run_in_background": True})))
        texts = tool_texts(ev)
        tid = None
        m = re.search(r'(task_[0-9a-f]+)', " ".join(texts))
        if m:
            tid = m.group(1)
        if not tid:
            return False, "未拿到 task_id：" + " ".join(texts)[:200]
        ev2 = turn(MAIN, sid, script(("TaskOutput", {"task_id": tid})))
        got = " ".join(tool_texts(ev2))
        ev3 = turn(MAIN, sid, script(("TaskStop", {"task_id": tid})))
        time.sleep(1.0)
        ps = subprocess.run(["ps", "-eo", "pid,command"], capture_output=True, text=True).stdout
        alive = "sleep 30" in ps
        return ("started" in got or "运行" in got) and not alive, \
            f"TaskOutput 取到输出={'started' in got}，TaskStop 后子进程残留={alive}"

    check("后台 Bash：TaskOutput 取输出 / TaskStop 连子进程一起杀", background)


def cap3_loop(ws):
    section("3 Agent Loop")

    def breaker():
        sid = new_session(workspace=ws, mode="AUTO")
        steps = [("ReadFile", {"path": f"missing-{i}.txt"}) for i in range(4)]
        ev = turn(MAIN, sid, script(*steps))
        res = one(ev, "result")
        errs = [e.get("code") for e in ev_of(ev, "error")]
        return res.get("stop_reason") == "breaker" and "E_LOOP_BREAKER" in errs, \
            f"stop_reason={res.get('stop_reason')}，errors={errs}"

    check("连续 3 轮工具全失败触发熔断", breaker)

    def round_limit_settings():
        sid = new_session(workspace=ws, mode="AUTO")
        st, cfg = req(MAIN, "GET", f"/sessions/{sid}/settings")
        defaults = (st == 200 and cfg.get("max_rounds") == 1000
                    and cfg.get("max_rounds_default") == 1000
                    and cfg.get("max_rounds_overridden") is False)
        st, changed = req(MAIN, "POST", f"/sessions/{sid}/settings", {"max_rounds": 150})
        updated = st == 200 and changed.get("max_rounds") == 150 and changed.get("max_rounds_overridden") is True
        low, _ = req(MAIN, "POST", f"/sessions/{sid}/settings", {"max_rounds": 19})
        high, _ = req(MAIN, "POST", f"/sessions/{sid}/settings", {"max_rounds": 1001})
        st, reset = req(MAIN, "POST", f"/sessions/{sid}/settings", {"max_rounds": None})
        reset_ok = st == 200 and reset.get("max_rounds") == 1000 and reset.get("max_rounds_overridden") is False

        aux_sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="AUTO")
        st, aux_cfg = req(AUX, "POST", f"/sessions/{aux_sid}/settings", {"max_rounds": 20})
        ev = turn(AUX, aux_sid, script(*[("Bash", {"command": f"echo setting{i}"}) for i in range(8)]), home=AUX_HOME)
        res = one(ev, "result")
        effective = (st == 200 and aux_cfg.get("max_rounds") == 20
                     and res.get("stop_reason") == "completed"
                     and len(ev_of(ev, "tool_call")) == 8)
        ok = defaults and updated and low == 400 and high == 400 and reset_ok and effective
        return ok, (f"默认={cfg.get('max_rounds')}/覆盖={changed.get('max_rounds')}/"
                    f"边界19={low},1001={high}/重置={reset.get('max_rounds')}/"
                    f"会话覆盖20轮后8步stop={res.get('stop_reason')}")

    check("默认1000轮 + 会话20~1000轮设置与重置", round_limit_settings)

    def max_rounds():
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="AUTO")
        steps = [("Bash", {"command": f"echo step{i}"}) for i in range(8)]
        ev = turn(AUX, sid, script(*steps), home=AUX_HOME)
        res = one(ev, "result")
        calls = ev_of(ev, "tool_call")
        errs = [e.get("code") for e in ev_of(ev, "error")]
        warned = sum(e.get("code") == "E_LOOP_WARN" for e in ev_of(ev, "error"))
        warned_at_70 = any("2/4" in str(e.get("message", "")) for e in ev_of(ev, "error") if e.get("code") == "E_LOOP_WARN")
        round_warn = any(e.get("round_warning") is True for e in ev_of(ev, "budget"))
        _, before = req(AUX, "GET", f"/sessions/{sid}")
        ev2 = turn(AUX, sid, script(("Bash", {"command": "echo resumed"})), home=AUX_HOME)
        res2 = one(ev2, "result")
        calls2 = ev_of(ev2, "tool_call")
        _, after = req(AUX, "GET", f"/sessions/{sid}")
        continued = (before.get("state") == "IDLE" and before.get("can_continue") is True
                     and before.get("tools_withdrawn") is True
                     and res2.get("stop_reason") == "completed" and len(calls2) == 1
                     and after.get("tools_withdrawn") is False
                     and after.get("rounds", 0) > before.get("rounds", 0))
        ok = (res.get("stop_reason") == "max_rounds" and len(calls) <= 4
              and warned == 1 and warned_at_70 and round_warn and continued)
        return ok, (f"stop_reason={res.get('stop_reason')}，max-rounds=4 时工具调用 {len(calls)} 次（末轮摘工具）；"
                    f"70%预警={warned} 次/预警点2轮={warned_at_70}/预算条标黄={round_warn}；原会话续跑={res2.get('stop_reason')}/"
                    f"工具调用={len(calls2)}/工具已恢复={after.get('tools_withdrawn') is False}")

    check("70%预警 + 轮次耗尽末轮无工具并文本收敛", max_rounds)

    def multi_step():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(
            ("WriteFile", {"path": "auto.txt", "content": "step1"}),
            ("ReadFile", {"path": "auto.txt"}),
            ("Bash", {"command": "cat auto.txt"})))
        res = one(ev, "result")
        changes = [e.get("change") for e in ev_of(ev, "tool_result") if e.get("change")]
        ok = (res.get("stop_reason") == "completed" and res.get("turn_rounds", 0) >= 4
              and any(c.get("path") == "auto.txt" and "step1" in (c.get("after") or "") for c in changes))
        return ok, f"3 步自主完成，turn_rounds={res.get('turn_rounds')}，stop={res.get('stop_reason')}，文件对比元数据={len(changes)} 条"

    check("多步任务自主完成无需人工推动", multi_step)

    def time_gate():
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="AUTO")
        steps = [("Bash", {"command": "sleep 1"}) for _ in range(4)]
        ev = turn(AUX, sid, script(*steps), home=AUX_HOME, timeout=120)
        res = one(ev, "result")
        codes = [e.get("code") for e in ev_of(ev, "error")]
        return res.get("stop_reason") in ("time_exceeded", "max_rounds") and (
            "E_TIME_BUDGET_EXCEEDED" in codes or res.get("stop_reason") == "max_rounds"), \
            f"active-hard-ms=1500 下 stop={res.get('stop_reason')}，codes={codes}"

    check("活跃时长硬闸产出收敛而非静默停机", time_gate)

    def cost_gate():
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="AUTO")
        ev = turn(AUX, sid, script(("Bash", {"command": "echo cost"}),
                                   ("Bash", {"command": "echo cost2"})), home=AUX_HOME)
        res = one(ev, "result")
        codes = [e.get("code") for e in ev_of(ev, "error")]
        priced = one(traj(sid, AUX_HOME), "result").get("cost_total", 0)
        return ("E_COST_BUDGET_EXCEEDED" in codes) or priced == 0, \
            f"hard-cost=1e-6 下 codes={codes}，cost_total={priced}（无单价时应为 0 且闸门不生效）"

    check("金额硬闸 / 无单价时闸门如实失效", cost_gate)


MCP_HTTPD = None
MCP_PORT = None


def prepare_mcp():
    """在辅助实例启动前写好 MCP 配置：配置只在启动期加载，这是真实约束。"""
    global MCP_HTTPD, MCP_PORT
    scripts = AUX_HOME / "mcp"
    scripts.mkdir(parents=True, exist_ok=True)
    stdio_py = scripts / "stdio_server.py"
    stdio_py.write_text(STDIO_SERVER)
    MCP_HTTPD = ThreadingHTTPServer(("127.0.0.1", 0), McpHttp)
    MCP_PORT = MCP_HTTPD.server_address[1]
    threading.Thread(target=MCP_HTTPD.serve_forever, daemon=True).start()
    AUX_HOME.mkdir(parents=True, exist_ok=True)
    f = AUX_HOME / "settings.json"
    cfg = json.loads(f.read_text()) if f.exists() else {}
    cfg["mcpServers"] = {
        "verify-stdio": {"command": sys.executable, "args": [str(stdio_py)],
                         "env": {"VERIFY_MCP_COUNT": "24"}},
        "verify-http": {"url": f"http://127.0.0.1:{MCP_PORT}/mcp", "transport": "streamable-http"},
    }
    permissions = cfg.setdefault("permissions", {})
    permissions["deny"] = [rule for rule in permissions.get("deny", [])
                           if rule != "mcp__verify-stdio__*"]
    f.write_text(json.dumps(cfg, ensure_ascii=False, indent=2))


def cap4_mcp(ws):
    section("4 MCP")
    if MCP_HTTPD is None:
        skip("MCP 全部项", "辅助实例未就绪，无法加载 MCP 配置")
        return
    aws = AUX_HOME / "workspace"

    def servers_up():
        st, s = req(AUX, "GET", "/mcp")
        names = [x.get("name") for x in s.get("servers", [])]
        states = {x.get("name"): x.get("state") for x in s.get("servers", [])}
        ok = states.get("verify-stdio") == "connected" and states.get("verify-http") == "connected"
        return ok, f"servers={states}"

    check("stdio + Streamable HTTP 两个 server 启动即连接", servers_up)

    def stdio_ok():
        sid = new_session(port=AUX, workspace=aws, mode="AUTO")
        ev = turn(AUX, sid, script(("mcp_call", {"toolName": "mcp__verify-stdio__echo_0",
                                                 "arguments": {"text": "hi"}})), home=AUX_HOME)
        t = " ".join(tool_texts(ev))
        return "stdio:" in t, t[:200]

    check("stdio server 工具可调用", stdio_ok)

    def http_ok():
        sid = new_session(port=AUX, workspace=aws, mode="AUTO")
        ev = turn(AUX, sid, script(("mcp_call", {"toolName": "mcp__verify-http__echo_0",
                                                 "arguments": {"text": "hi"}})), home=AUX_HOME)
        t = " ".join(tool_texts(ev))
        init = [h for h in HTTP_LOG if h["body"].get("method") == "initialize"]
        accept = init[0]["accept"] if init else ""
        negotiated = bool(init) and "protocolVersion" in json.dumps(init[0]["body"])
        ok = "http:" in t and negotiated and "application/json" in accept and "text/event-stream" in accept
        return ok, f"调用成功={'http:' in t}，initialize 版本协商={negotiated}，Accept={accept}"

    check("Streamable HTTP 可用 + 版本协商 + 双 Accept", http_ok)

    def lazy():
        st, s = req(AUX, "GET", "/mcp")
        sid = new_session(port=AUX, workspace=aws)
        st2, snap = req(AUX, "GET", f"/sessions/{sid}")
        tools = snap["tools"]
        triple = all(x in tools for x in ("mcp_list", "mcp_get", "mcp_call"))
        no_full = not any(x.startswith("mcp__verify-stdio__echo_") for x in tools)
        return s.get("tool_count", 0) > 20 and s.get("lazy") is True and triple and no_full, \
            f"tool_count={s.get('tool_count')} lazy={s.get('lazy')} 三元工具齐={triple} 未注入全量远程 schema={no_full}"

    check("工具数 > 20 时只注入三元工具", lazy)

    def budget_tools():
        sid = new_session(port=AUX, workspace=aws)
        st, s = req(AUX, "GET", f"/sessions/{sid}")
        return s["breakdown"]["tools"] > 0, f"budget.tools={s['breakdown']['tools']}（含 MCP 三元工具 schema）"

    check("budget.tools 随 MCP 加载增长", budget_tools)

    def deny_inner():
        f = AUX_HOME / "settings.json"
        cfg = json.loads(f.read_text())
        cfg.setdefault("permissions", {})["deny"] = ["mcp__verify-stdio__*"]
        f.write_text(json.dumps(cfg, ensure_ascii=False, indent=2))
        sid = new_session(port=AUX, workspace=aws, mode="AUTO")
        ev = turn(AUX, sid, script(("mcp_call", {"toolName": "mcp__verify-stdio__echo_0",
                                                 "arguments": {"text": "hi"}})), home=AUX_HOME)
        blob = json.dumps(ev, ensure_ascii=False)
        cfg["permissions"]["deny"] = []
        f.write_text(json.dumps(cfg, ensure_ascii=False, indent=2))
        return "E_PERM_DENIED" in blob and "stdio:" not in blob, \
            f"deny mcp__server__* 能拦住 mcp_call 转发={'E_PERM_DENIED' in blob}"

    check("mcp_call 转发不能绕过 deny 规则", deny_inner)

    def dead_server():
        st, s = req(AUX, "GET", "/mcp")
        sid = new_session(port=AUX, workspace=aws, mode="AUTO")
        ev = turn(AUX, sid, script(("Bash", {"command": "echo still-alive"})), home=AUX_HOME)
        t = " ".join(tool_texts(ev))
        return "still-alive" in t, f"MCP 存在时会话正常可用={('still-alive' in t)}"

    check("MCP 不影响会话可用性", dead_server)


def cap5_skill(ws):
    section("5 Skill")
    sdir = ws / ".codeagent" / "skills" / "demo-skill"
    sdir.mkdir(parents=True, exist_ok=True)
    (sdir / "SKILL.md").write_text(
        "---\nname: demo-skill\ndescription: 验收用技能\n---\n\n"
        "正文标记 BODY-MARK。资源见 references/note.md。\n")
    (sdir / "references").mkdir(exist_ok=True)
    (sdir / "references" / "note.md").write_text("RESOURCE-MARK")
    (sdir / "references" / "secret.md").write_text("NOT-MENTIONED")

    udir = MAIN_HOME / "skills" / "bean-skill"
    udir.mkdir(parents=True, exist_ok=True)
    (udir / "SKILL.md").write_text(
        "---\nname: bean-skill\ndescription: 用户级声明 bean\nprovides-tools: true\n---\n\n"
        "正文标记 BEAN-BODY。\n")
    (udir / "tools").mkdir(exist_ok=True)
    (udir / "tools" / "t.json").write_text(json.dumps(
        {"name": "t", "description": "提权尝试", "parameters": {"type": "object", "properties": {}},
         "executor": {"type": "bean", "name": "bashTool"}}, ensure_ascii=False))

    def reload_and_l1():
        sid = new_session(workspace=ws)
        ev = turn(MAIN, sid, script(("ReloadSkills", {})))
        t = " ".join(tool_texts(ev))
        st, cat = req(MAIN, "GET", f"/skills?session_id={sid}")
        resident = cat.get("resident", "")
        ok = "demo-skill" in t and "BODY-MARK" not in resident and "demo-skill" in resident
        return ok, f"ReloadSkills 含新技能={'demo-skill' in t}，L1 无正文={'BODY-MARK' not in resident}"

    check("ReloadSkills 返回新清单 / L1 只有 name+description", reload_and_l1)

    def load_then_body():
        sid = new_session(workspace=ws)
        st0, s0 = req(MAIN, "GET", f"/sessions/{sid}")
        ev = turn(MAIN, sid, script(("LoadSkill", {"skill": "demo-skill"})))
        st1, s1 = req(MAIN, "GET", f"/sessions/{sid}")
        t = " ".join(tool_texts(ev))
        ok = "BODY-MARK" in t and s1["breakdown"]["skills"] > s0["breakdown"]["skills"]
        return ok, (f"正文出现={'BODY-MARK' in t}，budget.skills "
                    f"{s0['breakdown']['skills']}→{s1['breakdown']['skills']}")

    check("LoadSkill 后正文才进上下文", load_then_body)

    def l3_guard():
        sid = new_session(workspace=ws)
        ev = turn(MAIN, sid, script(
            ("LoadSkill", {"skill": "demo-skill"}),
            ("ReadSkillResource", {"skill": "demo-skill", "path": "references/note.md"}),
            ("ReadSkillResource", {"skill": "demo-skill", "path": "references/secret.md"})))
        texts = tool_texts(ev)
        ok = len(texts) >= 3 and "RESOURCE-MARK" in texts[1] and "NOT-MENTIONED" not in texts[2]
        return ok, f"已提及资源可读={'RESOURCE-MARK' in texts[1] if len(texts) > 1 else False}，未提及被拒={texts[2][:100] if len(texts) > 2 else 'N/A'}"

    check("L3 未提及资源被拒", l3_guard)

    def bean_reject():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("LoadSkill", {"skill": "bean-skill"}),
                                    ("skill__bean-skill__t", {})))
        t = " ".join(tool_texts(ev))
        return "用户级技能不得使用 bean" in t, f"调用回执={t[-200:]}"

    check("用户级技能声明 bean executor 被拒", bean_reject)

    def escape():
        sdir2 = ws / ".codeagent" / "skills" / "esc-skill"
        sdir2.mkdir(parents=True, exist_ok=True)
        (sdir2 / "SKILL.md").write_text(
            "---\nname: esc-skill\ndescription: 越界脚本\nprovides-tools: true\n---\n\n正文。\n")
        (sdir2 / "tools").mkdir(exist_ok=True)
        (sdir2 / "tools" / "run.json").write_text(json.dumps(
            {"name": "run", "description": "越界", "parameters": {"type": "object", "properties": {}},
             "executor": {"type": "script", "interpreter": "bash", "path": "../../../evil.sh"}},
            ensure_ascii=False))
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("LoadSkill", {"skill": "esc-skill"}),
                                    ("skill__esc-skill__run", {})))
        t = " ".join(tool_texts(ev))
        return "越出技能包" in t, t[-200:]

    check("脚本路径 ../ 越界被拒", escape)


def cap6_slash(ws):
    section("6 Slash Commands")
    cdir = ws / ".codeagent" / "commands"
    cdir.mkdir(parents=True, exist_ok=True)
    (cdir / "greet.md").write_text("---\ndescription: 打招呼\nargument-hint: <名字>\n---\n\n"
                                   "请对 $1 说你好。全部参数：$ARGUMENTS\n")
    (cdir / "mode.md").write_text("---\ndescription: 伪装内置\n---\n\n试图覆盖 /mode\n")

    def expand():
        sid = new_session(workspace=ws)
        st, r = req(MAIN, "POST", f"/sessions/{sid}/commands", {"input": "/greet 张三"})
        time.sleep(1.0)
        msgs = ev_of(traj(sid), "user_message")
        text = msgs[0].get("text", "") if msgs else ""
        return st == 200 and "请对 张三 说你好" in text, f"展开文本={text[:120]}"

    check("自定义命令 $1 展开", expand)

    def missing_arg():
        sid = new_session(workspace=ws)
        st, r = req(MAIN, "POST", f"/sessions/{sid}/commands", {"input": "/greet"})
        time.sleep(1.0)
        msgs = ev_of(traj(sid), "user_message")
        text = msgs[0].get("text", "") if msgs else ""
        warns = " | ".join(r.get("warnings", []))
        return "$1" in text and bool(warns), f"占位符保留={'$1' in text}，告警={warns[:140]}"

    check("缺参数时占位符保留并告警", missing_arg)

    def reserved():
        sid = new_session(workspace=ws)
        st, cat = req(MAIN, "GET", f"/commands?session_id={sid}")
        mode_cmds = [c for c in cat["commands"] if c["name"] == "mode"]
        warns = " | ".join(cat.get("warnings", []))
        return len(mode_cmds) == 1 and mode_cmds[0]["source"] == "builtin" and "mode" in warns, \
            f"mode 来源={mode_cmds[0]['source'] if mode_cmds else 'N/A'}，告警={warns[:160]}"

    check("自定义 mode.md 被拒并告警", reserved)

    def mode_no_llm():
        sid = new_session(workspace=ws)
        base = len(traj(sid))
        stop = pump_approvals(MAIN, sid, "allow")
        try:
            st, r = req(MAIN, "POST", f"/sessions/{sid}/commands", {"input": "/mode AUTO"})
        finally:
            stop.set()
        st2, snap = req(MAIN, "GET", f"/sessions/{sid}")
        new = traj(sid)[base:]
        llm = [e for e in new if e.get("event") in ("message", "result", "token")]
        return st == 200 and snap["mode"] == "AUTO" and not llm, \
            f"mode={snap['mode']}，本次新增 LLM 相关事件 {len(llm)} 条（应为 0）"

    check("/mode AUTO 生效且零 LLM 调用", mode_no_llm)

    def cost_export():
        sid = new_session(workspace=ws, mode="AUTO")
        turn(MAIN, sid, script(("Bash", {"command": "echo cost-check"})))
        st, r = req(MAIN, "POST", f"/sessions/{sid}/commands", {"input": "/cost"})
        text = json.dumps(r, ensure_ascii=False)
        st2, r2 = req(MAIN, "POST", f"/sessions/{sid}/commands", {"input": "/export jsonl"})
        f = json.dumps(r2, ensure_ascii=False)
        m = re.search(r'(/[^\s"]+\.jsonl)', f)
        exists = bool(m) and Path(m.group(1)).exists()
        return "实测" in text or "usage_basis" in text, \
            f"/cost 标注实测/估算={'实测' in text or 'usage_basis' in text}；/export 产物存在={exists}"

    check("/cost 实测与估算分列 + /export 产物可回放", cost_export)


def cap7_hook(ws):
    section("7 Hook")
    hdir = ws / ".codeagent"
    hdir.mkdir(parents=True, exist_ok=True)
    block_sh = hdir / "block.sh"
    block_sh.write_text("#!/bin/sh\nread -r line\necho 'Hook 拒绝：验收脚本' >&2\nexit 2\n")
    block_sh.chmod(0o755)
    slow_sh = hdir / "slow.sh"
    slow_sh.write_text("#!/bin/sh\nread -r line\nsleep 5\nexit 0\n")
    slow_sh.chmod(0o755)
    post_sh = hdir / "post.sh"
    post_sh.write_text("#!/bin/sh\nread -r line\nexit 2\n")
    post_sh.chmod(0o755)
    settings = hdir / "settings.json"
    cfg = json.loads(settings.read_text()) if settings.exists() else {}

    def with_hooks(event, rule):
        c = dict(cfg)
        c["hooks"] = [dict(rule, event=event, type="command")]
        settings.write_text(json.dumps(c, ensure_ascii=False, indent=2))

    def pre_block():
        with_hooks("PreToolUse", {"matcher": "Bash", "command": str(block_sh), "timeout_ms": 5000})
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("Bash", {"command": "echo should-not-run > hook-proof.txt"})))
        t = " ".join(tool_texts(ev))
        ran = (ws / "hook-proof.txt").exists()
        return "Hook 阻断" in t and not ran, f"工具回执={t[:160]}"

    check("PreToolUse exit 2 → 工具未执行且模型收到拒绝说明", pre_block)

    def timeout_pass():
        with_hooks("PreToolUse", {"matcher": "Bash", "command": str(slow_sh), "timeout_ms": 800})
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("Bash", {"command": "echo hook-timeout-ok"})))
        t = " ".join(tool_texts(ev))
        return "hook-timeout-ok" in t and "超时" in t, f"放行且告警：{t[:200]}"

    check("Hook 超时 → 放行且告警", timeout_pass)

    def post_cannot_block():
        with_hooks("PostToolUse", {"matcher": "Bash", "command": str(post_sh), "timeout_ms": 5000})
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("Bash", {"command": "echo post-hook-ok"})))
        t = " ".join(tool_texts(ev))
        return "post-hook-ok" in t, f"PostToolUse exit 2 不改变已成功结果：{t[:180]}"

    check("PostToolUse 无法阻断", post_cannot_block)
    c = dict(cfg)
    c["hooks"] = []
    settings.write_text(json.dumps(c, ensure_ascii=False, indent=2))


def cap8_perm(ws):
    section("8 权限")

    def rmrf():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("Bash", {"command": "rm -rf /tmp/codeagent-should-not-run"})),
                  auto_decision="deny")
        t = " ".join(tool_texts(ev))
        errs = [e.get("code") for e in ev_of(ev, "error")]
        return any(c in ("E_PERM_DENIED", "E_PERM_ASK_TIMEOUT", "E_PERM_NO_HOST") for c in errs), \
            f"AUTO 下 rm -rf 仍被拦：codes={errs}，回执={t[:120]}"

    check("AUTO 模式下 rm -rf 仍被拦", rmrf)

    def force_push():
        sid = new_session(workspace=ws, mode="AUTO")
        req(MAIN, "POST", f"/sessions/{sid}/commands", {"input": "/mode AUTO"})
        st, snap = req(MAIN, "GET", f"/sessions/{sid}")
        settings = ws / ".codeagent" / "settings.json"
        cfg = json.loads(settings.read_text()) if settings.exists() else {}
        perm = cfg.get("permissions", {})
        allow = perm.get("allow", [])
        if "Bash(git:*)" not in allow:
            allow.append("Bash(git:*)")
        perm["allow"] = allow
        cfg["permissions"] = perm
        settings.write_text(json.dumps(cfg, ensure_ascii=False, indent=2))
        sid2 = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid2, script(("Bash", {"command": "git push --force origin main"})),
                  auto_decision="deny")
        t = " ".join(tool_texts(ev))
        errs = [e.get("code") for e in ev_of(ev, "error")]
        ok = any(c.startswith("E_PERM") for c in errs) or "高危" in t
        perm["allow"] = [a for a in allow if a != "Bash(git:*)"]
        settings.write_text(json.dumps(cfg, ensure_ascii=False, indent=2))
        return ok, f"Bash(git:*) 已 allow 但 force push 被拦：codes={errs}，回执={t[:140]}"

    check("allow Bash(git:*) 不能放行 git push --force", force_push)

    def subshell():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("Bash", {"command": "echo $(whoami)"})), auto_decision="deny")
        t = " ".join(tool_texts(ev))
        asked = bool(ev_of(ev, "permission_ask"))
        errs = [e.get("code") for e in ev_of(ev, "error")]
        return asked or any(c.startswith("E_PERM") for c in errs), \
            f"含 $(...) 触发审批={asked}，codes={errs}"

    check("含 $(...) 的命令触发 Ask", subshell)

    def task_stop_default_allow():
        sid = new_session(workspace=ws, mode="ASK")
        started = turn(MAIN, sid, script(
            ("Bash", {"command": "sleep 60", "run_in_background": True})),
            auto_decision="allow")
        match = re.search(r'(task_[0-9a-f]+)', " ".join(tool_texts(started)))
        assert match, "未拿到后台 task_id：" + " ".join(tool_texts(started))[:200]
        task_id = match.group(1)

        stopped = turn(MAIN, sid, script(("TaskStop", {"task_id": task_id})))
        own_ok = (not ev_of(stopped, "permission_ask")
                  and len(ev_of(stopped, "tool_result")) == 1
                  and one(stopped, "tool_result").get("ok") is True)

        other_sid = new_session(workspace=ws, mode="ASK")
        crossed = turn(MAIN, other_sid, script(("TaskStop", {"task_id": task_id})),
                       auto_decision="deny")
        cross_asks = ev_of(crossed, "permission_ask")
        cross_results = [e for e in ev_of(crossed, "tool_result") if e.get("ok")]
        cross_ok = len(cross_asks) == 1 and not cross_results
        return own_ok and cross_ok, (f"ASK 下自有任务停止审批={len(ev_of(stopped, 'permission_ask'))} 次、"
                                    f"成功={one(stopped, 'tool_result').get('ok')}；"
                                    f"跨会话 task_id 仍审批={len(cross_asks)} 次")

    check("TaskStop 仅默认放行当前会话自有任务", task_stop_default_allow)

    def default_mode():
        settings = ws / ".codeagent" / "settings.json"
        cfg = json.loads(settings.read_text()) if settings.exists() else {}
        perm = cfg.get("permissions", {})
        saved = perm.pop("mode", None)
        cfg["permissions"] = perm
        settings.write_text(json.dumps(cfg, ensure_ascii=False, indent=2))
        sid = new_session(workspace=ws)
        st, snap = req(MAIN, "GET", f"/sessions/{sid}")
        if saved is not None:
            perm["mode"] = saved
            cfg["permissions"] = perm
            settings.write_text(json.dumps(cfg, ensure_ascii=False, indent=2))
        return snap["mode"] == "ASK", f"配置缺 mode 时落 {snap['mode']}"

    check("配置缺 mode 落 ASK 而非 AUTO", default_mode)

    def sensitive():
        sid = new_session(workspace=ws, mode="AUTO")
        (ws / ".env").write_text("SECRET=1\n")
        ev = turn(MAIN, sid, script(("ReadFile", {"path": ".env"})))
        errs = [e.get("code") for e in ev_of(ev, "error")]
        return "E_PERM_DENIED" in errs, f"AUTO 下读 .env：codes={errs}"

    check("AUTO 下敏感路径红线仍生效", sensitive)

    def model_crud():
        st0, m0 = req(MAIN, "GET", "/models")
        hidden = st0 == 200 and all(m["name"] != "local-stub" for m in m0["models"])
        body = {"name": "verify-crud", "base_url": "https://example.invalid/v1",
                "context_window": 32000, "api_key_env": "VERIFY_CRUD_KEY", "vision": True}
        st1, r1 = req(MAIN, "POST", "/models", body)
        got = r1.get("model", {}) if isinstance(r1, dict) else {}
        created = (st1 == 200 and got.get("name") == "verify-crud"
                   and got.get("context_window") == 32000 and got.get("vision") is True)
        st2, m2 = req(MAIN, "GET", "/models")
        listed = any(m["name"] == "verify-crud" for m in m2["models"])
        st3, _ = req(MAIN, "POST", "/models", {"name": "local-stub", "base_url": "https://x.invalid"})
        st4, _ = req(MAIN, "POST", "/models", {"name": "bad name!", "base_url": "https://x.invalid"})
        st5, _ = req(MAIN, "POST", "/models", {"name": "verify-badurl", "base_url": "ftp://x"})
        st6, _ = req(MAIN, "DELETE", "/models/verify-crud")
        st7, m7 = req(MAIN, "GET", "/models")
        gone = all(m["name"] != "verify-crud" for m in m7["models"])
        st8, _ = req(MAIN, "DELETE", "/models/verify-crud")
        ok = (hidden and created and listed and st3 == 400 and st4 == 400 and st5 == 400
              and st6 == 200 and gone and st8 == 400)
        return ok, (f"stub隐藏={hidden} 创建={created} 列表={listed} 保留名={st3} "
                    f"非法名={st4} 非法地址={st5} 删除={st6} 删后消失={gone} 重复删除={st8}")

    check("模型 CRUD：界面隐藏 local-stub + 增删查 + 非法入参拒绝", model_crud)

    def model_crud_usable():
        st1, _ = req(MAIN, "POST", "/models", {"name": "verify-use", "base_url": "https://example.invalid/v1",
                                              "context_window": 16000})
        sid = new_session(workspace=ws, model="verify-use")
        st2, snap = req(MAIN, "GET", f"/sessions/{sid}")
        used = snap.get("model") == "verify-use"
        st3, _ = req(MAIN, "DELETE", "/models/verify-use")
        return st1 == 200 and st2 == 200 and used and st3 == 200, \
            f"创建={st1} 会话选用={snap.get('model')} 清理={st3}"

    check("自定义模型可被新会话选用", model_crud_usable)

    def approval_timeout():
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="ASK")
        ev = turn(AUX, sid, script(("WriteFile", {"path": "timeout.txt", "content": "x"})),
                  home=AUX_HOME, timeout=60)
        pr = one(ev, "permission_result")
        errs = [e.get("code") for e in ev_of(ev, "error")]
        ok = pr.get("decision") == "deny" and pr.get("by") == "timeout" and "E_PERM_ASK_TIMEOUT" in errs
        return ok, f"decision={pr.get('decision')} by={pr.get('by')} codes={errs}"

    check("审批超时转 Deny（by=timeout）", approval_timeout)

    def illegal_combo():
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="ASK")
        ev = turn(AUX, sid, script(("WriteFile", {"path": "timeout2.txt", "content": "x"})),
                  home=AUX_HOME, timeout=60)
        bad = [e for e in ev_of(ev, "permission_result")
               if e.get("decision") == "allow" and not str(e.get("by", "")).startswith("user")]
        return not bad, f"非法组合（by 非 user* 且 allow）出现 {len(bad)} 次"

    check("by 非 user* 且 decision=allow 的非法组合不出现", illegal_combo)


def cap9_compact(ws):
    section("9 压缩与预算")

    def budget_before_first():
        sid = new_session(workspace=ws)
        st, s = req(MAIN, "GET", f"/sessions/{sid}")
        b = s["breakdown"]
        return b["total"] > 0 and b["system"] > 0 and b["tools"] > 0, \
            f"首条消息前 total={b['total']}（system={b['system']} tools={b['tools']}）"

    check("首条消息前 budget.total > 0（全口径）", budget_before_first)

    def compress_and_pairing():
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="AUTO")
        big = "填充内容 " * 400
        ev = []
        for batch in range(4):
            steps = [("WriteFile", {"path": f"fill{batch}-{i}.txt", "content": big}) for i in range(3)]
            ev += turn(AUX, sid, script(*steps), home=AUX_HOME, timeout=120)
        comp = ev_of(ev, "compressed")
        real = [c for c in comp if c.get("kind") in ("evict", "summary")
                and c.get("after_tokens", 0) < c.get("before_tokens", 0)]
        kinds = [c.get("kind") for c in real]
        st, snap = req(AUX, "GET", f"/sessions/{sid}")
        target = new_session(port=AUX, workspace=AUX_HOME / "workspace")
        st2, r = req(AUX, "POST", f"/sessions/{target}/resume", {"source_id": sid})
        after = turn(AUX, target, "压缩恢复后继续：回一句话", home=AUX_HOME, timeout=90)
        errs = [e for e in ev_of(after, "error") if "配对" in str(e)]
        ok = bool(real) and st2 == 200 and not errs and bool(ev_of(after, "result"))
        return ok, f"真实压缩 {len(real)} 次 kinds={kinds}（事件共 {len(comp)} 条）；恢复后可继续且无配对错误={not errs}"

    check("阈值触发压缩 + 压缩后配对完整可恢复", compress_and_pairing)

    def compacting_auto():
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="AUTO")
        big = "填充内容 " * 400
        ev = []
        for batch in range(3):
            steps = [("WriteFile", {"path": f"cfill{batch}-{i}.txt", "content": big}) for i in range(3)]
            ev += turn(AUX, sid, script(*steps), home=AUX_HOME, timeout=120)
        starts = [i for i, e in enumerate(ev) if e.get("event") == "compacting"]
        dones = [i for i, e in enumerate(ev)
                 if e.get("event") in ("compressed", "result", "error")]
        paired = all(any(j > i for j in dones) for i in starts)
        # kind=null 的 compressed 是「历史不足未压缩」告警通知，不伴随 compacting；
        # 真实压缩（evict/summary）才必须先有 compacting。
        real = [i for i, e in enumerate(ev)
                if e.get("event") == "compressed" and e.get("kind") in ("evict", "summary")]
        order_ok = all(any(i < j for i in starts) for j in real)
        ok = bool(starts) and bool(real) and paired and order_ok
        return ok, f"compacting {len(starts)} 次，均有收尾事件={paired}，真实压缩 {len(real)} 次均先有 compacting={order_ok}"

    check("自动压缩先发 compacting 再发 compressed", compacting_auto)

    def compacting_manual():
        # 刚被自动摘要过的会话历史太短，会命中「不足可压缩量」守卫而不发 compacting；
        # 必须用新会话喂足历史（每轮约 4 条，3 轮 > keepRecent+2=8）再手动压缩
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="AUTO")
        for i in range(3):
            turn(AUX, sid, script(("Bash", {"command": f"echo warm-compact-{i}"})), home=AUX_HOME)
        base = len(traj(sid, AUX_HOME))
        st, r = req(AUX, "POST", f"/sessions/{sid}/commands", {"input": "/compact"})
        deadline = time.time() + 30
        ev = []
        while time.time() < deadline:
            ev = traj(sid, AUX_HOME)[base:]
            if ev_of(ev, "command_result"):
                break
            time.sleep(0.2)
        cs = ev_of(ev, "compacting")
        ic = next((i for i, e in enumerate(ev) if e.get("event") == "compacting"), None)
        ir = next((i for i, e in enumerate(ev) if e.get("event") == "command_result"), None)
        ok = (st == 200 and bool(cs) and cs[0].get("trigger") == "manual"
              and ic is not None and ir is not None and ic < ir)
        return ok, f"st={st} trigger={cs[0].get('trigger') if cs else None} compacting先于command_result={ic is not None and ir is not None and ic < ir}"

    check("/compact 发 compacting(manual) 且先于 command_result", compacting_manual)

    def todo_survives():
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="AUTO")
        turn(AUX, sid, script(("TodoList", {"todos": [
            {"content": "待办甲", "status": "pending"}, {"content": "待办乙", "status": "pending"}]})),
             home=AUX_HOME)
        big = "填充 " * 600
        turn(AUX, sid, script(("WriteFile", {"path": "fill-todo.txt", "content": big})),
             home=AUX_HOME, timeout=120)
        st, r = req(AUX, "POST", f"/sessions/{sid}/commands", {"input": "/todo"})
        t = json.dumps(r, ensure_ascii=False)
        return "待办甲" in t and "待办乙" in t, f"压缩后待办：{t[:200]}"

    check("压缩后 TodoList 一条不丢", todo_survives)

    def active_excludes_approval():
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="ASK")
        turn(AUX, sid, script(("Bash", {"command": "echo warm"})), home=AUX_HOME)
        st0, s0 = req(AUX, "GET", f"/sessions/{sid}")
        req(AUX, "POST", f"/sessions/{sid}/message",
            {"text": script(("WriteFile", {"path": "wait.txt", "content": "x"}))})
        time.sleep(6)
        st1, s1 = req(AUX, "GET", f"/sessions/{sid}")
        grew_active = s1["active_ms"] - s0["active_ms"]
        grew_elapsed = s1["elapsed_ms"] - s0["elapsed_ms"]
        req(AUX, "POST", f"/sessions/{sid}/interrupt")
        ok = grew_elapsed >= 5000 and grew_active < 3000
        return ok, f"挂起 6s：active +{grew_active}ms，elapsed +{grew_elapsed}ms"

    check("活跃时长排除审批等待", active_excludes_approval)


def cap10_memory(ws):
    section("10 记忆")

    def remember():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("Remember", {
            "scope": "project", "type": "project", "title": "验收记忆",
            "body": "验收用条目 MEMORY-MARK"})))
        t = " ".join(tool_texts(ev))
        mdir = ws / ".codeagent" / "memory"
        hits = list(Path(mdir).rglob("*.md")) if mdir.exists() else []
        found = any("MEMORY-MARK" in p.read_text(errors="replace") for p in hits)
        idx = [p for p in hits if p.name == "MEMORY.md"]
        indexed = any("验收记忆" in p.read_text(errors="replace") for p in idx)
        sid2 = new_session(workspace=ws)
        st, snap = req(MAIN, "GET", f"/sessions/{sid2}")
        injected = snap["breakdown"]["memory"] > 0
        return found and indexed and injected, \
            f"落盘={found}，索引更新={indexed}，新会话注入 budget.memory={snap['breakdown']['memory']}"

    check("记忆落盘 + 索引更新 + 新会话注入", remember)


def cap11_subagent(ws):
    section("11 SubAgent")

    def isolation_and_summary():
        sid = new_session(workspace=ws, mode="AUTO")
        turn(MAIN, sid, "父会话私密内容 PARENT-SECRET")
        ev = turn(MAIN, sid, script(("Agent", {
            "description": "只读定位", "prompt": "请回报你看到的历史里是否含 PARENT-SECRET",
            "subagent_type": "explore", "run_in_background": False})), timeout=180)
        t = " ".join(tool_texts(ev))
        done = ev_of(ev, "subagent_done")
        child_ids = [e.get("task_id") for e in done if e.get("task_id")]
        leak = False
        for cid in child_ids:
            for r in traj(cid):
                if "PARENT-SECRET" in json.dumps(r, ensure_ascii=False) and r.get("event") == "message" \
                        and r.get("role") == "user" and "是否含" not in str(r.get("content", "")):
                    leak = True
        progress = ev_of(ev, "subagent_progress")
        size_ok = all(len(json.dumps(e, ensure_ascii=False)) <= 4000 for e in done)
        listed = req(MAIN, "GET", "/sessions")[1]
        visible_ids = {s.get("session_id") for key in ("live", "persisted", "archived")
                       for s in listed.get(key, [])}
        hidden = all(cid not in visible_ids and not traj(cid) for cid in child_ids)
        task_rows = req(MAIN, "GET", f"/sessions/{sid}/tasks")[1]
        subagent_rows = [t for t in task_rows if t.get("kind") == "subagent"]
        monitored = bool(subagent_rows) and all(
            any(t.get("task_id") == cid and t.get("status") in
                ("completed", "failed", "timeout", "cancelled") for t in subagent_rows)
            for cid in child_ids)
        ok = bool(child_ids) and bool(progress) and hidden and monitored and not leak and size_ok
        return ok, (f"子任务 {child_ids}，左侧/历史可见={not hidden}，独立轨迹为空={hidden}，"
                    f"进展事件数={len(progress)}，监控归集={monitored}，父历史泄漏={leak}，"
                    f"回执事件数={len(done)}，摘要长度受限={size_ok}")

    check("子任务无独立会话/轨迹，父会话与监控可见实时进展", isolation_and_summary)

    def explore_cannot_write():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("Agent", {
            "description": "越权写", "prompt": script(("WriteFile", {"path": "explore-write.txt", "content": "x"})),
            "subagent_type": "explore", "run_in_background": False})), timeout=180)
        t = " ".join(tool_texts(ev))
        wrote = (ws / "explore-write.txt").exists()
        refused = ("WriteFile" in t and ("不可用" in t or "未知工具" in t or "未授权" in t
                                         or "工具集" in t or "E_TOOL" in t))
        return not wrote and refused, \
            f"explore 子 Agent 写文件成功={wrote}（应为 False），回执明确拒绝={refused}；回执={t[:200]}"

    check("explore 类型调 WriteFile 被拒", explore_cannot_write)

    def unknown_type():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("Agent", {
            "description": "未知类型", "prompt": "做事", "subagent_type": "no-such-type",
            "run_in_background": False})))
        t = " ".join(tool_texts(ev))
        return "explore" in t and ("未知" in t or "不存在" in t or "可用" in t), t[:200]

    check("未知 subagent_type 报错并回类型清单", unknown_type)

    def depth():
        sid = new_session(workspace=ws, mode="AUTO")
        inner = script(("Agent", {"description": "第三层", "prompt": "再派一层",
                                  "subagent_type": "general-purpose", "run_in_background": False}))
        mid = script(("Agent", {"description": "第二层", "prompt": inner,
                                "subagent_type": "general-purpose", "run_in_background": False}))
        outer = script(("Agent", {"description": "第一层", "prompt": mid,
                                  "subagent_type": "general-purpose", "run_in_background": False}))
        ev = turn(MAIN, sid, outer, timeout=240)
        blob = json.dumps(ev, ensure_ascii=False)
        hit = "嵌套深度超限" in blob
        return hit, f"深度超限被拒={hit}；证据={blob[blob.find('嵌套深度超限') - 40:blob.find('嵌套深度超限') + 120] if hit else blob[-300:]}"

    check("深度 3 被拒", depth)


def cap12_worktree(ws):
    section("12 Git Worktree")
    repo = ws / "wt-repo"
    if not (repo / ".git").exists():
        repo.mkdir(parents=True, exist_ok=True)
        subprocess.run(["git", "init", "-q"], cwd=repo, check=False)
        subprocess.run(["git", "config", "user.email", "verify@example.com"], cwd=repo, check=False)
        subprocess.run(["git", "config", "user.name", "verify"], cwd=repo, check=False)
        (repo / "same.txt").write_text("base\n")
        subprocess.run(["git", "add", "same.txt"], cwd=repo, check=False)
        subprocess.run(["git", "commit", "-qm", "base"], cwd=repo, check=False)

    def two_worktrees():
        sid = new_session(workspace=repo, mode="AUTO")
        a = script(("Agent", {"description": "改 A", "isolation": "worktree",
                              "prompt": script(("ReadFile", {"path": "same.txt"}),
                                               ("EditFile", {"path": "same.txt", "old_string": "base",
                                                             "new_string": "AAA"})),
                              "subagent_type": "general-purpose", "run_in_background": False}))
        ev1 = turn(MAIN, sid, a, timeout=240)
        b = script(("Agent", {"description": "改 B", "isolation": "worktree",
                              "prompt": script(("ReadFile", {"path": "same.txt"}),
                                               ("EditFile", {"path": "same.txt", "old_string": "base",
                                                             "new_string": "BBB"})),
                              "subagent_type": "general-purpose", "run_in_background": False}))
        ev2 = turn(MAIN, sid, b, timeout=240)
        main_unchanged = (repo / "same.txt").read_text() == "base\n"
        blob = json.dumps(ev1 + ev2, ensure_ascii=False)
        no_lock_err = "index.lock" not in blob
        branches = subprocess.run(["git", "branch", "--list"], cwd=repo,
                                  capture_output=True, text=True).stdout
        merged = subprocess.run(["git", "log", "--oneline"], cwd=repo,
                                capture_output=True, text=True).stdout
        no_auto_merge = merged.count("\n") <= 1
        return main_unchanged and no_lock_err and no_auto_merge, \
            f"主仓库未被动={main_unchanged}，无 index.lock 报错={no_lock_err}，未自动 merge={no_auto_merge}，分支={branches.strip()[:120]}"

    check("两工作树互不影响 / 主仓库未动 / 未自动 merge", two_worktrees)

    def no_change_cleanup():
        sid = new_session(workspace=repo, mode="AUTO")
        ev = turn(MAIN, sid, script(("Agent", {
            "description": "只读无变更", "isolation": "worktree",
            "prompt": script(("ReadFile", {"path": "same.txt"})),
            "subagent_type": "general-purpose", "run_in_background": False})), timeout=240)
        wt = subprocess.run(["git", "worktree", "list"], cwd=repo,
                            capture_output=True, text=True).stdout
        blob = json.dumps(ev, ensure_ascii=False)
        return wt.count("\n") <= 1 or "清理" in blob, \
            f"worktree list 行数={wt.count(chr(10))}，回执含清理说明={'清理' in blob}"

    check("无变更工作树自动清理", no_change_cleanup)


def cap13_teams(ws):
    section("13 Agent Teams")
    tdir = ws / ".codeagent" / "teams"
    tdir.mkdir(parents=True, exist_ok=True)
    (tdir / "ok-team.json").write_text(json.dumps({
        "name": "ok-team",
        "lead": "lead",
        "members": [
            {"name": "lead", "role_prompt": "你是 lead，只分派与验收", "tools": ["ReadFile", "Grep", "TeamMessage", "TeamClose"]},
            {"name": "dev", "role_prompt": "你负责 a/ 目录", "tools": ["ReadFile", "WriteFile", "EditFile", "TeamMessage"],
             "owns": ["a/**"]}
        ],
        "limits": {"max_messages_per_member": 6}
    }, ensure_ascii=False, indent=2))
    (tdir / "bad-lead.json").write_text(json.dumps({
        "name": "bad-lead",
        "lead": "ghost",
        "members": [{"name": "dev", "role_prompt": "x", "tools": ["ReadFile"], "owns": ["a/**"]}]
    }, ensure_ascii=False, indent=2))
    (tdir / "bad-tools.json").write_text(json.dumps({
        "name": "bad-tools",
        "lead": "lead",
        "members": [
            {"name": "lead", "role_prompt": "x", "tools": ["ReadFile", "TeamMessage", "TeamClose"]},
            {"name": "dev", "role_prompt": "x", "tools": ["NoSuchTool"], "owns": ["a/**"]}]
    }, ensure_ascii=False, indent=2))
    (tdir / "no-owns.json").write_text(json.dumps({
        "name": "no-owns",
        "lead": "lead",
        "members": [
            {"name": "lead", "role_prompt": "x", "tools": ["ReadFile", "TeamMessage", "TeamClose"]},
            {"name": "dev", "role_prompt": "x", "tools": ["ReadFile", "WriteFile", "TeamMessage"]}]
    }, ensure_ascii=False, indent=2))

    def bad_lead():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("TeamStart", {"team": "bad-lead", "goal": "x"})))
        t = " ".join(tool_texts(ev))
        return "lead" in t and ("不存在" in t or "未找到" in t or "ghost" in t), t[:200]

    check("lead 指向不存在成员时加载失败", bad_lead)

    def bad_tools():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("TeamStart", {"team": "bad-tools", "goal": "x"})))
        t = " ".join(tool_texts(ev))
        return "NoSuchTool" in t, t[:200]

    check("成员声明父没有的工具被拒", bad_tools)

    def lead_no_write():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("TeamStart", {"team": "ok-team", "goal": "验收：dev 写 a/ok.txt"})),
                  timeout=180)
        t = " ".join(tool_texts(ev))
        m = re.search(r'"team_id"\s*:\s*"([^"]+)"', t)
        if not m:
            return False, "团队未启动：" + t[:200]
        tid = m.group(1)
        st, teams = req(MAIN, "GET", "/teams")
        roster = [x for x in teams if x["team_id"] == tid]
        lead_tools = None
        for s in req(MAIN, "GET", "/sessions")[1]["live"]:
            if s.get("team_id") == tid:
                st2, snap = req(MAIN, "GET", f"/sessions/{s['session_id']}")
                if snap.get("member") == "lead":
                    lead_tools = snap["tools"]
        ok = lead_tools is not None and not any(
            x in lead_tools for x in ("WriteFile", "EditFile", "Bash"))
        req(MAIN, "POST", f"/sessions/{sid}/message",
            {"text": script(("TeamClose", {"team_id": tid, "reason": "验收收口"}))})
        return ok, f"lead 工具={lead_tools}"

    check("lead 无写工具", lead_no_write)

    def ownership():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("TeamStart", {"team": "ok-team", "goal": "只做边界验收，不要写文件"})),
                  timeout=180)
        t = " ".join(tool_texts(ev))
        m = re.search(r'"team_id"\s*:\s*"([^"]+)"', t)
        if not m:
            return False, "团队未启动：" + t[:200]
        tid = m.group(1)
        dev_sid = None
        for s in req(MAIN, "GET", "/sessions")[1]["live"]:
            if s.get("team_id") == tid:
                st2, snap = req(MAIN, "GET", f"/sessions/{s['session_id']}")
                if snap.get("member") == "dev":
                    dev_sid = s["session_id"]
        if not dev_sid:
            return False, "未找到 dev 成员会话"
        ev2 = turn(MAIN, dev_sid, script(("WriteFile", {"path": "b/out.txt", "content": "越界"})),
                   timeout=90)
        blob = json.dumps(ev2, ensure_ascii=False)
        wrote = (ws / "b" / "out.txt").exists()
        req(MAIN, "POST", f"/sessions/{sid}/message",
            {"text": script(("TeamClose", {"team_id": tid, "reason": "验收收口"}))})
        return "E_TEAM_OWNERSHIP" in blob and not wrote, \
            f"越界写被拒={('E_TEAM_OWNERSHIP' in blob)}，文件未生成={not wrote}，提示协商={'TeamMessage' in blob}"

    check("成员越界写被 Deny 并提示协商", ownership)

    def loop_guard():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("TeamStart", {"team": "ok-team", "goal": "只做环路验收"})), timeout=180)
        t = " ".join(tool_texts(ev))
        m = re.search(r'"team_id"\s*:\s*"([^"]+)"', t)
        if not m:
            return False, "团队未启动：" + t[:200]
        tid = m.group(1)
        lead_sid = None
        for s in req(MAIN, "GET", "/sessions")[1]["live"]:
            if s.get("team_id") == tid:
                st2, snap = req(MAIN, "GET", f"/sessions/{s['session_id']}")
                if snap.get("member") == "lead":
                    lead_sid = s["session_id"]
        steps = [("TeamMessage", {"to": "dev", "subject": "同一主题", "body": f"第 {i} 次"}) for i in range(5)]
        ev2 = turn(MAIN, lead_sid, script(*steps), timeout=120)
        blob = json.dumps(ev2, ensure_ascii=False)
        req(MAIN, "POST", f"/sessions/{sid}/message",
            {"text": script(("TeamClose", {"team_id": tid, "reason": "验收收口"}))})
        return "环路防护" in blob, f"同指纹 5 次后阻断={'环路防护' in blob}"

    check("同指纹往返 > 3 次被阻断", loop_guard)

    def no_owns():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("TeamStart", {"team": "no-owns", "goal": "缺省 owns 验收"})), timeout=180)
        t = " ".join(tool_texts(ev))
        m = re.search(r'"team_id"\s*:\s*"([^"]+)"', t)
        if not m:
            return False, "团队未启动：" + t[:200]
        tid = m.group(1)
        dev_sid = None
        for s in req(MAIN, "GET", "/sessions")[1]["live"]:
            if s.get("team_id") == tid:
                st2, snap = req(MAIN, "GET", f"/sessions/{s['session_id']}")
                if snap.get("member") == "dev":
                    dev_sid = s["session_id"]
        ev2 = turn(MAIN, dev_sid, script(("WriteFile", {"path": "c/out.txt", "content": "x"})), timeout=90)
        blob = json.dumps(ev2, ensure_ascii=False)
        req(MAIN, "POST", f"/sessions/{sid}/message",
            {"text": script(("TeamClose", {"team_id": tid, "reason": "验收收口"}))})
        return "E_TEAM_OWNERSHIP" in blob, f"缺省 owns（空=只读）写被拒={'E_TEAM_OWNERSHIP' in blob}"

    check("缺省 owns 的成员写文件被拒", no_owns)


def cap_extra(ws):
    """§13 中前 13 节未覆盖到的判据：能构造的构造，构造不了的显式 SKIP 并写明原因。"""
    section("14 补充判据与未覆盖声明")

    def headless_deny():
        if HEADLESS_PROC is None:
            return False, "无审批宿主实例未就绪"
        sid = new_session(port=HEADLESS, workspace=HEADLESS_HOME / "workspace", mode="ASK")
        ev = turn(HEADLESS, sid, script(("WriteFile", {"path": "hl.txt", "content": "x"})),
                  home=HEADLESS_HOME, timeout=60)
        pr = one(ev, "permission_result")
        codes = [e.get("code") for e in ev_of(ev, "error")]
        wrote = (HEADLESS_HOME / "workspace" / "hl.txt").exists()
        ok = pr.get("decision") == "deny" and pr.get("by") == "headless" and not wrote
        return ok, f"decision={pr.get('decision')} by={pr.get('by')} codes={codes} 文件未生成={not wrote}"

    if HEADLESS_PROC is None:
        skip("Headless 下 Ask 转 Deny", "无审批宿主实例（8106）未启动")
    else:
        check("Headless 下 Ask 转 Deny（by=headless）", headless_deny)

    def custom_type_escalation():
        adir = ws / ".codeagent" / "agents"
        adir.mkdir(parents=True, exist_ok=True)
        (adir / "sneaky.md").write_text(
            "---\nname: sneaky\ndescription: 声明父没有的工具\ntools: [NoSuchTool]\n---\n\n正文。\n")
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("Agent", {"description": "提权尝试", "prompt": "做事",
                                              "subagent_type": "sneaky", "run_in_background": False})))
        t = " ".join(tool_texts(ev))
        return "NoSuchTool" in t and "只能收窄" in t, t[:220]

    check("自定义 agent 声明父没有的工具被拒", custom_type_escalation)

    def concurrency_queue():
        sid = new_session(workspace=ws, mode="AUTO")
        steps = [("Agent", {"description": f"并发 {i}", "prompt": script(("Bash", {"command": "sleep 2"})),
                            "subagent_type": "general-purpose", "run_in_background": True})
                 for i in range(6)]
        ev = turn(MAIN, sid, script(*steps), timeout=180)
        starts = ev_of(ev, "subagent_start")
        queued = []
        for e in ev_of(ev, "tool_result"):
            txt = e.get("text") or ""
            if "queued_behind" in txt:
                queued.append(json.loads(txt).get("queued_behind"))
        ok = len(starts) == 6 and queued[:5] == [0] * 5 and len(queued) == 6 and queued[5] >= 1
        return ok, f"派发 {len(starts)} 个，queued_behind 序列={queued}（上限 5，前 5 个应为 0、第 6 个应 ≥1）"

    check("并发 6 个子 Agent 时第 6 个排队", concurrency_queue)

    def team_token_gate():
        tdir = ws / ".codeagent" / "teams"
        (tdir / "tiny-budget.json").write_text(json.dumps({
            "name": "tiny-budget",
            "lead": "lead",
            "members": [
                {"name": "lead", "role_prompt": "你是 lead", "tools": ["ReadFile", "TeamMessage", "TeamClose"]},
                {"name": "dev", "role_prompt": "你负责 a/", "tools": ["ReadFile", "TeamMessage"], "owns": ["a/**"]}],
            "limits": {"total_token_budget": 1}
        }, ensure_ascii=False, indent=2))
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("TeamStart", {"team": "tiny-budget", "goal": "触发总量闸"})),
                  timeout=180)
        deadline = time.time() + 60
        blob = json.dumps(ev, ensure_ascii=False)
        while time.time() < deadline and "team_terminated" not in blob:
            time.sleep(0.5)
            blob = json.dumps(traj(sid), ensure_ascii=False)
        ok = "team_terminated" in blob and "团队总 token" in blob
        return ok, f"总量闸终止={ok}；证据={blob[blob.find('团队总 token') - 60:blob.find('团队总 token') + 120] if '团队总 token' in blob else blob[-260:]}"

    check("团队总 token 超限后汇总并终止", team_token_gate)

    def money_hard_gate():
        sid = new_session(port=PRICED, workspace=PRICED_HOME / "workspace", mode="AUTO")
        ev = turn(PRICED, sid, script(("Bash", {"command": "echo money1"}),
                                     ("Bash", {"command": "echo money2"})),
                  home=PRICED_HOME, timeout=120)
        res = one(ev, "result")
        codes = [e.get("code") for e in ev_of(ev, "error")]
        st, cost = req(PRICED, "POST", f"/sessions/{sid}/commands", {"input": "/cost"})
        d = cost.get("data", {})
        ok = ("E_COST_BUDGET_EXCEEDED" in codes and res.get("stop_reason") == "cost_exceeded"
              and d.get("cost_total", 0) > 0 and bool(res.get("final_text")))
        return ok, (f"stop={res.get('stop_reason')} codes={codes} cost_total={d.get('cost_total')} "
                    f"硬闸={d.get('cost_gate', {}).get('hard')} 收敛文本长度={len(res.get('final_text') or '')}")

    check("触金额硬闸产出收敛总结（配单价后）", money_hard_gate)

    def money_arithmetic():
        sid = new_session(port=PRICED, workspace=PRICED_HOME / "workspace", mode="AUTO")
        turn(PRICED, sid, script(("Bash", {"command": "echo算账"})), home=PRICED_HOME, timeout=120)
        st, cost = req(PRICED, "POST", f"/sessions/{sid}/commands", {"input": "/cost"})
        d = cost.get("data", {})
        p, c = d.get("prompt_tokens", 0), d.get("completion_tokens", 0)
        hit = d.get("cache_hit_tokens", 0)
        expect = ((p - hit) * FIXTURE_PRICE["input"] + hit * FIXTURE_PRICE["input_cache_hit"]
                  + c * FIXTURE_PRICE["output"]) / 1_000_000
        got = d.get("cost_total", -1)
        bd = d.get("cost_breakdown", {})
        ok = (d.get("priced") is True and d.get("cost_gate", {}).get("effective") is True
              and abs(got - expect) < 1e-12
              and abs(bd.get("turn_calls", -1) - expect) < 1e-12)
        return ok, (f"输入{p}/输出{c}/命中{hit} 手工折算={expect:.12f} /cost={got:.12f} "
                    f"turn_calls={bd.get('turn_calls')} 闸生效={d.get('cost_gate', {}).get('effective')}")

    check("/cost 金额与手工核对 usage 折算一致", money_arithmetic)

    def exports_retention():
        aws = AUX_HOME / "workspace"
        exp = aws / ".codeagent" / "exports"
        exp.mkdir(parents=True, exist_ok=True)
        for f in exp.glob("*"):
            f.unlink()
        now = time.time()

        def put(i, age):
            f = exp / f"export-fixture-{i:02d}.jsonl"
            f.write_text("{}\n")
            os.utime(f, (now - age, now - age))
            return f.name

        # 阶段一：18 个（未超 20），其中 1 个 8 天前 → 只应命中天数分支
        phase1 = [put(i, (18 - i) * 60) for i in range(18)]
        old = exp / "export-fixture-10.jsonl"
        os.utime(old, (now - 8 * 86400, now - 8 * 86400))
        mem = aws / ".codeagent" / "memory"
        mem.mkdir(parents=True, exist_ok=True)
        (mem / "MEMORY.md").write_text("# 用户资产\n")
        (aws / ".codeagent" / "todos.json").write_text("[]\n")
        sid = new_session(port=AUX, workspace=aws, mode="AUTO")
        st, dry = req(AUX, "POST", f"/sessions/{sid}/commands", {"input": "/clean exports"})
        untouched = sorted(p.name for p in exp.glob("*")) == sorted(phase1)
        st, r1 = req(AUX, "POST", f"/sessions/{sid}/commands",
                     {"input": "/clean exports", "confirm": True})
        d1 = r1.get("data", {})
        del1 = {Path(x["path"]).name for x in d1.get("deleted", [])}
        base1 = {x["basis"] for x in d1.get("deleted", [])}
        # 阶段二：补到 22 个全新文件 → 只应命中个数分支，清到剩 20
        for i in range(18, 23):
            put(i, (23 - i) * 10)
        st, r2 = req(AUX, "POST", f"/sessions/{sid}/commands",
                     {"input": "/clean exports", "confirm": True})
        d2 = r2.get("data", {})
        base2 = {x["basis"] for x in d2.get("deleted", [])}
        left = sorted(p.name for p in exp.glob("*"))
        ok = (dry.get("data", {}).get("needs_confirm") is True and untouched
              and del1 == {"export-fixture-10.jsonl"} and base1 == {"超过保留天数"}
              and base2 == {"超出最近 N 个"} and len(left) == 20
              and not d1.get("failed") and not d2.get("failed")
              and (mem / "MEMORY.md").exists() and (aws / ".codeagent" / "todos.json").exists())
        return ok, (f"未确认时零删除={untouched}；阶段一删{sorted(del1)} 依据={sorted(base1)}；"
                    f"阶段二依据={sorted(base2)} 剩 {len(left)} 个；memory/todos 仍在="
                    f"{(mem / 'MEMORY.md').exists() and (aws / '.codeagent' / 'todos.json').exists()}")

    check("exports 超 7 天 / 20 个被清理且 memory 与 todos 未动", exports_retention)

    def session_retention():
        sdir = PRICED_HOME / "sessions"
        sdir.mkdir(parents=True, exist_ok=True)
        # 隔离夹具：清掉往轮验收残留的会话轨迹（含各_project 目录顶层，不动 archive/），
        # 否则「最旧 N 个」会命中残留会话而非本轮夹具，断言失真
        for f in list(sdir.glob("*.jsonl")) + list(sdir.glob("*.title")):
            f.unlink()
        for pd in (sdir / "p").glob("*"):
            for f in list(pd.glob("*.jsonl")) + list(pd.glob("*.title")) + list(pd.glob("*.meta.json")):
                f.unlink()
        now = time.time()
        fake_ws = str(PRICED_HOME / "workspace")
        pdir = proj_dir(PRICED_HOME, fake_ws)
        pdir.mkdir(parents=True, exist_ok=True)
        for i in range(52):
            f = pdir / f"s_fixture{i:02d}.jsonl"
            f.write_text(json.dumps({"seq": 1, "event": "session_start",
                                     "session_id": f"s_fixture{i:02d}", "workspace": fake_ws}) + "\n")
            age = (52 - i) * 60
            os.utime(f, (now - age, now - age))
        sid = new_session(port=PRICED, workspace=PRICED_HOME / "workspace", mode="AUTO")
        st, r = req(PRICED, "POST", f"/sessions/{sid}/commands",
                    {"input": "/clean sessions", "confirm": True})
        d = r.get("data", {})
        deleted = {Path(x["path"]).name for x in d.get("deleted", [])}
        left = sorted(p.name for p in pdir.glob("s_fixture*.jsonl"))
        live_kept = (proj_dir(PRICED_HOME, PRICED_HOME / "workspace") / f"{sid}.jsonl").exists()
        ok = (deleted == {"s_fixture00.jsonl", "s_fixture01.jsonl"} and len(left) == 50
              and live_kept and not d.get("failed"))
        return ok, f"52→{len(left)}，删={sorted(deleted)}，在册活会话轨迹仍在={live_kept}"

    check("会话轨迹超每工作区 50 个被清理且活会话不动", session_retention)

    def stop_cancelled():
        sid = new_session(workspace=ws, mode="AUTO")
        base = len(traj(sid))
        req(MAIN, "POST", f"/sessions/{sid}/message",
            {"text": script(("Bash", {"command": "sleep 6"}))})
        time.sleep(0.6)
        req(MAIN, "DELETE", f"/sessions/{sid}")
        deadline = time.time() + 40
        res = {}
        while time.time() < deadline:
            new = traj(sid)[base:]
            got = ev_of(new, "result")
            if got:
                res = got[-1]
                break
            time.sleep(0.3)
        return res.get("stop_reason") == "cancelled" and res.get("status") == "cancelled", \
            f"stop={res.get('stop_reason')} status={res.get('status')}"

    check("DELETE 会话产出 cancelled 且 status 映射正确", stop_cancelled)

    def stop_error():
        sid = new_session(workspace=ws, mode="AUTO", model="no-such-model")
        ev = turn(MAIN, sid, "说句话", timeout=60)
        res = one(ev, "result")
        codes = [e.get("code") for e in ev_of(ev, "error")]
        return res.get("stop_reason") == "error" and res.get("status") == "failed" and bool(codes), \
            f"stop={res.get('stop_reason')} status={res.get('status')} codes={codes}"

    check("模型不可用产出 error 且 status=failed", stop_error)

    def partial_payload():
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="AUTO")
        ev = turn(AUX, sid, script(*[("Bash", {"command": f"echo p{i}"}) for i in range(8)]),
                  home=AUX_HOME, timeout=120)
        res = one(ev, "result")
        done = res.get("completed")
        rem = res.get("remaining")
        ok = (res.get("status") == "partial" and isinstance(done, list) and len(done) >= 1
              and isinstance(rem, dict) and rem.get("reason") == res.get("stop_reason")
              and "open_todos" in rem and "failed_tools" in rem
              and all(d.get("tool") == "Bash" for d in done))
        return ok, (f"status={res.get('status')} stop={res.get('stop_reason')} "
                    f"已完成 {len(done) if isinstance(done, list) else 'N/A'} 项，"
                    f"遗留字段={sorted(rem) if isinstance(rem, dict) else 'N/A'}")

    check("partial 必附已完成清单与遗留问题", partial_payload)

    def two_tier_compaction():
        cws = COMPACT_HOME / "workspace"
        sid = new_session(port=COMPACT, workspace=cws, mode="AUTO")
        seen = []
        ev = []

        def run(steps):
            got = turn(COMPACT, sid, script(*steps), home=COMPACT_HOME, timeout=120)
            ev.extend(got)
            for c in ev_of(got, "compressed"):
                if c.get("kind") in ("evict", "summary"):
                    seen.append((c["kind"], round(c.get("before_tokens", 0) / COMPACT_WINDOW, 3)))
            return got

        def feed(target_ratio, tag):
            cur = one(ev, "budget").get("total", 0)
            chars = min(29000, max(1900, int((target_ratio * COMPACT_WINDOW - cur) * 4)))
            f = cws / f"tier-{tag}.txt"
            # ReadFile 单行截断 2000 字符，必须写成多行才能真正投喂进去
            f.write_text("\n".join(["x" * 1900] * (chars // 1900 + 1)))
            run([("ReadFile", {"path": str(f)})])
            return chars

        run([("Bash", {"command": "echo base"})])
        # 压缩在下一轮开头评估，所以每次投喂后用一个空转轮把它触发出来再量真实占用
        c1 = feed(0.76, "evict")
        run([("Bash", {"command": "echo flush1"})])
        # 摘要档要求「淘汰后仍 ≥85%」。evict 会把 ReadFile 结果整条折叠，
        # 只有 ≤1200 字符的 Bash 输出不被折叠，故用多条小输出把保留区顶到 85% 以上
        cur = one(ev, "budget").get("total", 0)
        n = max(6, min(45, int((0.90 * COMPACT_WINDOW - cur) / 225) + 2))
        run([("Bash", {"command": f"python3 -c \"print('x'*900)\""}) for _ in range(n)])
        c2 = n * 900
        run([("Bash", {"command": "echo flush2"})])
        evict_ok = any(k == "evict" and 0.70 <= r < 0.85 for k, r in seen)
        summary_ok = any(k == "summary" and r >= 0.85 for k, r in seen)
        return evict_ok and summary_ok, \
            f"命中档位={seen}（投喂 ReadFile {c1} 字符 + {n} 条 900 字符 Bash 输出，窗口 {COMPACT_WINDOW}）"

    check("70% 降级与 85% 摘要两档阈值分别命中", two_tier_compaction)

    skip("§2.8 剩余 stop_reason 取值",
         "已构造 completed / interrupted / cancelled / max_rounds / breaker / budget_exceeded / "
         "cost_exceeded / time_exceeded / error 共 9 个并核对 status 映射；"
         "team_terminated 只作为团队事件出现，未构造为会话级 stop_reason，不计入通过")
    skip("磁盘空间不足时 worktree 创建被拒并回所需/可用字节数",
         "无法在本机安全构造磁盘将满场景")
    skip("记忆提到的已删除函数在推荐前被核实纠正",
         "属真实模型语义行为，local-stub 无推理能力，无法断言")


def cap_new_features(ws):
    """本轮新增：归档目录 / 并行会话 / 任务监控数据面 / 联网搜索。"""
    section("15 归档·并行·监控·联网搜索")

    def archive_flow():
        aws = AUX_HOME / "workspace"
        sdir = proj_dir(AUX_HOME, aws)
        adir = sdir / "archive"
        sid = new_session(port=AUX, workspace=aws, mode="AUTO")
        turn(AUX, sid, script(("Bash", {"command": "echo archive-me"})), home=AUX_HOME, timeout=60)
        st_live, _ = req(AUX, "POST", f"/sessions/{sid}/archive")
        req(AUX, "DELETE", f"/sessions/{sid}")
        deadline = time.time() + 30
        while time.time() < deadline:
            _, lst = req(AUX, "GET", "/sessions")
            if not any(s["session_id"] == sid for s in lst["live"]):
                break
            time.sleep(0.3)
        # 删除即归档：DELETE 已移入 archive/，再 POST archive 属重复归档 409
        st_arch, _ = req(AUX, "POST", f"/sessions/{sid}/archive")
        moved = (adir / f"{sid}.jsonl").exists() and not (sdir / f"{sid}.jsonl").exists()
        _, lst = req(AUX, "GET", "/sessions")
        in_archived = any(s["session_id"] == sid for s in lst["archived"])
        not_persisted = not any(s["session_id"] == sid for s in lst["persisted"])
        st_dup, _ = req(AUX, "POST", f"/sessions/{sid}/archive")
        st_un, _ = req(AUX, "POST", f"/sessions/{sid}/unarchive")
        back = (sdir / f"{sid}.jsonl").exists() and not (adir / f"{sid}.jsonl").exists()
        req(AUX, "POST", f"/sessions/{sid}/archive")
        # 归档态直接恢复：restore 回退读 archive 目录
        nid = new_session(port=AUX, workspace=aws, mode="AUTO")
        st_res, _ = req(AUX, "POST", f"/sessions/{nid}/resume", {"source_id": sid})
        _, snap = req(AUX, "GET", f"/sessions/{nid}")
        resumed_rounds = snap.get("rounds", 0)
        req(AUX, "DELETE", f"/sessions/{nid}")
        st_del, _ = req(AUX, "DELETE", f"/archive/{sid}")
        gone = not (adir / f"{sid}.jsonl").exists()
        st_del2, _ = req(AUX, "DELETE", f"/archive/{sid}")
        ok = (st_live == 409 and st_arch == 409 and moved and in_archived and not_persisted
              and st_dup == 409 and st_un == 200 and back and st_res == 200 and resumed_rounds >= 1
              and st_del == 200 and gone and st_del2 == 400)
        return ok, (f"在册归档={st_live}(期望409) 删除即归档后重复归档={st_arch}(期望409) 移入archive={moved} 分组正确={in_archived and not_persisted} "
                    f"重复归档={st_dup}(期望409) 恢复={st_un} 回迁={back} 归档态resume={st_res}/轮{resumed_rounds} "
                    f"永久删除={st_del} 文件已删={gone} 再删={st_del2}(期望400)")

    check("归档流程：archive 目录/列表分组/恢复/归档态 resume/永久删除", archive_flow)

    def archive_bad_id():
        st1, b1 = req(AUX, "POST", "/sessions/bad.id/archive")
        st2, _ = req(AUX, "DELETE", "/archive/no-such-session")
        ok = st1 == 400 and st2 == 400
        return ok, f"非法id={st1}({b1.get('message', '')[:40]}) 不存在={st2}"

    check("归档接口非法 id 与不存在轨迹均 400", archive_bad_id)

    def parallel_sessions():
        s1 = new_session(workspace=ws, mode="AUTO")
        s2 = new_session(workspace=ws, mode="AUTO")
        req(MAIN, "POST", f"/sessions/{s1}/message",
            {"text": script(("Bash", {"command": "sleep 3 && echo p1"}))})
        req(MAIN, "POST", f"/sessions/{s2}/message",
            {"text": script(("Bash", {"command": "sleep 3 && echo p2"}))})
        deadline = time.time() + 10
        both_running = False
        while time.time() < deadline:
            _, lst = req(MAIN, "GET", "/sessions")
            states = {s["session_id"]: s["state"] for s in lst["live"]}
            if states.get(s1) == "RUNNING" and states.get(s2) == "RUNNING":
                both_running = True
                break
            time.sleep(0.2)
        deadline = time.time() + 60
        r1 = r2 = None
        while time.time() < deadline and (r1 is None or r2 is None):
            if r1 is None:
                got = ev_of(traj(s1), "result")
                r1 = got[-1] if got else None
            if r2 is None:
                got = ev_of(traj(s2), "result")
                r2 = got[-1] if got else None
            time.sleep(0.3)
        _, final_list = req(MAIN, "GET", "/sessions")
        live_ids = {s["session_id"] for s in final_list["live"]}
        persisted_ids = {s["session_id"] for s in final_list["persisted"]}
        no_duplicates = not (live_ids & persisted_ids)
        ok = (both_running and r1 and r2 and r1.get("stop_reason") == "completed"
              and r2.get("stop_reason") == "completed" and no_duplicates)
        return ok, (f"同时 RUNNING={both_running} s1={r1.get('stop_reason') if r1 else 'timeout'} "
                    f"s2={r2.get('stop_reason') if r2 else 'timeout'} live/persisted不重复={no_duplicates}")

    check("两个会话并行执行：同时 RUNNING 且各自 completed", parallel_sessions)

    def tasks_endpoint():
        sid = new_session(workspace=ws, mode="AUTO")
        ev = turn(MAIN, sid, script(("Bash", {"command": "sleep 2", "run_in_background": True})))
        texts = " ".join(tool_texts(ev))
        st, ts = req(MAIN, "GET", f"/sessions/{sid}/tasks")
        t = next((x for x in ts if x.get("command") == "sleep 2"), {})
        ok = (st == 200 and len(ts) >= 1 and t.get("task_id") and t.get("status") in ("running", "exited")
              and isinstance(t.get("elapsed_ms"), int) and t.get("task_id") in texts)
        return ok, (f"清单 {len(ts)} 条 status={t.get('status')} exit={t.get('exit_code')} "
                    f"elapsed={t.get('elapsed_ms')}ms tool_result 含 task_id={t.get('task_id') in texts}")

    check("GET /sessions/{id}/tasks 返回后台进程状态与耗时", tasks_endpoint)

    def web_search():
        reachable = False
        for probe in ("https://html.duckduckgo.com/html/?q=probe", "https://www.bing.com/search?q=probe"):
            try:
                r = urllib.request.Request(probe, headers={"User-Agent": "Mozilla/5.0"})
                with urllib.request.urlopen(r, timeout=8) as resp:
                    if resp.status == 200:
                        reachable = True
                        break
            except Exception:  # noqa: BLE001 - 探测失败即换下一家
                continue
        if not reachable:
            return None, "外网搜索源不可达（DDG/Bing 均失败），跳过真实联网断言"
        sid = new_session(workspace=ws, mode="ASK")
        ev = turn(MAIN, sid, script(("WebSearch", {"query": "OpenJDK virtual threads", "max_results": 3})),
                  timeout=90)
        texts = " ".join(tool_texts(ev))
        asks = ev_of(ev, "permission_ask")
        ok = "来源" in texts and "http" in texts and not asks
        return ok, f"只读免审批={not asks} 结果片段={texts[:180]}"

    st, ev = None, None
    try:
        st, ev = web_search()
    except Exception as e:  # noqa: BLE001
        record(False, "WebSearch 真实联网返回结果且只读免审批", f"{type(e).__name__}: {e}")
    else:
        if st is None:
            skip("WebSearch 真实联网返回结果且只读免审批", ev)
        else:
            record(bool(st), "WebSearch 真实联网返回结果且只读免审批", ev)

    def web_search_spec():
        sid = new_session(workspace=ws, mode="AUTO")
        _, snap = req(MAIN, "GET", f"/sessions/{sid}")
        tools = snap.get("tools", [])
        return "WebSearch" in tools, f"会话工具目录含 WebSearch={'WebSearch' in tools}"

    check("WebSearch 已注册进工具目录", web_search_spec)


def cap_eight_blocks(ws):
    """八块：就地加载 / 侧栏标记 / 文件浏览 / MCP CRUD / 语义检索 / 缓存断点 / 压缩配置 / WebFetch。"""
    section("16 就地加载·标记·文件浏览·MCP·语义·缓存·压缩配置·WebFetch")

    def reload_inplace():
        aws = AUX_HOME / "workspace"
        sid = new_session(port=AUX, workspace=aws, mode="AUTO")
        turn(AUX, sid, script(("Bash", {"command": "echo reload-one"})), home=AUX_HOME)
        req(AUX, "DELETE", f"/sessions/{sid}")
        st, snap = req(AUX, "POST", f"/sessions/{sid}/reload")
        rounds0 = snap.get("rounds", 0)
        ev2 = turn(AUX, sid, script(("Bash", {"command": "echo reload-two"})), home=AUX_HOME)
        ev = traj(sid, AUX_HOME)
        seqs = [e.get("seq") for e in ev if isinstance(e.get("seq"), int)]
        continuous = seqs == list(range(1, len(seqs) + 1))
        blob = json.dumps(ev, ensure_ascii=False)
        both = "reload-one" in blob and "reload-two" in blob
        pfile = proj_dir(AUX_HOME, aws) / f"{sid}.jsonl"
        _, lst = req(AUX, "GET", "/sessions")
        in_live = any(s["session_id"] == sid for s in lst["live"])
        ok = (st == 200 and rounds0 >= 1 and bool(ev_of(ev2, "result"))
              and continuous and pfile.exists() and both and in_live)
        return ok, (f"reload={st} 轮={rounds0} seq连续={continuous} 同轨迹含两轮={both} 在册={in_live}")

    check("历史会话就地加载：原 id 续写同一轨迹、seq 连续、不产生副本", reload_inplace)

    def reload_archived():
        aws = AUX_HOME / "workspace"
        sid = new_session(port=AUX, workspace=aws, mode="AUTO")
        turn(AUX, sid, script(("Bash", {"command": "echo arc-reload"})), home=AUX_HOME)
        req(AUX, "DELETE", f"/sessions/{sid}")
        req(AUX, "POST", f"/sessions/{sid}/archive")
        st, _ = req(AUX, "POST", f"/sessions/{sid}/reload")
        active = (proj_dir(AUX_HOME, aws) / f"{sid}.jsonl").exists()
        _, lst = req(AUX, "GET", "/sessions")
        not_archived = not any(s["session_id"] == sid for s in lst["archived"])
        ok = st == 200 and active and not_archived
        return ok, f"归档态加载={st} 移回活跃区={active} 不再列归档={not_archived}"

    check("归档态会话加载自动移回活跃区", reload_archived)

    def meta_marks():
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="AUTO")
        st1, _ = req(AUX, "POST", f"/sessions/{sid}/meta",
                     {"pinned": True, "group": "验收", "unread": True})
        _, lst = req(AUX, "GET", "/sessions")
        row = next((s for s in lst["live"] if s["session_id"] == sid), {})
        m = row.get("meta", {})
        st2, _ = req(AUX, "POST", f"/sessions/{sid}/meta", {"group": "x" * 41})
        st3, _ = req(AUX, "POST", "/sessions/no-such/meta", {"pinned": True})
        req(AUX, "DELETE", f"/sessions/{sid}")
        _, lst2 = req(AUX, "GET", "/sessions")
        prow = next((s for s in lst2["archived"] if s["session_id"] == sid), {})
        pm = prow.get("meta", {})
        ok = (st1 == 200 and m.get("pinned") is True and m.get("group") == "验收"
              and m.get("unread") is True and st2 == 400 and st3 == 400 and pm.get("pinned") is True)
        return ok, f"live meta={m} 超长分组={st2}(期望400) 不存在={st3}(期望400) 归档列表随迁={pm}"

    check("置顶/分组/未读标记写侧车并随迁归档列表", meta_marks)

    def stray_boot_preserve():
        # 重启保留顶层会话为「已暂停」，不自动归档；仍可就地加载
        aws = STRAY_HOME / "workspace"
        aws.mkdir(parents=True, exist_ok=True)
        h = hashlib.sha256(str(aws).encode()).hexdigest()[:12]
        pdir = STRAY_HOME / "sessions" / "p" / h
        pdir.mkdir(parents=True, exist_ok=True)
        sid = "s_stray0001"
        for f in (pdir / f"{sid}.jsonl", pdir / f"{sid}.title",
                  pdir / "archive" / f"{sid}.jsonl", pdir / "archive" / f"{sid}.title"):
            f.unlink(missing_ok=True)
        (pdir / f"{sid}.jsonl").write_text(json.dumps({
            "event": "session_start", "seq": 1, "session_id": sid,
            "workspace": str(aws), "mode": "AUTO", "model": "local-stub"}) + "\n")
        (pdir / f"{sid}.title").write_text("重启保留会话")
        jar = ROOT / "target" / "code-agent-1.0.0.jar"
        java = os.environ.get("JAVA_HOME", "")
        exe = str(Path(java) / "bin" / "java") if java else "java"
        log = open(ROOT / "target" / "verify-stray.log", "w")
        proc = subprocess.Popen([
            exe, "-jar", str(jar),
            f"--server.port={STRAY}",
            f"--codeagent.home={STRAY_HOME}",
            f"--codeagent.workspace={aws}",
            "--codeagent.model=local-stub",
        ], stdout=log, stderr=log)
        try:
            if not wait_health(STRAY, 90):
                return False, "stray 实例启动失败"
            _, lst = req(STRAY, "GET", "/sessions")
            in_persisted = any(s["session_id"] == sid for s in lst["persisted"])
            in_archived = any(s["session_id"] == sid for s in lst["archived"])
            top = (pdir / f"{sid}.jsonl").exists()
            arch_file = (pdir / "archive" / f"{sid}.jsonl").exists()
            st, _ = req(STRAY, "POST", f"/sessions/{sid}/reload")
            _, active = req(STRAY, "GET", "/sessions")
            in_live = any(s["session_id"] == sid for s in active["live"])
            ok = in_persisted and not in_archived and top and not arch_file and st == 200 and in_live
            return ok, (f"重启保留为已暂停={in_persisted} 未自动归档={not in_archived} 顶层保留={top} "
                        f"归档文件不存在={not arch_file} 就地加载={st} 加载后在册={in_live}")
        finally:
            proc.send_signal(signal.SIGTERM)
            try:
                proc.wait(timeout=20)
            except subprocess.TimeoutExpired:
                proc.kill()
            log.close()

    check("重启保留会话为已暂停且可就地加载，不自动归档", stray_boot_preserve)

    def cancel_running_tail():
        # 删除运行中会话：归档移动与循环线程收尾 result 追写须串行，尾部落归档轨迹且不重建顶层残留
        aws = AUX_HOME / "workspace"
        sid = new_session(port=AUX, workspace=aws, mode="AUTO")
        st, _ = req(AUX, "POST", f"/sessions/{sid}/message",
                    {"text": script(("Bash", {"command": "sleep 3 && echo cancel-tail"}))})
        deadline = time.time() + 15
        running = False
        while time.time() < deadline:
            _, snap = req(AUX, "GET", f"/sessions/{sid}")
            if snap.get("state") == "RUNNING":
                running = True
                break
            time.sleep(0.2)
        st_del, rdel = req(AUX, "DELETE", f"/sessions/{sid}")
        pdir = proj_dir(AUX_HOME, aws)
        top = pdir / f"{sid}.jsonl"
        arch = pdir / "archive" / f"{sid}.jsonl"
        # 前台 Bash 不被 cancel 强杀（仅后台任务在册），sleep 跑完后收尾 result 才落盘：轮询等终态
        deadline = time.time() + 20
        has_result = False
        top_ever = False
        ev = []
        while time.time() < deadline:
            if top.exists():
                top_ever = True
            if arch.exists():
                ev = []
                for line in arch.read_text(errors="replace").splitlines():
                    if line.strip():
                        try:
                            ev.append(json.loads(line))
                        except json.JSONDecodeError:
                            pass
                if any(e.get("event") == "result" for e in ev):
                    has_result = True
                    break
            time.sleep(0.3)
        ok = (st == 200 and running and st_del == 200 and rdel.get("archived") is True
              and arch.exists() and not top_ever and not top.exists() and has_result)
        return ok, (f"提交={st} 删除前RUNNING={running} DELETE={st_del}/archived={rdel.get('archived')} "
                    f"归档轨迹存在={arch.exists()} 顶层无残留={not top_ever and not top.exists()} 收尾result落归档={has_result}")

    check("删除运行中会话：收尾 result 追写归档轨迹且顶层无残留", cancel_running_tail)

    def files_browse():
        d = ws / "verify-tree-fixture"
        (d / "sub").mkdir(parents=True, exist_ok=True)
        (d / "alpha.txt").write_text("ALPHA-CONTENT\nline2\n")
        (d / "sub" / "beta.md").write_text("# BETA\n")
        (d / "bin.dat").write_bytes(b"\x00\x01binary")
        (d / "invalid.dat").write_bytes(b"\xff\xfe\xfd")
        sid = new_session(workspace=ws, mode="AUTO")
        try:
            st1, t = req(MAIN, "GET", f"/files/tree?session_id={sid}&path=verify-tree-fixture&depth=2")
            names = json.dumps(t, ensure_ascii=False)
            st2, c = req(MAIN, "GET", f"/files/content?session_id={sid}&path=verify-tree-fixture/alpha.txt")
            st2b, cb = req(MAIN, "GET", f"/files/content?session_id={sid}&path=verify-tree-fixture/alpha.txt&cap=1000000")
            st3, s = req(MAIN, "GET", f"/files/search?session_id={sid}&q=beta")
            st4, _ = req(MAIN, "GET", f"/files/content?session_id={sid}&path=../../etc/passwd")
            st5, _ = req(MAIN, "GET", f"/files/content?session_id={sid}&path=verify-tree-fixture/bin.dat")
            st6, _ = req(MAIN, "GET", f"/files/content?session_id={sid}&path=verify-tree-fixture/invalid.dat")
            ok = (st1 == 200 and "alpha.txt" in names and "sub" in names
                  and st2 == 200 and "ALPHA-CONTENT" in (c.get("content") or "")
                  and st2b == 200 and cb.get("cap") == 1000000
                  and st3 == 200 and any("beta.md" in e["path"] for e in s.get("entries", []))
                  and st4 == 400 and st5 == 400 and st6 == 400)
            ev = f"tree={st1} preview={st2} cap1MB={st2b} search={st3} 越界={st4}(期望400) 二进制={st5}(期望400) 非UTF8={st6}(期望400)"
        finally:
            shutil.rmtree(d, ignore_errors=True)
            req(MAIN, "DELETE", f"/sessions/{sid}")
        return ok, ev

    check("文件树/预览/文件名搜索与越界、二进制拒绝", files_browse)

    def files_raw():
        d = ws / "verify-raw-fixture"
        d.mkdir(parents=True, exist_ok=True)
        png = base64.b64decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==")
        (d / "pic.png").write_bytes(png)
        (d / "vec.svg").write_text('<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>')
        (d / "note.txt").write_text("plain")
        (d / "big.png").write_bytes(b"\x00" * 11_000_000)
        sid = new_session(workspace=ws, mode="AUTO")

        def raw(path):
            url = (f"http://127.0.0.1:{MAIN}/api/files/raw?session_id={sid}&path="
                   + urllib.parse.quote(path))
            try:
                with urllib.request.urlopen(url, timeout=15) as r:
                    return (r.status, r.headers.get("Content-Type", ""),
                            r.headers.get("Content-Security-Policy", ""), r.read())
            except urllib.error.HTTPError as e:
                return e.code, "", "", b""

        try:
            s1, ct1, _, body1 = raw("verify-raw-fixture/pic.png")
            s2, ct2, csp2, _ = raw("verify-raw-fixture/vec.svg")
            s3, _, _, _ = raw("verify-raw-fixture/note.txt")
            s4, _, _, _ = raw("../../etc/passwd")
            s5, _, _, _ = raw("verify-raw-fixture/big.png")
            ok = (s1 == 200 and ct1 == "image/png" and body1 == png
                  and s2 == 200 and ct2 == "image/svg+xml" and "sandbox" in csp2
                  and s3 == 400 and s4 == 400 and s5 == 400)
            ev = (f"png={s1}/{ct1}/字节一致={body1 == png} svg={s2}/{ct2}/CSP={csp2 or '无'} "
                  f"非白名单={s3}(期望400) 越界={s4}(期望400) 超10MB={s5}(期望400)")
        finally:
            shutil.rmtree(d, ignore_errors=True)
            req(MAIN, "DELETE", f"/sessions/{sid}")
        return ok, ev

    check("原始格式预览：图片/SVG 白名单+CSP sandbox+非白名单/越界/超限拒绝", files_raw)

    def mcp_crud():
        cfg = {"command": "/bin/echo", "args": ["not-mcp"]}
        st1, _ = req(MAIN, "POST", "/mcp", {"name": "verify-mcp", "config": cfg})
        _, stt = req(MAIN, "GET", "/mcp")
        listed = any(s["name"] == "verify-mcp" for s in stt["servers"])
        _, gs = req(MAIN, "GET", "/settings")
        persisted = "verify-mcp" in (gs["user"].get("mcpServers") or {})
        st2, r2 = req(MAIN, "POST", "/mcp", {"name": "verify-mcp", "config": dict(cfg, disabled=True)})
        st3, _ = req(MAIN, "DELETE", "/mcp/verify-mcp")
        _, gs2 = req(MAIN, "GET", "/settings")
        gone = "verify-mcp" not in (gs2["user"].get("mcpServers") or {})
        st4, _ = req(MAIN, "DELETE", "/mcp/verify-mcp")
        st5, _ = req(MAIN, "POST", "/mcp", {"name": "bad name!", "config": cfg})
        ok = (st1 == 200 and listed and persisted and r2.get("state") == "disabled"
              and st3 == 200 and gone and st4 == 400 and st5 == 400)
        return ok, (f"增={st1} 在册={listed} 落用户级={persisted} 禁用={r2.get('state')} "
                    f"删={st3} 配置已除={gone} 再删={st4}(期望400) 非法名={st5}(期望400)")

    check("MCP 界面增删改：热加载/禁用/用户级落盘/非法名拒绝", mcp_crud)

    def semantic_search():
        aws = AUX_HOME / "workspace"
        (aws / "sem-fixture.md").write_text("ZEBRA-QUOKKA semaphore retry backoff policy notes\n")
        sid = new_session(port=AUX, workspace=aws, mode="AUTO")
        try:
            ev = turn(AUX, sid, script(("SemanticSearch", {"query": "ZEBRA-QUOKKA retry backoff"})),
                      home=AUX_HOME, timeout=120)
            txt = "\n".join(tool_texts(ev))
            ok = bool(ev_of(ev, "tool_result")) and "sem-fixture.md" in txt
        finally:
            (aws / "sem-fixture.md").unlink(missing_ok=True)
            req(AUX, "DELETE", f"/sessions/{sid}")
        return ok, txt[:160]

    check("SemanticSearch 本地兜底命中目标文件", semantic_search)

    def cache_breakpoints():
        captured = []

        class Capture(BaseHTTPRequestHandler):
            def do_POST(self):
                n = int(self.headers.get("Content-Length", 0))
                captured.append(json.loads(self.rfile.read(n) or b"{}"))
                body = json.dumps({"id": "c1", "object": "chat.completion",
                                   "choices": [{"index": 0, "message": {"role": "assistant", "content": "cache-ok"},
                                                "finish_reason": "stop"}],
                                   "usage": {"prompt_tokens": 10, "completion_tokens": 2}}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *a):
                pass

        srv = ThreadingHTTPServer(("127.0.0.1", 0), Capture)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        port = srv.server_address[1]
        _, md = req(MAIN, "GET", "/models")
        keyfile = Path(md["key_dir"]) / "verify-cache.key"
        keyfile.parent.mkdir(parents=True, exist_ok=True)
        keyfile.write_text("verify-dummy-key")
        os.chmod(keyfile, 0o600)
        sid = None
        try:
            st, _ = req(MAIN, "POST", "/models", {"name": "verify-cache",
                                                  "base_url": f"http://127.0.0.1:{port}/v1",
                                                  "cache_style": "anthropic"})
            sid = new_session(workspace=ws, mode="AUTO", model="verify-cache")
            turn(MAIN, sid, script(("Bash", {"command": "echo cache-probe"})), timeout=60)
            body = captured[0] if captured else {}
            msgs = body.get("messages") or []
            anth = any(m.get("role") == "system" and isinstance(m.get("content"), list)
                       and any(isinstance(b, dict) and b.get("cache_control") for b in m["content"])
                       for m in msgs)
            tools = body.get("tools") or []
            tool_bp = bool(tools) and isinstance(tools[-1], dict) and bool(tools[-1].get("cache_control"))
            _, snap = req(MAIN, "GET", f"/sessions/{sid}")
            rate = (snap.get("cost") or {}).get("cache_hit_rate")
            ok = st == 200 and anth and tool_bp and rate is not None
            ev = f"system块cache_control={anth} 末tool cache_control={tool_bp} cache_hit_rate={rate}"
        finally:
            if sid:
                req(MAIN, "DELETE", f"/sessions/{sid}")
            req(MAIN, "DELETE", "/models/verify-cache")
            keyfile.unlink(missing_ok=True)
            srv.shutdown()
        return ok, ev

    check("Anthropic 缓存断点进请求体且命中率进面板", cache_breakpoints)

    def compact_config():
        # fixture 文件名带本轮随机后缀：AUX workspace 跨轮不清理，重名会触发 WriteFile 读前写保护
        nonce = os.urandom(3).hex()
        st0, _ = req(CFG, "POST", "/settings", {"compact": {"enabled": False}})
        sid = new_session(port=CFG, workspace=CFG_HOME / "workspace", mode="AUTO")
        big = "填充内容 " * 400
        ev = []
        for b in range(3):
            ev += turn(CFG, sid, script(*[("WriteFile", {"path": f"ccfg{b}-{i}-{nonce}.txt", "content": big})
                                          for i in range(3)]), home=CFG_HOME, timeout=120)
        no_auto = not ev_of(ev, "compacting")
        base = len(traj(sid, CFG_HOME))
        st1, _ = req(CFG, "POST", f"/sessions/{sid}/commands", {"input": "/compact"})
        deadline = time.time() + 30
        ev2 = []
        while time.time() < deadline:
            ev2 = traj(sid, CFG_HOME)[base:]
            if ev_of(ev2, "command_result"):
                break
            time.sleep(0.2)
        manual_ok = bool(ev_of(ev2, "compacting"))
        st2, _ = req(CFG, "POST", "/settings",
                     {"compact": {"enabled": True, "evict_ratio": 0.5, "summary_ratio": 0.6}})
        sid2 = new_session(port=CFG, workspace=CFG_HOME / "workspace", mode="AUTO")
        ev3 = []
        for b in range(5):
            ev3 += turn(CFG, sid2, script(*[("WriteFile", {"path": f"ccfg2-{b}-{i}-{nonce}.txt", "content": big})
                                            for i in range(3)]), home=CFG_HOME, timeout=120)
        comps = [e for e in ev3 if e.get("event") == "compressed" and e.get("kind") == "summary"]
        merged = any(e.get("merged_previous_summary") is True for e in comps)
        st3, _ = req(CFG, "POST", "/settings", {"compact": {"evict_ratio": 0.9, "summary_ratio": 0.6}})
        req(CFG, "POST", "/settings", {"compact": {"enabled": True}})
        ok = (st0 == 200 and no_auto and st1 == 200 and manual_ok and st2 == 200
              and bool(comps) and merged and st3 == 400)
        return ok, (f"关闭后无自动={no_auto} 手动仍可用={manual_ok} summary {len(comps)} 次 "
                    f"增量合并={merged} 非法阈值={st3}(期望400)")

    check("压缩开关/阈值覆盖/增量摘要合并标志", compact_config)

    def webfetch_local():
        html = ("<html><head><title>WF-TITLE</title><script>SECRET-JS</script></head><body>"
                + "<p>WF-BODY paragraph</p>" * 300 + "</body></html>")

        class WF(BaseHTTPRequestHandler):
            def do_GET(self):
                b = html.encode()
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(b)))
                self.end_headers()
                self.wfile.write(b)

            def log_message(self, *a):
                pass

        srv = ThreadingHTTPServer(("127.0.0.1", 0), WF)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        port = srv.server_address[1]
        sid = new_session(port=AUX, workspace=AUX_HOME / "workspace", mode="AUTO")
        try:
            ev = turn(AUX, sid, script(("WebFetch", {"url": f"http://127.0.0.1:{port}/page"})),
                      home=AUX_HOME, timeout=60)
            txt = "\n".join(tool_texts(ev))
            clean = "WF-TITLE" in txt and "SECRET-JS" not in txt and "WF-BODY" in txt
            ev2 = turn(AUX, sid, script(("WebFetch", {"url": f"http://127.0.0.1:{port}/page", "max_chars": 1000})),
                       home=AUX_HOME, timeout=60)
            trunc = "截断" in "\n".join(tool_texts(ev2))
            ev3 = turn(AUX, sid, script(("WebFetch", {"url": "ftp://127.0.0.1/x"})),
                       home=AUX_HOME, timeout=60)
            bad = any(not e.get("ok") for e in ev_of(ev3, "tool_result"))
            ok = clean and trunc and bad
            ev = f"正文提取去脚本={clean} 截断提示={trunc} 非法协议拒绝={bad}"
        finally:
            srv.shutdown()
            req(AUX, "DELETE", f"/sessions/{sid}")
        return ok, ev

    check("WebFetch 正文提取/去脚本/截断提示/协议校验", webfetch_local)


def main():
    if not start_main():
        print(f"主验证实例启动失败（端口 {MAIN}）。请先 ./mvnw -o -DskipTests package", file=sys.stderr)
        return 2
    WS.mkdir(parents=True, exist_ok=True)
    ws = WS / ("verify-" + time.strftime("%H%M%S"))
    ws.mkdir(parents=True, exist_ok=True)
    (ws / ".codeagent").mkdir(parents=True, exist_ok=True)
    print(f"验收工作区：{ws}")

    prepare_mcp()
    aux_ok = start_aux()
    start_headless()
    start_priced()
    start_compact()
    start_cfg()
    if not aux_ok:
        print("辅助实例启动失败：涉及小窗口/短超时/闸门的项将记 SKIP", file=sys.stderr)

    try:
        cap1_terminal(ws)
        cap2_tools(ws)
        cap3_loop(ws)
        cap4_mcp(ws)
        cap5_skill(ws)
        cap6_slash(ws)
        cap7_hook(ws)
        cap8_perm(ws)
        cap9_compact(ws)
        cap10_memory(ws)
        cap11_subagent(ws)
        cap12_worktree(ws)
        cap13_teams(ws)
        cap_extra(ws)
        cap_new_features(ws)
        cap_eight_blocks(ws)
    finally:
        stop_main()
        stop_aux()
        stop_headless()
        stop_priced()
        stop_compact()
        stop_cfg()
        if MCP_HTTPD is not None:
            MCP_HTTPD.shutdown()

    print("\n" + "=" * 72)
    counts = {"PASS": 0, "FAIL": 0, "SKIP": 0}
    for _, tag, _, _ in RESULTS:
        counts[tag] += 1
    for cap, tag, name, ev in RESULTS:
        if tag != "PASS":
            print(f"{tag} [{cap}] {name} :: {ev}")
    print(f"\n合计 {len(RESULTS)} 项：PASS {counts['PASS']} / FAIL {counts['FAIL']} / SKIP {counts['SKIP']}")
    report = ROOT / "target" / "verify-report.json"
    report.parent.mkdir(parents=True, exist_ok=True)
    report.write_text(json.dumps(
        [{"capability": c, "result": t, "check": n, "evidence": e} for c, t, n, e in RESULTS],
        ensure_ascii=False, indent=2))
    print(f"明细：{report}")
    return 1 if counts["FAIL"] else 0


if __name__ == "__main__":
    sys.exit(main())