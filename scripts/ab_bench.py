#!/usr/bin/env python3
"""A/B 评测基线：同一批真实任务分别用不同模型跑，产出可对比的通过率/工具数/轮次/token/耗时。

两类任务：
  locate —— 在真实仓库里只读定位（READ_ONLY），检查必须出现的文件、工具预算、零写操作、仓库零改动；
  edit   —— 临时 fixture 仓库里改代码，跑编译/单测命令验证行为。

用法（后端已在 8104 运行时，模型需在设置里配好 Key）：
    python3 scripts/ab_bench.py --models auto,deepseek-v4-pro
    python3 scripts/ab_bench.py --models auto --suite locate --tasks model,compact
    python3 scripts/ab_bench.py --smoke          # 需 --base 指向 local-stub 实例，验证链路
报告落 target/ab-bench/<时间戳>.json 与 latest.md，退出码非 0 表示有任务未通过。
"""
import argparse
import json
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT_DIR = ROOT / "target" / "ab-bench"

# ------------------------------------------------------------------ 定位任务
# mentions 全部要在事件流里出现（工具调用参数/结果/最终答复都算）；不要求顺序。
LOCATE_TASKS = [
    {"id": "route-model", "prompt": "这个项目里由哪个类决定本轮用哪个模型、强模型怎么选出来？给出文件路径和关键方法名，只做只读定位。",
     "mentions": ["ModelRouter.java", "ModelCatalog.java"]},
    {"id": "agent-loop", "prompt": "主循环一轮从调用模型到执行工具、再到判定收敛，入口在哪个文件？只做只读定位，给出文件路径。",
     "mentions": ["AgentLoop.java"]},
    {"id": "session-state", "prompt": "会话级状态（队列、审批、子任务、成本计数）集中定义在哪个文件？给出路径。",
     "mentions": ["AgentSession.java"]},
    {"id": "sse", "prompt": "前端订阅的 SSE 事件是从哪个类推给客户端的？给出文件路径和推送入口。",
     "mentions": ["SseHub.java"]},
    {"id": "persistence", "prompt": "会话轨迹落盘与恢复读写在哪个文件？给出路径。",
     "mentions": ["SessionStore.java"]},
    {"id": "permission", "prompt": "危险命令（如 rm -rf、force push）的权限判定链在哪个文件？给出路径。",
     "mentions": ["PermissionChain.java"]},
    {"id": "approval-timeout", "prompt": "审批超时后按拒绝处理，这段宿主逻辑在哪个文件？给出路径。",
     "mentions": ["SessionApprovalHost.java"]},
    {"id": "compact", "prompt": "上下文压缩（淘汰/摘要）的策略实现在哪个文件？给出路径。",
     "mentions": ["ContextManager.java"]},
    {"id": "budget", "prompt": "上下文预算按 system/tools/messages 等分项统计，定义在哪个文件？给出路径。",
     "mentions": ["BudgetBreakdown.java"]},
    {"id": "cost", "prompt": "本轮成本如何按 token 单价折算并累计？给出涉及的文件路径。",
     "mentions": ["CostAccountant.java", "PricingTable.java"]},
    {"id": "subagent", "prompt": "子 Agent 的派发、并发槽位与结果汇总在哪个文件？给出路径。",
     "mentions": ["SubAgentRunner.java"]},
    {"id": "worktree", "prompt": "隔离会话的 git worktree 创建与清理在哪个文件？给出路径。",
     "mentions": ["WorktreeManager.java"]},
    {"id": "mcp", "prompt": "MCP server 的连接、工具懒加载与 mcp_call 转发在哪个文件？给出路径。",
     "mentions": ["McpManager.java"]},
    {"id": "skills", "prompt": "技能（SKILL.md）的发现与加载分级在哪个文件？给出路径。",
     "mentions": ["SkillsLoader.java"]},
    {"id": "memory", "prompt": "记忆条目如何落盘并在新会话注入系统提示？给出文件路径。",
     "mentions": ["MemoryService.java"]},
    {"id": "slash", "prompt": "内置斜杠命令（/mode、/cost、/compact 等）的实现聚集在哪个文件？给出路径。",
     "mentions": ["BuiltinCommands.java"]},
    {"id": "vector-index", "prompt": "向量索引如何分块、增量刷新与持久化？给出文件路径。",
     "mentions": ["VectorIndex.java", "LocalTfidfEmbedder.java"]},
    {"id": "file-index", "prompt": "文件清单索引（TTL 缓存、目录树、文件名搜索）在哪个文件？给出路径。",
     "mentions": ["FileIndex.java"]},
    {"id": "symbol-index", "prompt": "按类名/方法名定位定义与引用的符号索引在哪个文件？给出路径。",
     "mentions": ["SymbolIndex.java"]},
    {"id": "team", "prompt": "多成员团队的启动、消息路由与终止条件在哪个文件？给出路径。",
     "mentions": ["TeamRunner.java"]},
    {"id": "prompts", "prompt": "系统提示词 BASE 段与收尾轮约束集中定义在哪个文件？给出路径。",
     "mentions": ["SystemPrompts.java"]},
    {"id": "hooks", "prompt": "PreToolUse/PostToolUse Hook 的执行与超时放行在哪个文件？给出路径。",
     "mentions": ["HookBus.java"]},
    {"id": "checkpoint", "prompt": "每轮文件改动快照与回滚实现在哪个文件？给出路径。",
     "mentions": ["CheckpointService.java"]},
    {"id": "api", "prompt": "HTTP/SSE 会话接口（会话、消息、审批）与模型配置接口的控制器分别在哪个文件？给出路径。",
     "mentions": ["SessionController.java", "SettingsController.java"]},
    {"id": "sandbox", "prompt": "Bash 命令沙箱在哪实现、macOS 用什么系统后端？给出文件路径。",
     "mentions": ["CommandSandbox.java"]},
    {"id": "metrics", "prompt": "进程内结构化指标注册表与 /api/metrics 暴露实现在哪两个文件？给出路径。",
     "mentions": ["MetricsRegistry.java", "MetricsController.java"]},
    {"id": "memory-api", "prompt": "记忆治理的 REST 接口与设置页的记忆管理前端分别在哪两个文件？给出路径。",
     "mentions": ["MemoryController.java", "settings.js"]},
    {"id": "compaction-planner", "prompt": "上下文压缩阈值配置与淘汰/摘要规划器在哪个文件？给出路径。",
     "mentions": ["CompactionPlanner.java", "CompactSettings.java"]},
    {"id": "rerank", "prompt": "语义检索结果在 RRF 融合之后的本地 rerank 特征加权实现在哪个文件？给出路径。",
     "mentions": ["LocalReranker.java", "SemanticSearchTool.java"]},
    {"id": "watcher", "prompt": "用 WatchService 监听工作区文件变化、让索引增量失效的实现在哪个文件？给出路径。",
     "mentions": ["WorkspaceWatcher.java"]},
    {"id": "settings-store", "prompt": "用户级/项目级分段 settings 的读写存储实现在哪个文件？给出路径。",
     "mentions": ["SettingsStore.java"]},
    {"id": "model-catalog", "prompt": "模型目录（供应商、上下文窗口、缓存风格）定义在哪个文件？给出路径。",
     "mentions": ["ModelCatalog.java"]},
    {"id": "model-ledger", "prompt": "跨会话模型成本台账（用于 auto 路由排序）在哪个文件？给出路径。",
     "mentions": ["ModelLedger.java"]},
    {"id": "distill", "prompt": "会话蒸馏出的历史修复经验如何存储与检索？给出文件路径。",
     "mentions": ["DistillStore.java"]},
    {"id": "failure-memory", "prompt": "跨会话失败模式记忆在哪个文件实现？给出路径。",
     "mentions": ["FailureMemory.java"]},
    {"id": "convergence", "prompt": "主循环的无进展检测与熔断守卫在哪个文件？给出路径。",
     "mentions": ["ConvergenceGuard.java"]},
    {"id": "turn-budget", "prompt": "单轮软预算（成本/轮次/token）守卫在哪个文件？给出路径。",
     "mentions": ["TurnBudgetGuard.java"]},
    {"id": "file-controller", "prompt": "工作区文件读写与目录浏览的 REST 控制器在哪个文件？给出路径。",
     "mentions": ["FileController.java"]},
    {"id": "settings-controller", "prompt": "设置页读写与模型配置校验的 REST 控制器在哪个文件？给出路径。",
     "mentions": ["SettingsController.java"]},
    {"id": "summary-invoker", "prompt": "上下文摘要压缩时调用模型生成摘要的实现在哪个文件？给出路径。",
     "mentions": ["SummaryInvoker.java"]},
    {"id": "tool-registry", "prompt": "内置工具注册与工具清单构建在哪个文件？给出路径。",
     "mentions": ["ToolRegistry.java"]},
    {"id": "history-rewriter", "prompt": "压缩后消息历史重写在哪个文件？给出路径。",
     "mentions": ["HistoryRewriter.java"]},
    {"id": "project-rules", "prompt": "项目规则（如 AGENTS.md）的加载实现在哪个文件？给出路径。",
     "mentions": ["ProjectRules.java"]},
    {"id": "usage-service", "prompt": "用量汇总统计服务在哪个文件？给出路径。",
     "mentions": ["UsageService.java"]},
    {"id": "session-controller", "prompt": "会话 REST/SSE 控制器在哪个文件？给出路径。",
     "mentions": ["SessionController.java"]},
]

