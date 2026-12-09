#!/bin/sh
# 本地无审查 RP 模型服务：撞了就拉起，崩溃 3 秒后重启
# 用：./run.sh  /  环境变量 MODEL 切模型
set -u
cd /root/llm

BIN=/root/llm/llama.cpp/build-sme/bin/llama-server
[ -x "$BIN" ] || BIN=/root/llm/llama.cpp/build/bin/llama-server

# 默认主模：Hauhau（人格最稳）
MODEL="${MODEL:-/root/llm/hauhau-4b-unc-q4km.gguf}"
case "$MODEL" in
  dsv|dsv4|heretic) MODEL=/root/llm/dsv4pro-4b-heretic-q4km.gguf ;;
  hauhau|main|"") MODEL=/root/llm/hauhau-4b-unc-q4km.gguf ;;
esac

PORT="${PORT:-8899}"
CTX="${CTX:-8192}"
THREADS="${THREADS:-6}"
BATCH_THREADS="${BATCH_THREADS:-8}"
ALIAS="${ALIAS:-ling}"

if [ ! -f "$MODEL" ]; then
  echo "[llm] 模型不存在: $MODEL"
  exit 1
fi

while true; do
  echo "[llm] 启动 $(date '+%H:%M:%S') model=$(basename "$MODEL")"
  "$BIN" \
    -m "$MODEL" \
    --host 127.0.0.1 --port "$PORT" \
    --alias "$ALIAS" \
    -c "$CTX" \
    -t "$THREADS" -tb "$BATCH_THREADS" \
    --jinja --no-warmup \
    -fa on -ctk q8_0 -ctv q8_0 \
    --spec-type ngram-map-k \
    --no-webui
  code=$?
  echo "[llm] 退出 code=$code，3 秒后重启"
  sleep 3
done
