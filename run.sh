#!/usr/bin/env bash
# 一键启动：自动选 JDK 21+、按需构建、后台起服务、等健康检查通过再返回。
set -euo pipefail
cd "$(dirname "$0")"

PORT="${PORT:-8104}"
HOME_DIR="${CODEAGENT_HOME:-$HOME/.codeagent}"
WORKSPACE="${CODEAGENT_WORKSPACE:-$HOME/codeagent-workspace}"
LOG_DIR="logs"
JAR="target/code-agent-1.0.0.jar"

pick_java() {
  if [[ -n "${JAVA_HOME:-}" ]] && "$JAVA_HOME/bin/java" -version 2>&1 | grep -qE '"(2[1-9]|[3-9][0-9])'; then
    echo "$JAVA_HOME"; return 0
  fi
  if [[ -x /usr/libexec/java_home ]]; then
    for v in 21 22 23 24 25 26 27 28; do
      local h
      h="$(/usr/libexec/java_home -v "$v" 2>/dev/null || true)"
      if [[ -n "$h" ]]; then echo "$h"; return 0; fi
    done
  fi
  for d in "$HOME/Library/Java/JavaVirtualMachines"/*/Contents/Home /Library/Java/JavaVirtualMachines/*/Contents/Home; do
    [[ -x "$d/bin/java" ]] || continue
    if "$d/bin/java" -version 2>&1 | grep -qE '"(2[1-9]|[3-9][0-9])'; then echo "$d"; return 0; fi
  done
  return 1
}

JH="$(pick_java)" || { echo "未找到 JDK 21+（虚拟线程必需）。请安装 JDK 21 或更高版本后重试。" >&2; exit 1; }
export JAVA_HOME="$JH"
echo "JDK: $("$JAVA_HOME/bin/java" -version 2>&1 | head -1)"

mkdir -p "$LOG_DIR" "$WORKSPACE" "$HOME_DIR"

if curl -fsS "http://127.0.0.1:$PORT/api/health" >/dev/null 2>&1; then
  echo "已在运行：http://127.0.0.1:$PORT  （如需重启请先 ./stop.sh）"
  exit 0
fi

need_build=1
if [[ -f "$JAR" ]]; then
  newest_src="$(find src pom.xml -type f -newer "$JAR" -print -quit 2>/dev/null || true)"
  [[ -z "$newest_src" ]] && need_build=0
fi
if [[ "$need_build" == 1 ]]; then
  echo "构建中（首次约 1-2 分钟）…"
  ./mvnw -o -q -DskipTests package
fi

MODEL_ARGS=()
if [[ -n "${CODEAGENT_MODEL:-}" ]]; then
  MODEL_ARGS+=(--codeagent.model="$CODEAGENT_MODEL")
fi

# 用独立会话（setsid）启动：nohup 只挡 SIGHUP，进程仍在启动它的 shell 进程组里，
# Qoder/终端退出时按进程组清理会把后端一起带走；新会话后与启动方彻底解耦。
nohup python3 -c 'import os,sys; os.setsid(); os.execv(sys.argv[1], sys.argv[1:])' \
  "$JAVA_HOME/bin/java" -jar "$JAR" \
  --server.port="$PORT" \
  --codeagent.home="$HOME_DIR" \
  --codeagent.workspace="$WORKSPACE" \
  "${MODEL_ARGS[@]+"${MODEL_ARGS[@]}"}" \
  > "$LOG_DIR/app.log" 2>&1 &
echo $! > "$LOG_DIR/app.pid"

for i in $(seq 1 60); do
  if curl -fsS "http://127.0.0.1:$PORT/api/health" >/dev/null 2>&1; then
    echo "就绪：http://127.0.0.1:$PORT"
    echo "默认模型 $(curl -fsS "http://127.0.0.1:$PORT/api/health" | python3 -c 'import json,sys;print(json.load(sys.stdin)["default_model"])')（codeagent.model，可被 CODEAGENT_MODEL 覆盖）。接真实模型见 README「模型与 Key」。"
    echo "日志：$LOG_DIR/app.log   停止：./stop.sh   验收：./scripts/verify.sh"
    exit 0
  fi
  sleep 1
done

echo "启动超时，最后 40 行日志：" >&2
tail -40 "$LOG_DIR/app.log" >&2
exit 1