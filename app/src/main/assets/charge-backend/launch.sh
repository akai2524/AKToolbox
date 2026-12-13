#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"

startup_failed() {
    log_backend w "温控引擎 $ENGINE_VERSION 启动失败：$1"
    exit 1
}

[ "$#" -eq 0 ] && [ "$(id -u)" -eq 0 ] && is_pandora && backend_enabled ||
    startup_failed '引擎未启用或运行环境不符'
backend_worker_ready && exit 0
toolbox_installed || startup_failed '无法确认 AK 工具箱已安装'
[ -x "$BUSYBOX" ] || startup_failed 'KernelSU BusyBox 不可用'
export ASH_STANDALONE=1

# A setup shell may exit immediately after this call. Ignore its hangup, detach
# the supervisor and leave the daemon lock to the supervisor itself.
for attempt in 1 2 3; do
    backend_worker_ready && exit 0
    backend_enabled || startup_failed '等待期间引擎已停用'
    (
        trap '' HUP
        exec "$BUSYBOX" setsid "$BUSYBOX" sh "$MODDIR/boot-completed.sh"
    ) </dev/null >/dev/null 2>&1 8>&- 9>&- &
    for interval in 1 2 3 4 5 6 7 8 9 10; do
        backend_worker_ready && exit 0
        sleep 0.2
    done
done
backend_worker_ready || startup_failed '后台进程未能发布首个状态'