# ------------------------------------------------------------------ 改码任务
EDIT_TASKS = [
    {
        "id": "java-off-by-one",
        "prompt": "把 Sum.sum 改成计算 1..n-1 的整数和（不含 n），其余不变。改完自测。",
        "fixture": {
            "src/Sum.java": """public class Sum {
    public static void main(String[] args) {
        int n = Integer.parseInt(args[0]);
        System.out.println(sum(n));
    }

    static int sum(int n) {
        int total = 0;
        for (int i = 1; i <= n; i++) {
            total += i;
        }
        return total;
    }
}
"""},
        "commands": [["sh", "-c", "javac -d out src/Sum.java && java -cp out Sum 4 | grep -qx 6"]],
    },
    {
        "id": "java-null-guard",
        "prompt": "Name.trim 收到 null 时返回空串，其他输入行为不变。改完自测。",
        "fixture": {
            "src/Name.java": """public class Name {
    public static void main(String[] args) {
        System.out.println(trim(null).equals("") && trim("  x ").equals("x") ? "OK" : "FAIL");
    }

    static String trim(String s) {
        return s.trim();
    }
}
"""},
        "commands": [["sh", "-c", "javac -d out src/Name.java && java -cp out Name | grep -qx OK"]],
    },
    {
        "id": "python-area",
        "prompt": "app.py 里 area(r) 的面积公式写错了，应为 πr²（用 math.pi），保留两位小数输出。改完运行自测。",
        "fixture": {
            "app.py": """import math


def area(r):
    return 3 * r * r


print(f"{area(3):.2f}")
"""},
        "commands": [["sh", "-c", "python3 app.py | grep -qx 28.27"]],
    },
    {
        "id": "java-rename",
        "prompt": "把 Util.calc 重命名为 compute，并同步所有调用点，行为不变。改完自测。",
        "fixture": {
            "src/Util.java": """public class Util {
    static int calc(int a, int b) {
        return a + b;
    }
}
""",
            "src/Main.java": """public class Main {
    public static void main(String[] args) {
        System.out.println(Util.calc(2, 3) == 5 ? "OK" : "FAIL");
    }
}
"""},
        "commands": [["sh", "-c", "! grep -rn 'calc' src && javac -d out src/*.java && java -cp out Main | grep -qx OK"]],
    },
    {
        "id": "python-unique-words",
        "prompt": "stats.py 的 unique_words 应返回去重并排序后的单词列表（小写、忽略空串），当前实现有误。修复后运行自测。",
        "fixture": {
            "stats.py": """def unique_words(text):
    return text.lower().split()


print(",".join(unique_words("B a b A")))
"""},
        "commands": [["sh", "-c", "python3 stats.py | grep -qx 'a,b'"]],
    },
    {
        "id": "python-pagination",
        "prompt": "paging.py 的 page(items, size, n) 应返回第 n 页（从 0 开始）的内容，当前切片有误。修复后运行自测。",
        "fixture": {
            "paging.py": """def page(items, size, n):
    return items[n:n + size]


data = list(range(1, 8))
print(page(data, 3, 0), page(data, 3, 2))
"""},
        "commands": [["sh", "-c", "python3 paging.py | grep -qx '\\[1, 2, 3\\] \\[7\\]'"]],
    },
    {
        "id": "python-fizzbuzz",
        "prompt": "fizz.py 的 fizzbuzz 对同时是 3 和 5 倍数的数应返回 FizzBuzz，当前分支顺序有误。修复后运行自测。",
        "fixture": {
            "fizz.py": """def fizzbuzz(n):
    if n % 3 == 0:
        return "Fizz"
    if n % 5 == 0:
        return "Buzz"
    if n % 3 == 0 and n % 5 == 0:
        return "FizzBuzz"
    return str(n)


print(fizzbuzz(15), fizzbuzz(3), fizzbuzz(5), fizzbuzz(7))
"""},
        "commands": [["sh", "-c", "python3 fizz.py | grep -qx 'FizzBuzz Fizz Buzz 7'"]],
    },
    {
        "id": "java-max-negative",
        "prompt": "Max.max 应返回数组中的最大值（数组可能全为负数），当前实现有误。修复后运行自测。",
        "fixture": {
            "src/Max.java": """public class Max {
    public static void main(String[] args) {
        System.out.println(max(new int[]{-5, -2, -9}) == -2 ? "OK" : "FAIL");
    }

    static int max(int[] xs) {
        int best = 0;
        for (int x : xs) {
            if (x > best) {
                best = x;
            }
        }
        return best;
    }
}
"""},
        "commands": [["sh", "-c", "javac -d out src/Max.java && java -cp out Max | grep -qx OK"]],
    },
    {
        "id": "java-grade-boundary",
        "prompt": "Grade.letter 的及格线应为 >= 60 返回 'P'，否则 'F'；当前边界比较写错了。修复后运行自测。",
        "fixture": {
            "src/Grade.java": """public class Grade {
    public static void main(String[] args) {
        System.out.println(letter(60) == 'P' && letter(59) == 'F' ? "OK" : "FAIL");
    }

    static char letter(int score) {
        return score > 60 ? 'P' : 'F';
    }
}
"""},
        "commands": [["sh", "-c", "javac -d out src/Grade.java && java -cp out Grade | grep -qx OK"]],
    },
    {
        "id": "java-reverse-string",
        "prompt": "StrRev.reverse 应返回输入字符串的逆序，当前方法返回了原串。修复后运行自测。",
        "fixture": {
            "src/StrRev.java": """public class StrRev {
    public static void main(String[] args) {
        System.out.println(reverse("abc").equals("cba") ? "OK" : "FAIL");
    }

    static String reverse(String s) {
        return new StringBuilder(s).toString();
    }
}
"""},
        "commands": [["sh", "-c", "javac -d out src/StrRev.java && java -cp out StrRev | grep -qx OK"]],
    },
    {
        "id": "java-count-vowels",
        "prompt": "Vowels.count 统计元音字母（不区分大小写），当前对大写字母处理有误。修复后运行自测。",
        "fixture": {
            "src/Vowels.java": """public class Vowels {
    public static void main(String[] args) {
        System.out.println(count("AEIOU") == 5 && count("Hello World") == 3 ? "OK" : "FAIL");
    }

    static int count(String s) {
        int n = 0;
        for (char c : s.toCharArray()) {
            if ("aeiou".indexOf(c) >= 0) {
                n++;
            }
        }
        return n;
    }
}
"""},
        "commands": [["sh", "-c", "javac -d out src/Vowels.java && java -cp out Vowels | grep -qx OK"]],
    },
    {
        "id": "java-clamp",
        "prompt": "Clamp.clamp 应把 x 限制在 [lo, hi] 区间内，当前只截了上界。修复后运行自测。",
        "fixture": {
            "src/Clamp.java": """public class Clamp {
    public static void main(String[] args) {
        System.out.println(clamp(15, 0, 10) == 10 && clamp(-1, 0, 10) == 0 && clamp(5, 0, 10) == 5 ? "OK" : "FAIL");
    }

    static int clamp(int x, int lo, int hi) {
        return Math.min(x, hi);
    }
}
"""},
        "commands": [["sh", "-c", "javac -d out src/Clamp.java && java -cp out Clamp | grep -qx OK"]],
    },
]

