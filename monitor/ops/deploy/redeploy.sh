#!/bin/sh
# 换包：tar 把新 sync-monitor.jar 解到本目录即完成覆盖（jar 与脚本、monitor.env 同目录，
# 不需要拷去别处），再执行本脚本（停旧进程 → 起新进程 → 冒烟）
cd "$(dirname "$0")" || exit 1
OLD=$(ss -tlnp 2>/dev/null | grep ':18090 ' | grep -o 'pid=[0-9]*' | head -1 | cut -d= -f2)
if [ -n "$OLD" ]; then
  # Only stop the process launched by start.sh from this deployment directory.
  if [ "$(readlink "/proc/$OLD/cwd")" != "$(pwd -P)" ] ||
     ! tr '\000' '\n' < "/proc/$OLD/cmdline" |
       awk 'prev == "-jar" && $0 == "sync-monitor.jar" { found=1 } { prev=$0 } END { exit !found }'; then
    echo "18090 已被其他进程占用，请核对服务目录和启动参数。" >&2
    exit 1
  fi
  kill "$OLD" || exit 1
  for i in 1 2 3 4 5; do
    ss -tlnp 2>/dev/null | grep -q ':18090 ' || break
    sleep 1
  done
fi
sh start.sh || exit 1
# live 首启要连双数据源并建表，比 mock 慢；短睡眠冒烟会虚报 000
sleep 15
# 冒烟是发布门禁：失败要非零退出，不能只打印状态码。
# HTTP 200 不等于业务恢复——采集失败会转成 warnings 正常返回 200（降级形态），
# 必须连 mode=live 与空 warnings 一起校验
fail() { echo "smoke FAIL: $1" >&2; exit 1; }
META=$(curl -s --max-time 10 http://127.0.0.1:18090/api/meta) || fail "meta 请求失败（进程未起或端口不通）"
echo "$META" | grep -q '"mode":"live"' || fail "mode 不是 live：$META"
echo "smoke meta: live OK"
# overview 才真正打业务库（首查含限窗聚合，秒级属正常）
BODY=$(curl -s --max-time 25 -w '\n%{http_code} %{time_total}' http://127.0.0.1:18090/api/overview) \
  || fail "overview 请求失败/超时（25 秒预算内未返回）"
STATUS=$(echo "$BODY" | tail -n 1)
CODE=${STATUS%% *}
[ "$CODE" = "200" ] || fail "overview http $CODE"
echo "$BODY" | grep -q '"warnings":\[\]' \
  || fail "overview 存在采集降级 warnings（黄条 ≠ 部署成功）：$(echo "$BODY" | head -c 300)"
echo "smoke overview: http 200 ${STATUS#* }s，无降级告警"
