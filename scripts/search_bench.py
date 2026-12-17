#!/usr/bin/env python3
"""检索质量小基准：30 条中英文 query，量 SemanticSearch 的 recall@5 与 MRR。

用 local-stub 驱动确定性脚本（每条只发一次 SemanticSearch），命中集合来自工具真实回执，
不依赖模型发挥。后端需在隔离实例（默认 8114）运行，工作区默认本仓库。

用法：
    python3 scripts/search_bench.py
    python3 scripts/search_bench.py --base http://localhost:8114 --repeat 2
    python3 scripts/search_bench.py --tasks model,vector --min-recall 0.6

产物：target/search-bench/<时间戳>.json 与 latest.md；--min-recall 不达标时退出码非 0。
"""
import argparse
import json
import re
import shutil
import sys
import threading
import time
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT_DIR = ROOT / "target" / "search-bench"

# 测量脚本自身与历史基准产物含 query 原文/期望路径，参与索引会变成"作弊命中"，
# 默认复制一份排除这些路径的语料再检索（--in-place 可关闭）。
CORPUS_SKIP_DIRS = {".git", "target", "logs", "node_modules", "sessions", ".codeagent"}
CORPUS_SKIP_PATHS = {"scripts", "docs/ab-baselines", "docs/search-baselines"}

# expected 为仓库相对路径（可含多个文件，按集合算 recall）
QUERIES = [
    {"id": "model-route", "query": "本轮用哪个模型是怎么路由的",
     "expected": ["src/main/java/com/codeagent/llm/ModelRouter.java",
                  "src/main/java/com/codeagent/llm/ModelCatalog.java"]},
    {"id": "session-state", "query": "会话状态和审批队列定义在哪个文件",
     "expected": ["src/main/java/com/codeagent/agent/AgentSession.java"]},
    {"id": "sse", "query": "SSE 事件推送入口",
     "expected": ["src/main/java/com/codeagent/web/SseHub.java"]},
    {"id": "persistence", "query": "会话轨迹落盘与恢复",
     "expected": ["src/main/java/com/codeagent/store/SessionStore.java"]},
    {"id": "permission", "query": "危险命令权限判定链",
     "expected": ["src/main/java/com/codeagent/permission/PermissionChain.java"]},
    {"id": "approval-timeout", "query": "审批超时后按拒绝处理",
     "expected": ["src/main/java/com/codeagent/permission/SessionApprovalHost.java"]},
    {"id": "compact", "query": "上下文压缩淘汰与摘要策略",
     "expected": ["src/main/java/com/codeagent/context/ContextManager.java"]},
    {"id": "budget", "query": "上下文预算按 system tools messages 分项统计",
     "expected": ["src/main/java/com/codeagent/context/BudgetBreakdown.java"]},
    {"id": "cost", "query": "token 成本单价折算与累计",
     "expected": ["src/main/java/com/codeagent/context/CostAccountant.java",
                  "src/main/java/com/codeagent/context/PricingTable.java"]},
    {"id": "subagent", "query": "子 Agent 派发并发与结果汇总",
     "expected": ["src/main/java/com/codeagent/subagent/SubAgentRunner.java"]},
    {"id": "worktree", "query": "git worktree 创建与清理",
     "expected": ["src/main/java/com/codeagent/subagent/WorktreeManager.java"]},
    {"id": "mcp", "query": "MCP 连接懒加载与工具转发",
     "expected": ["src/main/java/com/codeagent/mcp/McpManager.java"]},
    {"id": "skills", "query": "技能 SKILL.md 发现与加载分级",
     "expected": ["src/main/java/com/codeagent/skill/SkillsLoader.java"]},
    {"id": "memory", "query": "记忆条目落盘并注入系统提示",
     "expected": ["src/main/java/com/codeagent/memory/MemoryService.java"]},
    {"id": "slash", "query": "内置斜杠命令 mode cost compact 的实现",
     "expected": ["src/main/java/com/codeagent/command/BuiltinCommands.java"]},
    {"id": "vector", "query": "向量索引分块增量刷新与持久化",
     "expected": ["src/main/java/com/codeagent/index/VectorIndex.java",
                  "src/main/java/com/codeagent/index/LocalTfidfEmbedder.java"]},
    {"id": "file-index", "query": "文件清单索引 TTL 缓存与文件名搜索",
     "expected": ["src/main/java/com/codeagent/index/FileIndex.java"]},
    {"id": "symbol-index", "query": "符号索引按类名方法名定位定义与引用",
     "expected": ["src/main/java/com/codeagent/index/SymbolIndex.java"]},
    {"id": "team", "query": "多成员团队启动消息路由与终止条件",
     "expected": ["src/main/java/com/codeagent/team/TeamRunner.java"]},
    {"id": "prompts", "query": "系统提示词 BASE 段与收尾轮约束",
     "expected": ["src/main/java/com/codeagent/agent/SystemPrompts.java"]},
    {"id": "hooks", "query": "PreToolUse PostToolUse Hook 执行与超时放行",
     "expected": ["src/main/java/com/codeagent/hook/HookBus.java"]},
    {"id": "checkpoint", "query": "每轮文件改动快照与回滚",
     "expected": ["src/main/java/com/codeagent/checkpoint/CheckpointService.java"]},
    {"id": "api", "query": "HTTP SSE 接口控制器 会话 消息 审批 模型",
     "expected": ["src/main/java/com/codeagent/web/ApiController.java"]},
    {"id": "ledger", "query": "任务台账 acceptance 验收证据",
     "expected": ["src/main/java/com/codeagent/tool/builtin/TaskLedger.java",
                  "src/main/java/com/codeagent/tool/builtin/Evidence.java",
                  "src/main/java/com/codeagent/tool/builtin/VerifyItemTool.java"]},
    {"id": "tool-exec", "query": "工具执行入口与权限链",
     "expected": ["src/main/java/com/codeagent/tool/ToolExecutor.java",
                  "src/main/java/com/codeagent/permission/PermissionChain.java"]},
    {"id": "en-model", "query": "what decides which model to use for a turn",
     "expected": ["src/main/java/com/codeagent/llm/ModelRouter.java",
                  "src/main/java/com/codeagent/llm/ModelCatalog.java"]},
    {"id": "en-restore", "query": "how are sessions restored from disk",
     "expected": ["src/main/java/com/codeagent/store/SessionStore.java"]},
    {"id": "en-vector", "query": "vector index chunking refresh and persistence",
     "expected": ["src/main/java/com/codeagent/index/VectorIndex.java",
                  "src/main/java/com/codeagent/index/LocalTfidfEmbedder.java"]},
    {"id": "en-symbol", "query": "symbol index definition and references lookup",
     "expected": ["src/main/java/com/codeagent/index/SymbolIndex.java"]},
    {"id": "en-memory", "query": "memory injection into system prompt",
     "expected": ["src/main/java/com/codeagent/memory/MemoryService.java",
                  "src/main/java/com/codeagent/agent/SystemPrompts.java"]},
]

