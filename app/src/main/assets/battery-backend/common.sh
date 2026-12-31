BATT_ROOT=/data/adb/ak_toolbox/battery
DATA=$BATT_ROOT/data
INDEX=$DATA/index
WORKER_READY=$DATA/worker_ready
ENGINE_VERSION=${MODDIR##*/engine-}
BUSYBOX=/data/adb/ksu/bin/busybox
TOOLBOX_PACKAGE=dev.ak.toolbox
BATTERY=/sys/class/power_supply/battery
USB=/sys/class/power_supply/usb
KEEP_CYCLES=20
MAX_SAMPLES=1800

umask 077

log_batt() {
    /system/bin/log -p "$1" -t AKBatteryDaemon "$2"
}

uint() {
    case "$1" in ''|*[!0-9]*) return 1 ;; esac
    [ "${#1}" -le 18 ]
}

sint() {
    local v="${1#-}"
    uint "$v"
}

read_node() {
    local value
    [ -r "$1" ] || return 1
    IFS= read -r value 2>/dev/null < "$1" || [ -n "$value" ] || return 1
    printf '%s\n' "$value"
}

atomic_write() {
    local dest="$1" pending="${1}.$$.tmp"
    printf '%s\n' "$2" > "$pending" && mv -f "$pending" "$dest"
}

now_ms() {
    local sec
    sec=$(date +%s) || return 1
    printf '%s000\n' "$sec"
}

uptime_ms() {
    local whole frac rest
    IFS='. ' read -r whole frac rest < /proc/uptime || return 1
    uint "$whole" || return 1
    frac="${frac}000"
    frac=$(printf '%.3s' "$frac")
    frac="${frac#0}"
    frac="${frac#0}"
    [ -n "$frac" ] || frac=0
    printf '%s\n' "$((whole * 1000 + frac))"
}

backend_enabled() {
    local active
    [ -f "$BATT_ROOT/enabled" ] && [ ! -e "$DATA/stopping" ] || return 1
    IFS= read -r active 2>/dev/null < "$BATT_ROOT/active_engine" || return 1
    uint "$active" && [ "$MODDIR" = "$BATT_ROOT/engine-$active" ]
}

worker_matches() {
    local pid="$1" script="$2" args
    uint "$pid" && [ "$pid" -gt 1 ] && kill -0 "$pid" 2>/dev/null || return 1
    args=$(tr '\000' '\n' 2>/dev/null < "/proc/$pid/cmdline") || return 1
    case "$args" in
        *"$script"*) return 0 ;;
        *) return 1 ;;
    esac
}

worker_ready() {
    local version pid extra
    backend_enabled && [ -r "$WORKER_READY" ] &&
        IFS=' ' read -r version pid extra 2>/dev/null < "$WORKER_READY" || return 1
    [ "$version" = "$ENGINE_VERSION" ] && [ -z "$extra" ] &&
        worker_matches "$pid" "$MODDIR/daemon.sh"
}

read_screen_on() {
    local b
    if [ -r /sys/class/backlight/panel0-backlight/brightness ]; then
        b=$(read_node /sys/class/backlight/panel0-backlight/brightness)
        if uint "$b"; then
            [ "$b" -gt 0 ] && echo 1 || echo 0
            return 0
        fi
    fi
    local f
    for f in /sys/class/backlight/*/brightness; do
        [ -r "$f" ] || continue
        b=$(read_node "$f")
        if uint "$b"; then
            [ "$b" -gt 0 ] && echo 1 || echo 0
            return 0
        fi
    done
    case "$(timeout 2 /system/bin/dumpsys power 2>/dev/null | grep -m1 'mWakefulness=')" in
        *Awake*) echo 1 ;;
        *) echo 0 ;;
    esac
}

read_foreground_pkg() {
    timeout 2 /system/bin/dumpsys activity activities 2>/dev/null | awk '
        /topResumedActivity=|mResumedActivity:/ {
            if (match($0, /u[0-9]+[[:space:]]+[A-Za-z0-9._]+\//)) {
                s = substr($0, RSTART, RLENGTH)
                sub(/^u[0-9]+[[:space:]]+/, "", s)
                sub(/\/$/, "", s)
                if (s != "" && s != "com.android.systemui") {
                    print s
                    exit
                }
            }
        }
    '
}

read_battery_snapshot() {
    b_level=$(read_node "$BATTERY/capacity")
    uint "$b_level" || b_level=-1

    b_temp=$(read_node "$BATTERY/temp")
    sint "$b_temp" || b_temp=0

    local raw_v
    raw_v=$(read_node "$BATTERY/voltage_now")
    if uint "$raw_v"; then
        if [ "$raw_v" -gt 100000 ]; then
            b_volt=$((raw_v / 1000))
        else
            b_volt=$raw_v
        fi
    else
        b_volt=0
    fi

    b_status=$(read_node "$BATTERY/status")
    b_cc=$(read_node "$BATTERY/charge_counter")
    uint "$b_cc" || b_cc=-1

    local usb_on=0
    local present
    present=$(read_node "$USB/online")
    [ "$present" = 1 ] && usb_on=1
    if [ "$usb_on" = 0 ]; then
        present=$(read_node "$USB/present")
        [ "$present" = 1 ] && usb_on=1
    fi

    b_charging=0
    b_full=0
    b_plugged=$usb_on
    case "$b_status" in
        Charging) b_charging=1; b_plugged=1 ;;
        Full) b_full=1; b_plugged=1 ;;
    esac

    local raw_i abs_i
    raw_i=$(read_node "$BATTERY/current_now")
    b_cur_ma=0
    if sint "$raw_i"; then
        abs_i=${raw_i#-}
        local mag=$(( (abs_i + 500) / 1000 ))
        if [ "$mag" -eq 0 ]; then
            b_cur_ma=0
        elif [ "$b_charging" = 1 ]; then
            b_cur_ma=$mag
        elif [ "$b_plugged" = 0 ] || [ "$b_status" = Discharging ] || [ "$b_status" = "Not charging" ]; then
            b_cur_ma=$((-mag))
        else
            case "$raw_i" in
                -*) b_cur_ma=$((-mag)) ;;
                *) b_cur_ma=$mag ;;
            esac
        fi
    fi
}
