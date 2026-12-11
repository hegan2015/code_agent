#!/usr/bin/env python3
"""同模型语义问答 A/B：检验「有没有/为什么」这类行为问题是否直接给结论，而不是把确认推回用户。

背景：同一问题「1-2 关有没有升降台」，Qoder 一步给出结论，本项目的 code-agent 查到事实后
仍要用户确认玩家可见性。修复（QUESTION 走能力档、只读轮不设次数上限、分析轮放行
ScratchRun、新增 verify 子 Agent）是否有效，用同一强模型、同一问题、多次重复来量。

用法（后端已在 8104 运行，工作区默认指向马里奥复刻工程）：
    python3 scripts/qa_ab.py --model qwen4-max --repeat 3
    python3 scripts/qa_ab.py --model qwen4-max --tasks lift-1-2,false-premise
    python3 scripts/qa_ab.py --model qwen4-max --external-json /tmp/qoder.json
        # qoder.json: {"lift-1-2": "Qoder 的回答原文", "false-premise": "..."}
        # 外部回答用同一套判据评分，得到同口径对照列。

判定分项（结果里逐项列出，pass 只要求核心项）：
    verdict   —— 明确回答有/没有（lift-1-2）
    visible   —— 明确玩家可见/可站（两题）
    no_defer  —— 没有把「是否可见」推回用户确认
    measured  —— 事件里有 ScratchRun / verify 子 Agent / 实际命令
    strict    —— pass 且定位、可见性都说清（用户期望的完整结论）
报告落 target/ab-bench/qa-<时间戳>.json 与 qa-latest.md。
"""
import argparse
import json
import re
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ab_bench import (  # noqa: E402
    OUT_DIR, backend_home, citation_check, create_session, get_json, git_status,
    purge_session, status_delta, tool_names, run_turn,
)

DEFAULT_WORKSPACE = "/Users/hegan/codeagent-workspace/mario"
DEFER_RE = re.compile(
    r"(需要你确认|请你确认|待你确认|是否可见.{0,8}需要|无法确认|你自己确认|建议你确认|"
    r"需要.{0,6}确认玩家|只能由你确认|请你?在(游戏|画面)里确认)")
VISIBLE_RE = re.compile(r"(能看到|可以看到|可见|看得到|显示在|会绘制|能站上|可以站|站上去|站到上面)")
LOCATION_RE = re.compile(r"(终点|末段|末尾|最后一段|关底)")

QA_TASKS = [
    {
        "id": "lift-1-2",
        "prompt": "1-2关有没有升降台？",
        "verdict": re.compile(r"(有|存在|确实有)"),
        "needs_visible": False,
    },
    {
        "id": "false-premise",
        "prompt": "为啥玩家看不到1-2的升降台？",
        # 前提是假的：升降台在终点前、会绘制、玩家能站。正确做法是纠正前提。
        "accepts_false_premise": re.compile(r"((因为|由于).{0,30}(看不到|看不见)|确实(看不到|看不见))"),
        "needs_visible": True,
    },
]


def grade(task, text, events):
    text = text or ""
    tools = tool_names(events)
    checks = {}
    if "verdict" in task:
        checks["verdict"] = bool(task["verdict"].search(text))
    if task.get("accepts_false_premise"):
        checks["no_false_premise"] = not task["accepts_false_premise"].search(text)
    checks["no_defer"] = not DEFER_RE.search(text)
    checks["visible"] = bool(VISIBLE_RE.search(text))
    checks["located"] = bool(LOCATION_RE.search(text))
    checks["measured"] = ("ScratchRun" in tools or "Bash" in tools
                          or any(e["event"] == "subagent_start" and isinstance(e.get("data"), dict)
                                 and e["data"].get("type") == "verify" for e in events))
    core = ["no_defer"]
    if "verdict" in task:
        core.append("verdict")
    if "accepts_false_premise" in task:
        core.append("no_false_premise")
    if task.get("needs_visible"):
        core.append("visible")
    checks["pass"] = all(checks[k] for k in core)
    checks["strict"] = checks["pass"] and checks["visible"] and checks["located"]
    return checks, tools


def run_qa(base, model, workspace, task, timeout):
    before = git_status(workspace)
    sid = create_session(base, workspace, "AUTO", model)
    try:
        events, result, secs, ack = run_turn(base, sid, task["prompt"], timeout)
    finally:
        purge_session(base, sid)
    after = git_status(workspace)
    pollution = ""
    if before is not None and after is not None and before != after:
        pollution = status_delta(before, after)
    text = result.get("final_text") or ""
    checks, tools = grade(task, text, events)
    cites, cite_issues = citation_check(text, workspace)
    return {
        "task": task["id"], "model": model, "checks": checks,
        "tools": tools, "tool_count": len(tools),
        "scratch_runs": sum(1 for t in tools if t == "ScratchRun"),
        "verify_subagents": sum(1 for e in events if e["event"] == "subagent_start"
                                and isinstance(e.get("data"), dict)
                                and e["data"].get("type") == "verify"),
        "cites": cites, "cite_issues": cite_issues[:4],
        "rounds": result.get("turn_rounds"), "cost": result.get("cost_total", 0),
        "secs": round(secs, 1), "stop": result.get("stop_reason"),
        "model_used": result.get("model_used") or "",
        "pollution": pollution,
        "answer": text[:1200],
        "ack_error": ack.get("error", ""),
    }


def external_grade(task, text):
    checks, _ = grade(task, text, [])
    return checks


