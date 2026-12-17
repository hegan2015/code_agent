#!/usr/bin/env bash
# 回归门禁：对隔离后端跑全量 AB，通过率低于阈值即失败。
# 用法：CODEAGENT_BASE=http://localhost:8115 BENCH_MIN_PASS=0.60 scripts/bench_ci.sh
set -euo pipefail
cd "$(dirname "$0")/.."

BASE="${CODEAGENT_BASE:-http://localhost:8115}"
MIN="${BENCH_MIN_PASS:-0.60}"
REPEAT="${BENCH_REPEAT:-1}"
TURN_MODEL="${TURN_MODEL-local-stub}"
STAMP="$(date +%Y%m%d-%H%M%S)"
OUT="reports/ab-ci-${STAMP}.json"
mkdir -p reports

echo "AB 基线：base=${BASE} repeat=${REPEAT} min_pass=${MIN}"
python3 scripts/ab_bench.py --base "${BASE}" --models auto --repeat "${REPEAT}" --out "${OUT}" || true

echo "收尾轮回归：turn_bench model=${TURN_MODEL:-auto}"
python3 scripts/turn_bench.py --base "${BASE}" --model "${TURN_MODEL}"

python3 - "${OUT}" "${MIN}" <<'PY'
import json, sys
path, minimum = sys.argv[1], float(sys.argv[2])
rows = json.load(open(path, encoding="utf-8"))["rows"]
if not rows:
    print("没有评测行，判失败")
    sys.exit(1)
passes = sum(1 for r in rows if r["pass"])
rate = passes / len(rows)
print(f"通过率 {passes}/{len(rows)} = {rate:.1%}（阈值 {minimum:.0%}）")
kinds = {}
for r in rows:
    if not r["pass"]:
        kinds[r.get("fail_kind") or "其他"] = kinds.get(r.get("fail_kind") or "其他", 0) + 1
if kinds:
    print("失败归因：" + "，".join(f"{k} {v}" for k, v in sorted(kinds.items(), key=lambda x: -x[1])))
sys.exit(0 if rate >= minimum else 1)
PY