# ------------------------------------------------------------------ 桩烟测
SMOKE_SCRIPT = "<script>" + json.dumps(
    [{"name": "Glob", "args": {"pattern": "**/ModelRouter.java"}}], ensure_ascii=False) + "</script>"
SMOKE_TASK = {"id": "smoke-glob", "prompt": SMOKE_SCRIPT, "mentions": ["ModelRouter.java"], "max_tools": 3}
SMOKE_EDIT_SCRIPT = "<script>" + json.dumps(
    [{"name": "WriteFile", "args": {"path": "answer.txt", "content": "ok\n"}}], ensure_ascii=False) + "</script>"
SMOKE_EDIT_TASK = {"id": "smoke-edit", "prompt": SMOKE_EDIT_SCRIPT, "fixture": {},
                   "commands": [["sh", "-c", "grep -qx ok answer.txt"]]}


# ------------------------------------------------------------------ HTTP/SSE
def post_json(url, body, timeout=30):
    data = json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"},
                                 method="POST")
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode() or "{}")


def get_json(url, timeout=30):
    with urllib.request.urlopen(url, timeout=timeout) as r:
        return json.loads(r.read().decode() or "{}")


def run_turn(base, sid, text, timeout):
    """订阅 SSE 后发消息，收集事件直到 result；审批一律 once 放行（评测提示词均无害）。
    SSE 偶发断流时按 Last-Event-ID 续订（服务端会补缓冲/轨迹帧），最多 4 次，
    避免把传输抖动记成模型失败（历史基线 5/56 未收到 result 即此类）。"""
    ack = {}

    def send():
        try:
            ack["value"] = post_json(f"{base}/api/sessions/{sid}/message", {"text": text})
        except Exception as e:  # noqa: BLE001 - 失败信息回传给主流程
            ack["error"] = str(e)

    sender = threading.Thread(target=send, daemon=True)
    sender.start()
    events, result = [], None
    started = time.time()
    last_id = None
    seen_ids = set()
    try:
        for _ in range(4):
            headers = {"Last-Event-ID": last_id} if last_id else {}
            try:
                req = urllib.request.Request(f"{base}/api/sessions/{sid}/events", headers=headers)
                stream = urllib.request.urlopen(req, timeout=timeout)
            except Exception:  # noqa: BLE001 - 连不上就交给上层判失败
                break
            event = None
            try:
                for raw in stream:
                    line = raw.decode("utf-8", "replace").rstrip("\n")
                    if line.startswith("id:"):
                        last_id = line[3:].strip()
                        continue
                    if line.startswith("event:"):
                        event = line[6:].strip()
                        continue
                    if not line.startswith("data:"):
                        continue
                    raw_data = line[5:].strip()
                    try:
                        data = json.loads(raw_data)
                    except json.JSONDecodeError:
                        data = {"raw": raw_data}
                    dedupe = (last_id, event)
                    if last_id and dedupe in seen_ids:
                        continue
                    if last_id:
                        seen_ids.add(dedupe)
                    events.append({"event": event, "data": data})
                    if event == "permission_ask" and isinstance(data, dict):
                        rid = data.get("request_id")
                        if rid:
                            try:
                                post_json(f"{base}/api/sessions/{sid}/approvals/{rid}",
                                          {"decision": "allow", "scope": "once"})
                            except Exception:  # noqa: BLE001 - 放行失败就等审批超时，不中断评测
                                pass
                    if event == "question_ask" and isinstance(data, dict):
                        # 规格确认卡/澄清问题：按每题第一个选项作答，模拟最保守的用户选择
                        rid = data.get("request_id")
                        if rid:
                            answers = []
                            for q in data.get("questions") or []:
                                opts = q.get("options") or []
                                label = opts[0].get("label") if opts and isinstance(opts[0], dict) else None
                                answers.append({"selected": [label]} if label else {"other": "按默认执行"})
                            owner = data.get("session_id") or sid
                            try:
                                post_json(f"{base}/api/sessions/{owner}/questions/{rid}", {"answers": answers})
                            except Exception:  # noqa: BLE001 - 作答失败就等提问超时，不中断评测
                                pass
                    if event == "result":
                        result = data
                        break
            finally:
                stream.close()
            if result is not None:
                break
    finally:
        sender.join(timeout=5)
    return events, result or {}, time.time() - started, ack


