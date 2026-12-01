#!/usr/bin/env bash
# Docker 停机信号交给 Doris 的优雅停止命令。
set -euo pipefail
role=${1:?请选择 fe 或 be}
case "$role" in fe|be) ;; *) exit 2 ;; esac
bin_dir="/opt/apache-doris/$role/bin"
bash "$bin_dir/start_$role.sh" --console &
child=$!
stop_role() {
    trap - TERM INT
    bash "$bin_dir/stop_$role.sh" --grace || kill -TERM "$child" 2>/dev/null || true
    wait "$child" || true
    exit 0
}
trap stop_role TERM INT
wait "$child"
