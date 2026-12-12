#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"

[ "$(id -u)" -eq 0 ] && is_pandora && backend_enabled && mkdir -p "$DATA" || exit 1
exec 9<> "$DATA/daemon.lock" || exit 1
flock -n 0 <&9 || exit 1
backend_enabled || exit 1

boot_id=$(read_node /proc/sys/kernel/random/boot_id)
[ -n "$boot_id" ] || exit 1
if [ "$boot_id" != "$(read_node "$DATA/boot_id")" ]; then
    # Kernel votes reset on reboot. A previous boot's values are now stale.
    rm -f "$DATA/session" "$DATA/status" "$DATA/owned_pause" "$DATA/owned_gear" \
        "$DATA/owned_current" "$DATA/owned_current2" "$DATA/owned_thermal" \
        "$DATA/thermal_heartbeat" "$DATA"/mode.*
    atomic_write "$DATA/boot_id" "$boot_id" || exit 1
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

trap 'finish_supervisor; exit $?' INT TERM HUP
export SCREENON_SUPERVISED=1
monitor_toolbox 9>&- &
monitor=$!
sh "$MODDIR/history.sh" record </dev/null >/dev/null 2>&1 9>&- &
recorder=$!

while backend_enabled; do
    sh "$MODDIR/daemon.sh" 9>&- &
    worker=$!
    while kill -0 "$worker" 2>/dev/null; do
        if ! backend_enabled || thermal_guard_expired; then
            stop_worker
            break
        fi
        sleep 1
    done
    [ -z "$worker" ] || wait "$worker" 2>/dev/null
    worker=
    backend_enabled || break
    worker=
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