HIT_LINE = re.compile(r"^\s*\d+\.\s+([^\s:]+):(\d+)(?:-\d+)?\s+\[")


def post_json(url, body, timeout=30):
    data = json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"},
                                 method="POST")
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode() or "{}")


def get_json(url, timeout=10):
    with urllib.request.urlopen(url, timeout=timeout) as r:
        return json.loads(r.read().decode() or "{}")


def run_query(base, workspace, query, timeout):
    sid = post_json(f"{base}/api/sessions",
                    {"workspace": str(workspace), "mode": "READ_ONLY", "model": "local-stub"})["session_id"]
    try:
        stream = urllib.request.urlopen(f"{base}/api/sessions/{sid}/events", timeout=timeout)
        script = "<script>" + json.dumps(
            [{"name": "SemanticSearch", "args": {"query": query, "max_results": 5}}],
            ensure_ascii=False) + "</script>"

        def send():
            try:
                post_json(f"{base}/api/sessions/{sid}/message", {"text": script})
            except Exception:  # noqa: BLE001
                pass

        threading.Thread(target=send, daemon=True).start()
        hits, event, text = [], None, None
        for raw in stream:
            line = raw.decode("utf-8", "replace").rstrip("\n")
            if line.startswith("event:"):
                event = line[6:].strip()
            elif line.startswith("data:"):
                raw_data = line[5:].strip()
                try:
                    data = json.loads(raw_data)
                except json.JSONDecodeError:
                    data = {}
                if event == "tool_result" and isinstance(data, dict) and text is None:
                    candidate = data.get("text") or ""
                    if "[SemanticSearch]" in candidate:
                        text = candidate
                if event == "result":
                    break
        stream.close()
        if text is None:
            return hits, "未收到 SemanticSearch 回执"
        for line in text.split("\n"):
            m = HIT_LINE.match(line)
            if m:
                hits.append(m.group(1))
                if len(hits) >= 5:
                    break
        return hits, None
    finally:
        try:
            post_json(f"{base}/api/sessions/{sid}/archive", {})
        except Exception:  # noqa: BLE001
            pass


def score(expected, hits):
    e = set(expected)
    recall = len(e.intersection(hits)) / len(e)
    mrr = 0.0
    for i, h in enumerate(hits):
        if h in e:
            mrr = 1.0 / (i + 1)
            break
    return recall, mrr