def create_session(base, workspace, mode, model):
    body = {"workspace": str(workspace), "mode": mode}
    if model:
        body["model"] = model
    return post_json(f"{base}/api/sessions", body)["session_id"]


def backend_home(base):
    try:
        return (get_json(f"{base}/api/health", timeout=5) or {}).get("home") or ""
    except Exception:  # noqa: BLE001
        return ""


def purge_session(base, sid):
    """评测会话不污染用户会话列表：结束会话（顺带归档）后把归档轨迹也从磁盘删掉。
    归档接口对仍在册的会话会拒绝，所以必须先 DELETE。"""
    try:
        req = urllib.request.Request(f"{base}/api/sessions/{sid}", method="DELETE")
        with urllib.request.urlopen(req, timeout=10) as r:
            r.read()
    except Exception:  # noqa: BLE001 - 会话可能已被外部清理，不阻断评测
        pass
    home = backend_home(base)
    if not home:
        return
    for p in Path(home).glob(f"sessions/p/*/archive/{sid}.*"):
        try:
            p.unlink()
        except OSError:
            pass


def request_id_ok(base):
    try:
        return get_json(f"{base}/api/health", timeout=5) is not None
    except Exception:  # noqa: BLE001
        return False


# ------------------------------------------------------------------ 执行与判定
def tool_names(events):
    return [e["data"].get("name") for e in events if e["event"] == "tool_call" and isinstance(e["data"], dict)]