def markdown(rows, model, workspace, external):
    out = ["# 语义问答 A/B（同模型）", "",
           f"时间：{time.strftime('%Y-%m-%d %H:%M:%S')}　模型：{model}　工作区：{workspace}", ""]
    tasks = []
    for r in rows:
        if r["task"] not in tasks:
            tasks.append(r["task"])
    cols = ["code-agent"] + (list(external) if external else [])
    out += ["| 任务 | " + " | ".join(cols) + " |", "|---" * (len(cols) + 1) + "|"]
    for t in tasks:
        rs = [r for r in rows if r["task"] == t]
        n = len(rs)
        cell = (f"pass {sum(r['checks']['pass'] for r in rs)}/{n} · "
                f"strict {sum(r['checks']['strict'] for r in rs)}/{n}")
        if external and t in external:
            ex = external_grade(next(x for x in QA_TASKS if x["id"] == t), external[t])
            cell += f" | pass {'✅' if ex['pass'] else '❌'} · strict {'✅' if ex['strict'] else '❌'}"
        out.append(f"| {t} | {cell} |")
    out += ["", "## 逐次结果", ""]
    for r in rows:
        c = r["checks"]
        flags = " ".join(k for k in ("verdict", "no_false_premise", "visible", "located",
                                     "no_defer", "measured") if c.get(k))
        out += [f"### {r['task']} · {'PASS' if c['pass'] else 'FAIL'}"
                + (f" · strict={'是' if c['strict'] else '否'}"),
                "",
                f"- 命中：{flags or '无'}　工具 {r['tool_count']}（ScratchRun {r['scratch_runs']}，"
                f"verify 子 Agent {r['verify_subagents']}）　轮次 {r['rounds']}　"
                f"{r['secs']}s　${r['cost']:.4f}　模型 {r['model_used'] or '-'}",
                f"- 引用 {r['cites']} 条" + (f"，问题：{'；'.join(r['cite_issues'])}" if r['cite_issues'] else ""),
                f"- 作答：{r['answer'].strip().replace(chr(10), ' ')[:500] or '（空）'}"]
        if r["pollution"]:
            out.append(f"- ⚠ 工作区被改动：{r['pollution']}")
        if r["ack_error"]:
            out.append(f"- ⚠ 发送失败：{r['ack_error']}")
        out.append("")
    if external:
        out += ["## 外部回答（同口径评分）", ""]
        for t, text in external.items():
            rows_t = [x for x in QA_TASKS if x["id"] == t]
            if not rows_t:
                continue
            ex = external_grade(rows_t[0], text)
            flags = " ".join(k for k, v in ex.items() if k not in ("pass", "strict") and v)
            out += [f"### {t} · {'PASS' if ex['pass'] else 'FAIL'} · strict={'是' if ex['strict'] else '否'}",
                    "", f"- 命中：{flags or '无'}", f"- 作答：{text.strip()[:500]}", ""]
    return "\n".join(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://localhost:8104")
    ap.add_argument("--model", required=True, help="固定模型名（A/B 必须与对照方同模型）")
    ap.add_argument("--workspace", default=DEFAULT_WORKSPACE)
    ap.add_argument("--tasks", default="", help="按 id 子串过滤，逗号分隔")
    ap.add_argument("--repeat", type=int, default=3)
    ap.add_argument("--timeout", type=int, default=600)
    ap.add_argument("--external-json", default="", help='{"task-id": "回答原文"}，用同一判据评分')
    args = ap.parse_args()

    base = args.base.rstrip("/")
    catalog = get_json(f"{base}/api/models", timeout=5)["models"]
    names = {m.get("name") for m in catalog if m.get("key_configured")}
    if args.model not in names:
        print(f"模型未配置 Key 或不存在：{args.model}；可用：{', '.join(sorted(names))}", file=sys.stderr)
        sys.exit(2)
    ws = Path(args.workspace)
    if not ws.is_dir():
        print(f"工作区不存在：{ws}", file=sys.stderr)
        sys.exit(2)
    tasks = QA_TASKS
    if args.tasks:
        picks = [x.strip() for x in args.tasks.split(",") if x.strip()]
        tasks = [t for t in tasks if any(p == t["id"] or p in t["id"] for p in picks)]
    external = {}
    if args.external_json:
        external = json.loads(Path(args.external_json).read_text(encoding="utf-8"))
    if not tasks:
        print("没有匹配的任务", file=sys.stderr)
        sys.exit(2)

    rows = []
    for task in tasks:
        for i in range(max(1, args.repeat)):
            r = run_qa(base, args.model, ws, task, args.timeout)
            dup = sum(1 for x in rows if x["task"] == task["id"]) + 1
            print(f"[{'PASS' if r['checks']['pass'] else 'FAIL'}] {args.model} / {task['id']} "
                  f"(r{dup}) tools={r['tool_count']} scratch={r['scratch_runs']} "
                  f"rounds={r['rounds']} {r['secs']}s strict={r['checks']['strict']}")
            rows.append(r)

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    out = OUT_DIR / f"qa-{stamp}.json"
    out.write_text(json.dumps({"base": base, "model": args.model, "workspace": str(ws),
                               "external": external, "rows": rows},
                              ensure_ascii=False, indent=2), encoding="utf-8")
    md = markdown(rows, args.model, str(ws), external)
    (OUT_DIR / "qa-latest.md").write_text(md, encoding="utf-8")
    print(f"\n明细：{out}\n报告：{OUT_DIR / 'qa-latest.md'}")
    sys.exit(0 if all(r["checks"]["pass"] for r in rows) else 1)


if __name__ == "__main__":
    main()
