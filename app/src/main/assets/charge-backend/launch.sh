#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"

[ "$#" -eq 0 ] && [ "$(id -u)" -eq 0 ] && is_pandora && backend_enabled || exit 1
mkdir -p "$DATA" && : >> "$DATA/daemon.lock" || exit 1

daemon_lock_available() (
    exec 9<> "$DATA/daemon.lock" || return 1
    flock -n 0 <&9
)

# The supervisor acquires this same lock. Concurrent launch requests can only start one.
daemon_lock_available || exit 0
toolbox_installed || exit 1
busybox=/data/adb/ksu/bin/busybox
[ -x "$busybox" ] || exit 1
export ASH_STANDALONE=1
"$busybox" setsid "$busybox" sh "$MODDIR/boot-completed.sh" </dev/null >/dev/null 2>&1 &

# Confirm that a supervisor took the lock without keeping the caller attached to it.
for delay in 1 2 3 4 5 6 7 8 9 10; do
    daemon_lock_available || exit 0
    sleep 0.1
done
daemon_lock_available && exit 1
exit 0
