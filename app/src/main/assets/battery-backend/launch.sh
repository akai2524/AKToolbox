#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"

[ "$(id -u)" -eq 0 ] && backend_enabled || exit 1
worker_ready && exit 0
[ -x "$BUSYBOX" ] || exit 1
export ASH_STANDALONE=1
mkdir -p "$DATA" || exit 1

for attempt in 1 2 3; do
    worker_ready && exit 0
    backend_enabled || exit 1
    (
        trap '' HUP
        exec "$BUSYBOX" setsid "$BUSYBOX" sh "$MODDIR/daemon.sh"
    ) </dev/null >/dev/null 2>&1 8>&- 9>&- &
    for i in 1 2 3 4 5 6 7 8 9 10; do
        worker_ready && exit 0
        sleep 0.2
    done
done
worker_ready
