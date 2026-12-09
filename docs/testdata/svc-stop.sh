#!/bin/sh
# 先杀守护循环，再杀 llama-server，不会误杀执行命令的 shell 自己
kill_ps() {
  ps -eo pid,args 2>/dev/null | grep "$1" | grep -v grep | grep -v stop.sh | awk '{print $1}' | while read p; do
    kill -9 "$p" 2>/dev/null && echo "killed $p ($1)"
  done
}
kill_ps "svc/run.sh"
kill_ps "llama-server"
echo done