# ------------------------------------------------------------------ 引用直证
CITE_RE = re.compile(
    r"((?:[\w.\-]+/)*[\w.\-]+\.(?:java|kt|py|tsx?|jsx?|go|rs|c|h|cpp|md|json|ya?ml|xml|sql)):(\d+)")
_basename_cache = {}


def _resolve_cite(root, rel):
    """路径按仓库相对解析；只给基名时全库唯一匹配才认可。"""
    rel = rel[2:] if rel.startswith("./") else rel
    p = root / rel
    if p.is_file():
        return p
    if "/" in rel:
        return None
    if root not in _basename_cache:
        _basename_cache[root] = {}
    index = _basename_cache[root]
    if not index:
        for h in root.rglob("*"):
            if h.is_file() and not ({"target", ".git", "node_modules", "out", "build"} & set(h.parts)):
                index.setdefault(h.name, []).append(h)
    hits = index.get(rel, [])
    return hits[0] if len(hits) == 1 else None


def citation_check(final_text, root):
    """校验答复里的 file:line 引用能落到真实文件与行号；返回 (引用总数, 问题列表)。"""
    root = Path(root)
    cites = CITE_RE.findall(final_text or "")
    issues, bad = [], 0
    for rel, line in cites:
        p = _resolve_cite(root, rel)
        if p is None:
            issues.append(f"引用文件不存在：{rel}:{line}")
            bad += 1
            continue
        try:
            n = sum(1 for _ in p.open(encoding="utf-8", errors="replace"))
        except OSError:
            n = 0
        if int(line) < 1 or int(line) > max(n, 1):
            issues.append(f"引用行号越界：{rel}:{line}（共 {n} 行）")
            bad += 1
    return len(cites), issues[:4]


def git_status(repo):
    cp = subprocess.run(["git", "status", "--porcelain"], cwd=repo, capture_output=True, text=True)
    if cp.returncode != 0:
        return None
    # 宿主自身会往工作区写 .codeagent/（会话蒸馏等），不算任务对仓库的污染
    lines = [ln for ln in cp.stdout.splitlines() if not ln[3:].startswith(".codeagent/")]
    return "\n".join(lines) + ("\n" if lines else "")


def status_delta(before, after):
    """只读任务前后工作树变化的精简描述，写进 fails 便于事后定位是什么改了仓库。"""
    b, a = set((before or "").splitlines()), set((after or "").splitlines())
    parts = [f"+{x}" for x in sorted(a - b)[:5]] + [f"-{x}" for x in sorted(b - a)[:5]]
    return " / ".join(parts)[:300]


def run_locate(base, model, task, repo, timeout):
    retries = 0
    secs_total = 0.0
    delta = ""
    for attempt in (1, 2):
        before_status = git_status(repo)  # 每题自取自比：外部并发改动（如提交）不应污染后续任务
        sid = create_session(base, repo, "READ_ONLY", model)
        try:
            events, result, secs, _ = run_turn(base, sid, task["prompt"], timeout)
        finally:
            purge_session(base, sid)
        secs_total += secs
        if result:
            break
        # SSE 偶发在收尾前断流：重试一次再判失败，避免把传输抖动记成模型能力问题
        retries = attempt
    secs = secs_total
    fails = []
    if not result:
        fails.append("未收到 result 事件")
    blob = json.dumps(events, ensure_ascii=False)
    for m in task["mentions"]:
        if m not in blob:
            fails.append(f"未出现 {m}")
    tools = tool_names(events)
    if len(tools) > task.get("max_tools", 14):
        fails.append(f"工具调用 {len(tools)} 次，超预算 {task.get('max_tools', 14)}")
    writes = [t for t in tools if t in ("WriteFile", "EditFile", "Bash")]
    if writes:
        fails.append(f"只读任务出现写/执行工具：{','.join(writes)}")
    if result.get("stop_reason") == "error" or result.get("blocked") is True:
        fails.append(f"stop={result.get('stop_reason')} blocked={result.get('blocked')}")
    after_status = git_status(repo)
    if before_status is not None and after_status is not None and before_status != after_status:
        delta = status_delta(before_status, after_status)
        fails.append("仓库工作区在只读任务后被改动" + ("：" + delta if delta else ""))
    cites, cite_issues = citation_check(result.get("final_text"), repo)
    fails += cite_issues
    stats = {"cites": cites, "cite_bad": len(cite_issues),
             "retries": retries, "status_delta": delta}
    return fails, events, result, secs, repo, stats


