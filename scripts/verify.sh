#!/usr/bin/env bash
# 一键验收：确保服务在跑 → 起隔离辅助实例 → 逐项真实断言（docs/详细设计.md §13）。
set -euo pipefail
cd "$(dirname "$0")/.."

if ! curl -fsS "http://127.0.0.1:${PORT:-8104}/api/health" >/dev/null 2>&1; then
  ./run.sh
fi

if [[ -z "${JAVA_HOME:-}" ]] && [[ -x /usr/libexec/java_home ]]; then
  for v in 21 22 23 24 25 26 27 28; do
    h="$(/usr/libexec/java_home -v "$v" 2>/dev/null || true)"
    if [[ -n "$h" ]]; then export JAVA_HOME="$h"; break; fi
  done
fi

exec python3 scripts/verify.py "$@"