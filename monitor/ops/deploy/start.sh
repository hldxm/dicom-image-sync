#!/bin/sh
# 启动 sync-monitor：环境变量全部来自同目录 monitor.env（首次部署照 monitor.env.example 填好后放服务器）
cd "$(dirname "$0")" || exit 1
if [ ! -f monitor.env ]; then
  echo "缺少 monitor.env（参考 monitor.env.example 填写）"
  exit 1
fi
# set -a：source 进来的变量自动 export，java 子进程才拿得到（否则 mode 等全部回落缺省 mock）
set -a
. ./monitor.env
set +a
# 端口被占直接说明旧进程还在，先跑 redeploy.sh 或手工处理，不重复起
if ss -tlnp 2>/dev/null | grep -q ':18090 '; then
  echo "18090 已被占用，疑似旧进程未停："
  ss -tlnp | grep ':18090 '
  exit 1
fi
setsid java -jar sync-monitor.jar > sync-monitor.log 2>&1 < /dev/null &
echo "started，日志 sync-monitor.log"