def prepare_corpus(repo):
    """复制一份干净语料到 target/search-bench/corpus，剔除测量脚本与基准产物。"""
    dst = OUT_DIR / "corpus"
    if dst.exists():
        shutil.rmtree(dst)
    dst.parent.mkdir(parents=True, exist_ok=True)
    root = repo.resolve()

    def ignore(dirpath, names):
        rel = Path(dirpath).resolve().relative_to(root).as_posix()
        skipped = set()
        for name in names:
            full = name if rel == "." else f"{rel}/{name}"
            if name in CORPUS_SKIP_DIRS or full in CORPUS_SKIP_PATHS:
                skipped.add(name)
        return skipped

    shutil.copytree(repo, dst, ignore=ignore, symlinks=True)
    return dst


def select(args):
    qs = QUERIES
    if args.tasks:
        picks = [x.strip() for x in args.tasks.split(",") if x.strip()]
        qs = [q for q in qs if any(p in q["id"] for p in picks)]
    if args.limit > 0:
        qs = qs[:args.limit]
    return qs


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://localhost:8114")
    ap.add_argument("--repo", default=str(ROOT))
    ap.add_argument("--in-place", action="store_true",
                    help="直接在 --repo 上检索（默认复制排除 scripts/ 与历史基准的干净语料）")
    ap.add_argument("--repeat", type=int, default=1)
    ap.add_argument("--timeout", type=int, default=120)
    ap.add_argument("--tasks", default="")
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--out", default="")
    ap.add_argument("--min-recall", type=float, default=0.0,
                    help="平均 recall@5 低于该值时退出码非 0")
    args = ap.parse_args()

    base = args.base.rstrip("/")
    try:
        get_json(f"{base}/api/health", timeout=5)
    except Exception:
        print(f"后端不可达：{base}/api/health", file=sys.stderr)
        sys.exit(2)
    repo = Path(args.repo)
    if not repo.is_dir():
        print(f"仓库不存在：{repo}", file=sys.stderr)
        sys.exit(2)
    if not args.in_place:
        corpus = prepare_corpus(repo)
        print(f"检索语料：{corpus}（已排除 scripts/ 与历史基准目录）")
        repo = corpus
    queries = select(args)
    if not queries:
        print("没有匹配的 query", file=sys.stderr)
        sys.exit(2)

    rows = []
    for _ in range(max(1, args.repeat)):
        for q in queries:
            hits, err = run_query(base, repo, q["query"], args.timeout)
            recall, mrr = score(q["expected"], hits)
            rows.append({"id": q["id"], "query": q["query"], "expected": q["expected"],
                         "hits": hits, "recall@5": recall, "mrr": mrr, "error": err})
            tag = "OK " if recall >= 1.0 else ("PART" if recall > 0 else "MISS")
            print(f"[{tag}] {q['id']}: recall@5={recall:.2f} mrr={mrr:.2f} hits={hits}"
                  + (f" | {err}" if err else ""))

    avg_recall = sum(r["recall@5"] for r in rows) / len(rows)
    avg_mrr = sum(r["mrr"] for r in rows) / len(rows)
    first_hit = [i + 1 for r in rows for i, h in enumerate(r["hits"]) if h in set(r["expected"])][:len(rows)]

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    out = Path(args.out) if args.out else OUT_DIR / f"{stamp}.json"
    out.write_text(json.dumps({"base": base, "repo": str(repo), "rows": rows,
                               "recall@5": avg_recall, "mrr": avg_mrr},
                              ensure_ascii=False, indent=2), encoding="utf-8")
    lines = [f"# 检索质量基准（{len(rows)} 条）", "",
             f"时间：{time.strftime('%Y-%m-%d %H:%M:%S')}　实例：{base}", "",
             f"- 平均 recall@5：**{avg_recall:.3f}**",
             f"- 平均 MRR：**{avg_mrr:.3f}**",
             f"- 平均首次命中位次：{sum(first_hit) / len(first_hit):.2f}" if first_hit else "- 平均首次命中位次：-",
             "", "| query | recall@5 | MRR | hits |", "|---|---|---|---|"]
    for r in rows:
        lines.append(f"| {r['id']} | {r['recall@5']:.2f} | {r['mrr']:.2f} | {', '.join(r['hits']) or '-'} |")
    md = "\n".join(lines) + "\n"
    (OUT_DIR / "latest.md").write_text(md, encoding="utf-8")
    print(f"\n平均 recall@5={avg_recall:.3f} MRR={avg_mrr:.3f}")
    print(f"明细：{out}\n报告：{OUT_DIR / 'latest.md'}")
    sys.exit(1 if avg_recall < args.min_recall else 0)


if __name__ == "__main__":
    main()
