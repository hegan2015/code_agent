#!/usr/bin/env bash
# 停止服务。只杀本项目 PID 文件记录的进程，不动其他 Java 进程。
set -euo pipefail
cd "$(dirname "$0")"

PID_FILE="logs/app.pid"
if [[ ! -f "$PID_FILE" ]]; then
  echo "未找到 $PID_FILE，服务可能未由 run.sh 启动。"
  exit 0
fi
PID="$(cat "$PID_FILE")"
if kill -0 "$PID" 2>/dev/null; then
  kill "$PID"
  for i in $(seq 1 20); do
    kill -0 "$PID" 2>/dev/null || break
    sleep 0.5
  done
  if kill -0 "$PID" 2>/dev/null; then
    echo "优雅停止超时，强制结束 $PID"
    kill -9 "$PID" 2>/dev/null || true
  fi
  echo "已停止（pid $PID）"
else
  echo "进程 $PID 已不存在"
fi
rm -f "$PID_FILE"