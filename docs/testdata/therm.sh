#!/bin/sh
# 只取真实 CPU 核心节点：cpu-*-*-* / cpullc-* / qmx-*
tmax=0; tmaxn=none; sum=0; cnt=0
for z in /sys/class/thermal/thermal_zone*; do
  n=$(cat $z/type 2>/dev/null); t=$(cat $z/temp 2>/dev/null)
  [ -z "$t" ] && continue
  case "$n" in *trip*|sys-therm*|ddr|video|camera*|nsphvx*) continue;; esac
  case "$n" in cpu-*|cpullc-*|qmx-*) ;; *) continue;; esac
  c=$((t/1000))
  [ $c -le 0 ] && continue
  [ $c -gt 120 ] && continue
  sum=$((sum+c)); cnt=$((cnt+1))
  if [ $c -gt $tmax ]; then tmax=$c; tmaxn=$n; fi
done
avg=0; [ $cnt -gt 0 ] && avg=$((sum/cnt))
f6=$(cat /sys/devices/system/cpu/cpu6/cpufreq/scaling_cur_freq 2>/dev/null); [ -z "$f6" ] && f6=0
m6=$(cat /sys/devices/system/cpu/cpu6/cpufreq/cpuinfo_max_freq 2>/dev/null); { [ -z "$m6" ] || [ "$m6" = "0" ]; } && m6=3801600
f7=$(cat /sys/devices/system/cpu/cpu7/cpufreq/scaling_cur_freq 2>/dev/null); [ -z "$f7" ] && f7=0
f0=$(cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq 2>/dev/null); [ -z "$f0" ] && f0=0
m0=$(cat /sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq 2>/dev/null); { [ -z "$m0" ] || [ "$m0" = "0" ]; } && m0=3321600
echo "T=${tmax}C avg=${avg}C($cnt节点,峰值$tmaxn) BIG6=$((f6/1000))M/$((f6*100/m6))% BIG7=$((f7/1000))M MID0=$((f0/1000))M/$((f0*100/m0))%"