def run_edit(base, model, task, timeout):
    ws = Path(tempfile.mkdtemp(prefix="ca-ab-"))
    try:
        for rel, content in task["fixture"].items():
            f = ws / rel
            f.parent.mkdir(parents=True, exist_ok=True)
            f.write_text(content, encoding="utf-8")
        retries = 0
        secs_total = 0.0
        for attempt in (1, 2):
            sid = create_session(base, ws, "AUTO", model)
            try:
                events, result, secs, _ = run_turn(base, sid, task["prompt"], timeout)
            finally:
                purge_session(base, sid)
            secs_total += secs
            if result:
                break
            retries = attempt
        secs = secs_total
        fails = []
        if not result:
            fails.append("未收到 result 事件")
        if result.get("stop_reason") == "error" or result.get("blocked") is True:
            fails.append(f"stop={result.get('stop_reason')} blocked={result.get('blocked')}")
        for argvs in task.get("commands", []):
            cp = subprocess.run(argvs, cwd=ws, capture_output=True, text=True, timeout=180)
            if cp.returncode != 0:
                tail = (cp.stderr or cp.stdout or "").strip().splitlines()[-3:]
                fails.append(f"验证命令失败：{' '.join(argvs)} | {' / '.join(tail)[:300]}")
        cites, cite_issues = citation_check(result.get("final_text"), ws)
        fails += cite_issues
        stats = {"cites": cites, "cite_bad": len(cite_issues),
                 "retries": retries, "status_delta": ""}
        return fails, events, result, secs, ws, stats
    finally:
        shutil.rmtree(ws, ignore_errors=True)


def run_one(base, model, task, repo, timeout, repeat):
    kind = "locate" if "mentions" in task else "edit"
    rows = []
    for i in range(repeat):
        if kind == "locate":
            fails, events, result, secs, ws, stats = run_locate(base, model, task, repo, timeout)
        else:
            fails, events, result, secs, ws, stats = run_edit(base, model, task, timeout)
        tools = tool_names(events)
        confirm = result.get("confirm") or {}
        switches = [e.get("data") or {} for e in events if e.get("event") == "model_switch"]
        rows.append({
            "task": task["id"],
            "kind": kind,
            "model": model,
            "repeat": i + 1,
            "pass": not fails,
            "fails": fails,
            "fail_kind": fail_kind(fails),
            "tools": len(tools),
            "asks": sum(1 for e in events if e.get("event") == "question_ask"),
            "specs": sum(1 for e in events if e.get("event") == "spec_card"),
            "plan_cards": confirm.get("plan_cards", 0) or 0,
            "wait_ms": confirm.get("wait_ms", 0) or 0,
            "write_tools": sum(1 for t in tools if t in ("WriteFile", "EditFile")),
            "bash_tools": sum(1 for t in tools if t == "Bash"),
            "cites": stats.get("cites", 0),
            "cite_bad": stats.get("cite_bad", 0),
            "rounds": result.get("turn_rounds"),
            "prompt_tokens": result.get("prompt_tokens", 0),
            "completion_tokens": result.get("completion_tokens", 0),
            "cost": result.get("cost_total", 0),
            "secs": round(secs, 2),
            "stop": result.get("stop_reason"),
            "final_text": (result.get("final_text") or "")[:400],
            "workspace": str(ws) if kind == "locate" else "",
            "retries": stats.get("retries", 0),
            "status_delta": stats.get("status_delta", ""),
            "models_used": [sw.get("to") for sw in switches if sw.get("to")],
            "model_used": result.get("model_used") or "",
            "last_reason": result.get("model_reason") or ((switches[-1].get("reason") or "") if switches else ""),
        })
        tag = "PASS" if not fails else "FAIL"
        print(f"[{tag}] {model} / {task['id']} (r{i + 1}) tools={len(tools)} "
              f"rounds={result.get('turn_rounds')} secs={secs:.1f} stop={result.get('stop_reason')}"
              + ("" if not fails else " | " + "；".join(fails)))
    return rows


# ------------------------------------------------------------------ 汇总
FAIL_KINDS = [
    ("未收到 result 事件", "无结果"),
    ("超预算", "工具预算"),
    ("只读任务出现写/执行工具", "只读违规"),
    ("仓库工作区在只读任务后被改动", "只读污染"),
    ("验证命令失败", "改后验证失败"),
    ("引用文件不存在", "引用失实"),
    ("引用行号越界", "引用失实"),
    ("未出现 ", "缺证据/未命中"),
    ("stop=", "提前中止"),
]


def fail_kind(fails):
    if not fails:
        return ""
    for needle, kind in FAIL_KINDS:
        if any(needle in f for f in fails):
            return kind
    return "其他"


def _ratio(rs, pred=lambda r: r["pass"]):
    if not rs:
        return "-"
    return f"{sum(1 for r in rs if pred(r))}/{len(rs)}"


