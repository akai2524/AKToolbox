CHARGE_ROOT=/data/adb/ak_toolbox/charge
DATA=$CHARGE_ROOT/data
WORKER_READY=$DATA/worker_ready
ENGINE_VERSION=${MODDIR##*/engine-}
BUSYBOX=/data/adb/ksu/bin/busybox
TOOLBOX_PACKAGE=dev.ak.toolbox
BATTERY=/sys/class/power_supply/battery
USB=/sys/class/power_supply/usb
CHARGER=/sys/class/xm_power/charger
THERMAL=$CHARGER/charger_thermal

umask 077

log_backend() {
    /system/bin/log -p "$1" -t ScreenOnCharge "$2"
}

log_warning() {
    backend_enabled || return 0
    log_backend w "$1"
}

is_pandora() {
    [ "$(getprop ro.product.vendor.device)" = pandora ] ||
        [ "$(getprop ro.product.device)" = pandora ]
}

legacy_module_present() {
    [ -d /data/adb/modules/screenon_charge ] || [ -d /data/adb/modules_update/screenon_charge ]
}

backend_enabled() {
    local active
    [ -f "$CHARGE_ROOT/enabled" ] && [ ! -e "$DATA/stopping" ] && ! legacy_module_present || return 1
    IFS= read -r active 2>/dev/null < "$CHARGE_ROOT/active_engine" || return 1
    uint "$active" && [ "$MODDIR" = "$CHARGE_ROOT/engine-$active" ]
}

backend_process_matches() {
    local pid="$1" script="$2" args
    uint "$pid" && [ "$pid" -gt 1 ] && kill -0 "$pid" 2>/dev/null || return 1
    args=$(tr '\000' '\n' 2>/dev/null < "/proc/$pid/cmdline") || return 1
    case "$args" in
        "$BUSYBOX
sh
$script"|"busybox
sh
$script"|"sh
$script"|"/system/bin/sh
$script") return 0 ;;
        *) return 1 ;;
    esac
}

backend_worker_ready() {
    local version worker supervisor extra
    backend_enabled && [ -r "$DATA/status" ] &&
        IFS=' ' read -r version worker supervisor extra 2>/dev/null < "$WORKER_READY" || return 1
    [ "$version" = "$ENGINE_VERSION" ] && [ -z "$extra" ] &&
        backend_process_matches "$worker" "$MODDIR/daemon.sh" &&
        backend_process_matches "$supervisor" "$MODDIR/boot-completed.sh"
}

clear_worker_ready() {
    local version worker rest
    IFS=' ' read -r version worker rest 2>/dev/null < "$WORKER_READY" || return 0
    if [ "$version" = "$ENGINE_VERSION" ] && [ "$worker" = "$1" ]; then
        rm -f "$WORKER_READY"
    fi
}

# A failed package-manager call is distinct from a successful empty result.
toolbox_installed() {
    local packages
    packages=$(timeout 3 /system/bin/pm list packages --user 0 "$TOOLBOX_PACKAGE" 2>/dev/null) || return 2
    printf '%s\n' "$packages" | grep -Fxq "package:$TOOLBOX_PACKAGE"
}

read_node() {
    local value
    [ -r "$1" ] || return 1
    IFS= read -r value 2>/dev/null < "$1" || [ -n "$value" ] || return 1
    printf '%s\n' "$value"
}

uint() {
    case "$1" in ''|*[!0-9]*|0[0-9]*) return 1 ;; esac
    [ "${#1}" -le 9 ]
}

valid_config() {
    [ "$#" -eq 4 ] || return 1
    uint "$1" && uint "$2" && uint "$3" && uint "$4" || return 1
    [ "$1" -ge 30 ] && [ "$1" -le 50 ] &&
        [ "$2" -ge 35 ] && [ "$2" -le 50 ] &&
        { [ "$2" -eq "$1" ] || [ "$2" -ge "$(( $1 + 2 ))" ]; } &&
        [ "$3" -ge 500 ] && [ "$3" -le 1800 ] &&
        [ "$4" -ge 500 ] && [ "$4" -le 3000 ]
}

valid_charge_limit() {
    uint "$1" && { [ "$1" -eq 0 ] || { [ "$1" -ge 5 ] && [ "$1" -le 100 ]; }; }
}

load_config() {
    lower=38 upper=42 slow_ma=1200 reduced_ma=2000 charge_limit=0
    [ -r "$DATA/config" ] || return 0
    local a b c d fifth sixth seventh extra saved_limit
    read -r a b c d fifth sixth seventh extra < "$DATA/config" || return 1
    [ -z "$extra" ] && valid_config "$a" "$b" "$c" "$d" || return 1
    # Older configs placed two schedule values before the optional limit.
    if [ -n "$sixth" ]; then
        saved_limit=${seventh:-0}
    else
        saved_limit=${fifth:-0}
    fi
    valid_charge_limit "$saved_limit" || return 1
    lower=$a upper=$b slow_ma=$c reduced_ma=$d charge_limit=$saved_limit
}

atomic_write() {
    local dest="$1" pending="${1}.$$.tmp"
    printf '%s\n' "$2" > "$pending" && mv -f "$pending" "$dest"
}

valid_token() {
    case "$1" in *[!0-9a-f]*) return 1 ;; esac
    [ "${#1}" -eq 32 ]
}

uptime_seconds() {
    local whole rest
    IFS=' .' read -r whole rest < /proc/uptime || return 1
    uint "$whole" && printf '%s\n' "$whole"
}

# Use the USB supply, since battery status also changes when our charge vote is active.
usb_state() {
    local present volts online
    present=$(read_node "$USB/present")
    volts=$(read_node "$USB/voltage_now")
    case "$present" in 1) echo 1; return 0 ;; esac
    if uint "$volts" && [ "$volts" -ge 3000000 ]; then
        echo 1
        return 0
    fi
    case "$present" in 0) echo 0; return 0 ;; esac
    online=$(read_node "$USB/online")
    case "$online" in 1) echo 1; return 0 ;; esac
    # Some drivers drop `online` while charging is disabled. Require physical
    # evidence of unplugging before clearing our pause vote on these drivers.
    if [ -e "$DATA/owned_pause" ] && ! uint "$volts"; then
        return 1
    fi
    [ "$online" = 0 ] || return 1
    echo 0
}

charge_conflict() {
    local other
    legacy_module_present && return 0
    for other in rezhale_toolbox HyperThermal MiThermalScheduler QuantitativeStopCharging_switch QSC_Battery chg_thermal_42c; do
        [ -r "/data/adb/modules/$other/module.prop" ] &&
            [ ! -e "/data/adb/modules/$other/disable" ] && return 0
    done
    return 1
}
