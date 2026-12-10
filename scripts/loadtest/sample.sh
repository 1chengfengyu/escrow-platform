#!/usr/bin/env bash
# 加压期间的旁路采样：每轮记一行 时间戳,hikari_pending,hikari_active,mysql_threads_running
#
# 为什么不用 /actuator/prometheus：那份抓取要序列化全部 220+ 个序列，加压时一次
# 抓取经常超过 2 秒，超时就落空。第一版 6 秒一个点、第二版整列为空，都是这个原因。
# 改用 /actuator/metrics/<name> 单指标端点，返回体只有几百字节。
#
# 用法：
#   bash sample.sh 输出文件 "SESSION=xxx" [VM_HOST] [MYSQL_USER] [MYSQL_PASS]
set -u

OUT=${1:?输出文件必填}
COOKIE=${2:?会话 Cookie 必填}
VM_HOST=${3:-192.168.100.128}
MYSQL_USER=${4:-escrow}
MYSQL_PASS=${5:-dev_escrow}

: > "$OUT"

value_of() {
  curl -s --max-time 3 -H "Cookie: $COOKIE" "http://127.0.0.1:8080/actuator/metrics/$1" 2>/dev/null \
    | grep -o '"value":[0-9.]*' | head -1 | cut -d: -f2
}

while true; do
  ts=$(date +%s)
  pending=$(value_of hikaricp.connections.pending)
  active=$(value_of hikaricp.connections.active)
  running=$(ssh -o BatchMode=yes -o ConnectTimeout=3 "lidonghao@${VM_HOST}" \
    "docker exec escrow-mysql mysql -u${MYSQL_USER} -p'${MYSQL_PASS}' -N -e \"show global status like 'Threads_running'\" 2>/dev/null | awk '{print \$2}'" 2>/dev/null)
  echo "${ts},${pending:-},${active:-},${running:-}" >> "$OUT"
  sleep 1
done