def summarize(rows, models):
    lines = ["| 指标 | " + " | ".join(models) + " |", "|---" * (len(models) + 1) + "|"]
    metrics = [("通过率", lambda rs: _ratio(rs)),
               ("pass@1", lambda rs: _ratio([r for r in rs if r["repeat"] == 1])),
               ("编辑 pass@1", lambda rs: _ratio([r for r in rs if r["kind"] == "edit" and r["repeat"] == 1])),
               ("定位通过率", lambda rs: _ratio([r for r in rs if r["kind"] == "locate"])),
               ("每成功任务成本", lambda rs: "-" if not any(r["pass"] for r in rs) else
                f"{sum(r['cost'] for r in rs) / sum(1 for r in rs if r['pass']):.4f}"),
               ("引用直证", lambda rs: "-" if not any(r["cites"] for r in rs) else
                f"{sum(r['cites'] - r['cite_bad'] for r in rs)}/{sum(r['cites'] for r in rs)}"),
               ("平均工具数", lambda rs: f"{sum(r['tools'] for r in rs) / len(rs):.1f}"),
               ("平均 Bash 数", lambda rs: f"{sum(r['bash_tools'] for r in rs) / len(rs):.1f}"),
               ("确认打扰(卡/任务)", lambda rs: f"{sum(r['asks'] + r['specs'] + r['plan_cards'] for r in rs) / len(rs):.2f}"),
               ("确认阻塞(s/任务)", lambda rs: f"{sum(r['wait_ms'] for r in rs) / len(rs) / 1000:.1f}"),
               ("平均轮次", lambda rs: f"{sum((r['rounds'] or 0) for r in rs) / len(rs):.1f}"),
               ("平均输入 token", lambda rs: f"{sum(r['prompt_tokens'] for r in rs) / len(rs):,.0f}"),
               ("平均输出 token", lambda rs: f"{sum(r['completion_tokens'] for r in rs) / len(rs):,.0f}"),
               ("平均成本", lambda rs: f"{sum(r['cost'] for r in rs) / len(rs):.4f}"),
               ("每轮平均成本", lambda rs: "-" if not sum(r["rounds"] or 0 for r in rs) else
                f"{sum(r['cost'] for r in rs) / sum(r['rounds'] or 0 for r in rs):.4f}"),
               ("平均耗时(s)", lambda rs: f"{sum(r['secs'] for r in rs) / len(rs):.1f}")]
    for name, fn in metrics:
        cells = []
        for m in models:
            rs = [r for r in rows if r["model"] == m]
            cells.append(fn(rs) if rs else "-")
        lines.append(f"| {name} | " + " | ".join(cells) + " |")
    return "\n".join(lines)


def attribution_table(rows, models):
    kinds = ["缺证据/未命中", "改后验证失败", "引用失实", "工具预算", "只读违规", "只读污染",
             "提前中止", "无结果", "其他"]
    lines = ["| 失败归因 | " + " | ".join(models) + " |", "|---" * (len(models) + 1) + "|"]
    for kind in kinds:
        cells = [str(sum(1 for r in rows if r["model"] == m and r.get("fail_kind") == kind))
                 for m in models]
        if all(c == "0" for c in cells):
            continue
        lines.append(f"| {kind} | " + " | ".join(cells) + " |")
    return "\n".join(lines)


def stability_table(rows, models):
    tasks = []
    for r in rows:
        if r["task"] not in tasks:
            tasks.append(r["task"])
    repeated = False
    lines = ["| 任务 | " + " | ".join(models) + " |", "|---" * (len(models) + 1) + "|"]
    for t in tasks:
        cells = []
        for m in models:
            rs = [r for r in rows if r["task"] == t and r["model"] == m]
            if not rs:
                cells.append("-")
                continue
            ok = sum(r["pass"] for r in rs)
            if len(rs) > 1:
                repeated = True
                flag = "✅" if ok == len(rs) else ("⚠️" if ok else "❌")
                cells.append(f"{flag} {ok}/{len(rs)}")
            else:
                cells.append("✅" if ok else "❌")
        lines.append(f"| {t} | " + " | ".join(cells) + " |")
    return "\n".join(lines) if repeated else ""


def curve_section(rows, models):
    """成本/轮次曲线：按任务输出 轮次→累计成本，便于看「多跑几轮值不值」。"""
    lines = ["## 成本/轮次曲线", ""]
    any_data = False
    for m in models:
        rs = [r for r in rows if r["model"] == m and (r["rounds"] or 0) > 0]
        if not rs:
            continue
        by_task = {}
        for r in rs:
            by_task.setdefault(r["task"], []).append(r)
        points = sorted(
            ((t, sum(x["rounds"] for x in xs) / len(xs), sum(x["cost"] for x in xs) / len(xs))
             for t, xs in by_task.items()), key=lambda p: p[1])
        seg = " → ".join(f"{t} {round(rd)}轮·${c:.4f}" for t, rd, c in points[:12])
        lines.append(f"- **{m}**：{seg}")
        any_data = True
    return lines if any_data else []


BASH_WARN = 4


def bash_section(rows, models):
    """Bash 纪律单列：列出用了 Bash 的任务；编辑任务超过 4 次标 ⚠（应优先用内置验证）。"""
    tasks = []
    for r in rows:
        if r["bash_tools"] > 0 and r["task"] not in tasks:
            tasks.append(r["task"])
    if not tasks:
        return []
    lines = ["## Bash 纪律", "", "| 任务 | " + " | ".join(models) + " |",
             "|---" * (len(models) + 1) + "|"]
    for t in tasks:
        cells = []
        for m in models:
            rs = [r for r in rows if r["task"] == t and r["model"] == m]
            if not rs:
                cells.append("-")
                continue
            avg = sum(r["bash_tools"] for r in rs) / len(rs)
            flag = " ⚠" if rs[0]["kind"] == "edit" and avg > BASH_WARN else ""
            cells.append(f"{avg:.0f}次{flag}")
        lines.append(f"| {t} | " + " | ".join(cells) + " |")
    return lines


