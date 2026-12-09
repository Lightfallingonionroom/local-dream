#!/bin/sh
# 逐个跑配置，带温度/内存守门，结果追加到 /root/llm/run.log
cd /root/llm
export BENCH_OUT=/root/llm/bench_out.json
: > /root/llm/run.log
echo "run start $(date)" >> /root/llm/run.log
echo '=== MEM_SNAP ===' >> /root/llm/run.log
grep -E 'MemAvailable|SwapFree' /proc/meminfo >> /root/llm/run.log
for t in D E G H; do
  sh /root/llm/therm.sh >> /root/llm/run.log 2>&1
  echo "--- START $t ---" >> /root/llm/run.log
  BENCH_OUT=/root/llm/bench_$t.json timeout 900 python3 bench_final.py one:$t >> /root/llm/run.log 2>&1
  echo "--- END $t rc=$? ---" >> /root/llm/run.log
  grep -E 'MemAvailable' /proc/meminfo >> /root/llm/run.log
  sh /root/llm/therm.sh >> /root/llm/run.log 2>&1
  sleep 20
done
echo "run done $(date)" >> /root/llm/run.log
