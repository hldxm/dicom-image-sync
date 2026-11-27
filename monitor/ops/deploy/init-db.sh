#!/bin/sh
# 首次部署执行一次：建库、建账号授权（幂等，重复执行安全）。
# 表不由本脚本建——schema 唯一事实源在服务代码（TrendSampler#ensureTables，
# 首次启动自动 CREATE TABLE IF NOT EXISTS，升级时自动 ALTER 补列如 first_id），
# 跑完本脚本紧接着 sh start.sh 即完成全部初始化。
# 监控账号密码取自同目录 monitor.env 的 SYNC_MONITOR_MON_PASSWORD——密码单一来源，
# 建完即与运行时一致，无需两处填写。root 密码交互输入（stty 关回显，MYSQL_PWD
# 传给 mysql 不进 ps），不落任何文件。
# 后续发版只需传新 jar + sh redeploy.sh，数据库不再碰。
cd "$(dirname "$0")" || exit 1
if [ ! -f monitor.env ]; then
  echo "缺少 monitor.env（先复制 monitor.env.example 填好）"
  exit 1
fi
. ./monitor.env
printf "MySQL root 密码: "
if [ -t 0 ]; then
  trap 'stty echo' EXIT
  stty -echo
fi
IFS= read -r ROOT_PW || exit 1
if [ -t 0 ]; then
  stty echo
  trap - EXIT
fi
echo
# Quote the password once for the SQL mode used by this session.
: "${SYNC_MONITOR_MON_PASSWORD:?monitor.env must set SYNC_MONITOR_MON_PASSWORD}"
password_literal=$(
  printf "'"
  printf '%s' "$SYNC_MONITOR_MON_PASSWORD" | sed "s/'/''/g"
  printf "'"
)
MYSQL_PWD="$ROOT_PW" mysql --binary-mode -h127.0.0.1 -P3306 -uroot <<SQL
SET SESSION sql_mode = 'NO_BACKSLASH_ESCAPES';
CREATE DATABASE IF NOT EXISTS sync_monitor DEFAULT CHARSET utf8mb4;
CREATE USER IF NOT EXISTS 'sync_monitor'@'127.0.0.1' IDENTIFIED BY $password_literal;
ALTER USER 'sync_monitor'@'127.0.0.1' IDENTIFIED BY $password_literal;
GRANT SELECT ON 360_db.sync_job         TO 'sync_monitor'@'127.0.0.1';
GRANT SELECT ON 360_db.sync_artifact    TO 'sync_monitor'@'127.0.0.1';
GRANT SELECT ON 360_db.sync_artifact_reuse TO 'sync_monitor'@'127.0.0.1';
GRANT SELECT ON 360_db.sync_series      TO 'sync_monitor'@'127.0.0.1';
GRANT SELECT ON 360_db.sync_event       TO 'sync_monitor'@'127.0.0.1';
GRANT SELECT ON 360_db.sync_scan_cursor TO 'sync_monitor'@'127.0.0.1';
GRANT SELECT ON 360_db.sync_scan_chunk  TO 'sync_monitor'@'127.0.0.1';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER ON sync_monitor.* TO 'sync_monitor'@'127.0.0.1';
FLUSH PRIVILEGES;
SQL
RC=$?
[ "$RC" -eq 0 ] && echo "库/账号就绪；表将在服务首次启动时自动创建"
exit "$RC"