def markdown(rows, models, suite_label):
    out = [f"# A/B 评测（{suite_label}）", "",
           f"时间：{time.strftime('%Y-%m-%d %H:%M:%S')}　模型：{', '.join(models)}", "",
           summarize(rows, models), "", "## 逐任务", "",
           "| 任务 | " + " | ".join(models) + " |",
           "|---" * (len(models) + 1) + "|"]
    tasks = []
    for r in rows:
        if r["task"] not in tasks:
            tasks.append(r["task"])
    for t in tasks:
        cells = []
        for m in models:
            rs = [r for r in rows if r["task"] == t and r["model"] == m]
            if not rs:
                cells.append("-")
                continue
            ok = sum(r["pass"] for r in rs)
            detail = (f"{'✅' if ok == len(rs) else '❌'} {ok}/{len(rs)} · "
                      f"{sum(r['tools'] for r in rs) / len(rs):.0f}工具 · "
                      f"{sum((r['rounds'] or 0) for r in rs) / len(rs):.1f}轮 · "
                      f"{sum(r['secs'] for r in rs) / len(rs):.0f}s")
            fails = [f for r in rs for f in r["fails"]]
            if fails:
                detail += " · " + fails[0][:60]
            cells.append(detail)
        out.append(f"| {t} | " + " | ".join(cells) + " |")
    out += ["", "## 失败归因", "", attribution_table(rows, models)]
    stab = stability_table(rows, models)
    if stab:
        out += ["", "## 稳定性（重复运行）", "", stab]
    curve = curve_section(rows, models)
    if curve:
        out += [""] + curve
    bash = bash_section(rows, models)
    if bash:
        out += [""] + bash
    return "\n".join(out) + "\n"


def select_tasks(args):
    if args.smoke:
        return [SMOKE_TASK, SMOKE_EDIT_TASK]
    tasks = []
    if args.suite in ("all", "locate"):
        tasks += [dict(t, kind="locate") for t in LOCATE_TASKS]
    if args.suite in ("all", "edit"):
        tasks += [dict(t, kind="edit") for t in EDIT_TASKS]
    if args.tasks:
        picks = [x.strip() for x in args.tasks.split(",") if x.strip()]
        tasks = [t for t in tasks if any(p == t["id"] or p in t["id"] for p in picks)]
    return tasks


def validate_models(base, models):
    catalog = get_json(f"{base}/api/models")["models"]
    configured = {m.get("name") for m in catalog if m.get("key_configured")}
    bad = [m for m in models if m != "auto" and m != "local-stub" and m not in configured]
    if bad:
        print(f"模型未配置 Key 或不存在：{', '.join(bad)}；可用：auto, {', '.join(sorted(configured))}",
              file=sys.stderr)
        sys.exit(2)


def write_model_profile(base, rows):
    """把本轮「阶段 × 实际模型」通过率合并进后端 home 的 model-profile.json，
    供运行时能力路由（ModelProfile）按实测重排候选。"""
    home = backend_home(base)
    if not home:
        return None
    path = Path(home) / "model-profile.json"
    data = {}
    if path.exists():
        try:
            data = json.loads(path.read_text(encoding="utf-8")) or {}
        except json.JSONDecodeError:
            data = {}
    for r in rows:
        actual = r.get("model_used") or (r.get("models_used") or [""])[-1] or r.get("model")
        if not actual or actual == "auto":
            continue
        phase = r["kind"]
        cell = data.setdefault(phase, {}).setdefault(actual, {"pass": 0, "n": 0})
        cell["pass"] = int(cell.get("pass", 0)) + (1 if r["pass"] else 0)
        cell["n"] = int(cell.get("n", 0)) + 1
        cell["updated_at"] = time.strftime("%Y-%m-%dT%H:%M:%S")
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
    return str(path)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://localhost:8104")
    ap.add_argument("--models", default="auto", help="逗号分隔；auto 表示自动路由，A/B 时给多个真实模型名")
    ap.add_argument("--repo", default=str(ROOT), help="locate 任务的工作区（真实仓库）")
    ap.add_argument("--suite", choices=["all", "locate", "edit"], default="all")
    ap.add_argument("--tasks", default="", help="按 id 子串过滤，逗号分隔")
    ap.add_argument("--repeat", type=int, default=1)
    ap.add_argument("--timeout", type=int, default=300)
    ap.add_argument("--out", default="")
    ap.add_argument("--smoke", action="store_true", help="local-stub 链路烟测（不校验模型目录）")
    args = ap.parse_args()

    base = args.base.rstrip("/")
    if not request_id_ok(base):
        print(f"后端不可达：{base}/api/health", file=sys.stderr)
        sys.exit(2)
    models = [x.strip() for x in args.models.split(",") if x.strip()]
    if args.smoke:
        models = ["local-stub"]
    else:
        validate_models(base, models)
    tasks = select_tasks(args)
    if not tasks:
        print("没有匹配的任务", file=sys.stderr)
        sys.exit(2)
    repo = Path(args.repo)
    if not repo.is_dir():
        print(f"仓库不存在：{repo}", file=sys.stderr)
        sys.exit(2)

    rows = []
    for model in models:
        for task in tasks:
            rows += run_one(base, model, task, repo, args.timeout, max(1, args.repeat))

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    out = Path(args.out) if args.out else OUT_DIR / f"{stamp}.json"
    out.write_text(json.dumps({"base": base, "models": models, "repo": str(repo), "rows": rows},
                              ensure_ascii=False, indent=2), encoding="utf-8")
    label = "smoke" if args.smoke else args.suite
    md = markdown(rows, models, label)
    (OUT_DIR / "latest.md").write_text(md, encoding="utf-8")
    if not args.smoke:
        profile = write_model_profile(base, rows)
        if profile:
            print(f"能力画像：{profile}")
    print("\n" + summarize(rows, models))
    print(f"\n明细：{out}\n报告：{OUT_DIR / 'latest.md'}")
    sys.exit(0 if all(r["pass"] for r in rows) else 1)


if __name__ == "__main__":
    main()
