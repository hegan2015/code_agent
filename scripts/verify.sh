#!/usr/bin/env bash
# 一键验收：起全隔离验收实例（home/工作区全在 target/ 下，不触碰用户 8104 服务与 ~/.codeagent）
# → 逐项真实断言（docs/详细设计.md §13）。前置：./mvnw -o -DskipTests package
set -euo pipefail
cd "$(dirname "$0")/.."

if [[ -z "${JAVA_HOME:-}" ]] && [[ -x /usr/libexec/java_home ]]; then
  for v in 21 22 23 24 25 26 27 28; do
    h="$(/usr/libexec/java_home -v "$v" 2>/dev/null || true)"
    if [[ -n "$h" ]]; then export JAVA_HOME="$h"; break; fi
  done
fi

exec python3 scripts/verify.py "$@"