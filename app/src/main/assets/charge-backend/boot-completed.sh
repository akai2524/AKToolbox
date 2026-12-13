#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"

supervisor_failed() {
    log_backend w "温控引擎 $ENGINE_VERSION 监督器未就绪：$1"
    exit 1
}

[ "$(id -u)" -eq 0 ] && is_pandora && backend_enabled && mkdir -p "$DATA" ||
    supervisor_failed '运行环境或数据目录不可用'
exec 9<> "$DATA/daemon.lock" || supervisor_failed '无法打开后台锁'
flock -n 0 <&9 || exit 1
backend_enabled || exit 1

# A worker left behind by an interrupted supervisor must finish cleanup before
# another worker can apply charger controls.
if IFS=' ' read -r previous_version previous_worker remaining 2>/dev/null < "$WORKER_READY" &&
    uint "$previous_version"; then
    previous_daemon="$CHARGE_ROOT/engine-$previous_version/daemon.sh"
    for interval in 1 2 3 4 5 6 7 8 9 10; do
        backend_process_matches "$previous_worker" "$previous_daemon" || break
        sleep 0.2
    done
    if backend_process_matches "$previous_worker" "$previous_daemon"; then
        supervisor_failed '上一轮后台进程尚未退出'
    fi
fi
rm -f "$WORKER_READY" || supervisor_failed '无法清除旧的就绪标记'

boot_id=$(read_node /proc/sys/kernel/random/boot_id)
[ -n "$boot_id" ] || supervisor_failed '无法读取本次开机标识'
if [ "$boot_id" != "$(read_node "$DATA/boot_id")" ]; then
    # Kernel votes reset on reboot. A previous boot's values are now stale.
    rm -f "$DATA/session" "$DATA/status" "$DATA/owned_pause" "$DATA/owned_gear" \
        "$DATA/owned_current" "$DATA/owned_current2" "$DATA/owned_thermal" \
        "$DATA/thermal_heartbeat" "$DATA"/mode.*
    atomic_write "$DATA/boot_id" "$boot_id" || supervisor_failed '无法保存本次开机标识'
fi

monitor_toolbox() {
    local missing=0 timer=
    trap '[ -z "$timer" ] || kill "$timer" 2>/dev/null; exit 0' TERM
    while backend_enabled; do
        sleep 15 &
        timer=$!
        wait "$timer" || return 1
        timer=
        backend_enabled || return 0
        toolbox_installed
        case "$?" in
            1) missing=$((missing + 1)) ;;
            *) missing=0 ;;
        esac
        if [ "$missing" -ge 2 ]; then
            backend_enabled && : > "$DATA/stopping"
            return 0
        fi
    done
}

thermal_guard_expired() {
    [ -e "$DATA/owned_thermal" ] || return 1
    local last now
    last=$(read_node "$DATA/thermal_heartbeat")
    now=$(uptime_seconds)
    # Normal handback may remove both files while this check is in progress.
    [ -e "$DATA/owned_thermal" ] || return 1
    uint "$last" && uint "$now" || return 0
    [ "$now" -lt "$last" ] || [ "$((now - last))" -ge 7 ]
}

worker= monitor= recorder=
stop_worker() {
    if [ -n "$worker" ]; then
        clear_worker_ready "$worker"
        kill -KILL "$worker" 2>/dev/null || true
        wait "$worker" 2>/dev/null || true
        worker=
    fi
    sh "$MODDIR/daemon.sh" cleanup 9>&-
}

finish_supervisor() {
    local restored
    trap '' INT TERM HUP
    if [ -n "$monitor" ]; then kill -TERM "$monitor" 2>/dev/null || true; fi
    stop_worker
    restored=$?
    if [ -n "$recorder" ]; then
        kill -TERM "$recorder" 2>/dev/null || true
        wait "$recorder" 2>/dev/null || true
    fi
    if [ -n "$monitor" ]; then wait "$monitor" 2>/dev/null || true; fi
    return "$restored"
}

trap 'finish_supervisor; exit $?' INT TERM
export SCREENON_SUPERVISED=1 SCREENON_SUPERVISOR_PID=$$
monitor_toolbox 9>&- &
monitor=$!
sh "$MODDIR/history.sh" record </dev/null >/dev/null 2>&1 9>&- &
recorder=$!

while backend_enabled; do
    "$BUSYBOX" sh "$MODDIR/daemon.sh" 9>&- &
    worker=$!
    while kill -0 "$worker" 2>/dev/null; do
        if ! backend_enabled || thermal_guard_expired; then
            stop_worker
            break
        fi
        sleep 1
    done
    if [ -n "$worker" ]; then
        wait "$worker" 2>/dev/null
        if backend_enabled; then
            log_backend w "温控引擎 $ENGINE_VERSION 工作进程提前退出，准备重启"
        fi
        clear_worker_ready "$worker"
    fi
    worker=
    backend_enabled || break
    # A stock/slow worker can recover its live cable and manual selection.
    # Fast control still follows the existing full rollback on worker loss.
    token=$(read_node "$DATA/session")
    selected=
    if valid_token "$token" && [ -r "$DATA/mode.$token" ]; then
        read -r selected revision < "$DATA/mode.$token"
    fi
    if ! valid_token "$token" || [ "$selected" = fast ] || [ -e "$DATA/owned_thermal" ] ||
        [ "$(usb_state)" != 1 ]; then
        sh "$MODDIR/daemon.sh" cleanup 9>&-
    fi
    sleep 2
done
finish_supervisor
