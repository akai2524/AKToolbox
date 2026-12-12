#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"

HISTORY=$DATA/charging-history
INDEX=$HISTORY/index
SAMPLE_INTERVAL=10
MAX_SAMPLES=14000
KEEP_SESSIONS=30
recording=1

history_enabled() {
    [ "$recording" = 1 ] && backend_enabled
}

read_metadata() {
    local extra
    [ -r "$HISTORY/$1.meta" ] &&
        IFS=' ' read -r recorded_boot started_epoch started_at duration active extra 2>/dev/null < "$HISTORY/$1.meta" || return 1
    valid_token "$recorded_boot" && uint "$started_at" && uint "$duration" && [ -z "$extra" ] || return 1
    case "$started_epoch" in ''|*[!0-9]*|0[0-9]*) return 1 ;; esac
    [ "${#started_epoch}" -le 12 ] && { [ "$active" = 0 ] || [ "$active" = 1 ]; }
}

read_boot() {
    read_node /proc/sys/kernel/random/boot_id | tr -d '-'
}

# Reject incomplete rows left by a failed append and keep elapsed time monotonic.
read_samples() {
    awk -F '\t' '
        (NF == 7 || NF == 8) && $1 ~ /^[0-9]+$/ && (!seen || $1 > last) &&
            $7 ~ /^(-|idle|stock|slow|fast|reduced|paused|full|unsupported|conflict)$/ {
            print
            seen = 1
            last = $1 + 0
        }
    ' "$1"
}

last_elapsed() {
    local point
    point=$(tail -n 1 "$HISTORY/$1.tsv" 2>/dev/null)
    point=${point%%[[:space:]]*}
    uint "$point" && printf '%s\n' "$point"
}

history_list() {
    local id boot now is_active elapsed
    local recorded_boot started_epoch started_at duration active
    [ -r "$INDEX" ] || return 0
    boot=$(read_boot)
    now=$(uptime_seconds)
    while IFS= read -r id; do
        valid_token "$id" && read_metadata "$id" || continue
        is_active=0 elapsed=$duration
        if [ "$active" = 1 ]; then
            if [ "$recorded_boot" = "$boot" ] && uint "$now" && [ "$now" -ge "$started_at" ]; then
                is_active=1 elapsed=$((now - started_at))
            else
                elapsed=$(last_elapsed "$id") || elapsed=0
            fi
        fi
        printf '%s\t%s\t%s\t%s\n' "$id" "$started_epoch" "$elapsed" "$is_active"
    done < "$INDEX"
}

history_show() {
    valid_token "$1" && [ -r "$HISTORY/$1.tsv" ] && grep -Fxq "$1" "$INDEX" 2>/dev/null || {
        echo '未找到这次充电记录'
        return 1
    }
    read_samples "$HISTORY/$1.tsv"
}

prune_history() {
    local file id retained=
    if [ -r "$INDEX" ]; then retained=$(tr '\n' ' ' < "$INDEX") || return 1; fi
    for file in "$HISTORY"/*.meta "$HISTORY"/*.tsv; do
        [ -e "$file" ] || continue
        id=${file##*/}
        id=${id%.*}
        valid_token "$id" || continue
        case " $retained " in *" $id "*) continue ;; esac
        rm -f "$file"
    done
}

write_metadata() {
    printf '%s\n' "$2" > "$HISTORY/meta.next" && mv -f "$HISTORY/meta.next" "$HISTORY/$1.meta"
}

trim_archives() {
    head -n "$KEEP_SESSIONS" "$INDEX" > "$HISTORY/index.next" &&
        mv -f "$HISTORY/index.next" "$INDEX" && prune_history
}

start_session() {
    local id epoch
    id=$(read_node /proc/sys/kernel/random/uuid | tr -d '-')
    epoch=$(date +%s) || return 1
    valid_token "$id" || return 1
    : > "$HISTORY/$id.tsv" && write_metadata "$id" "$boot $epoch $1 0 1" || return 1
    {
        printf '%s\n' "$id"
        if [ -r "$INDEX" ]; then head -n "$KEEP_SESSIONS" "$INDEX"; fi
    } > "$HISTORY/index.next" && mv -f "$HISTORY/index.next" "$INDEX" || return 1
    session=$id recorded_boot=$boot started_epoch=$epoch started_at=$1 active=1
    samples=0 previous=-1 unplugged_at=
    prune_history
}

finish_session() {
    write_metadata "$session" "$recorded_boot $started_epoch $started_at $1 0" || return 1
    session= unplugged_at=
    trim_archives
}

recover_session() {
    local candidate previous_duration
    [ -r "$INDEX" ] || return 0
    IFS= read -r candidate < "$INDEX" && valid_token "$candidate" && read_metadata "$candidate" || return 0
    if [ "$active" = 0 ]; then trim_archives; return "$?"; fi
    session=$candidate
    if [ "$recorded_boot" != "$boot" ]; then
        previous_duration=$(last_elapsed "$session") || previous_duration=0
        finish_session "$previous_duration"
        return "$?"
    fi

    # A process restart while plugged keeps the physical session and its clock.
    read_samples "$HISTORY/$session.tsv" > "$HISTORY/samples.next" &&
        mv -f "$HISTORY/samples.next" "$HISTORY/$session.tsv" || return 1
    samples=$(wc -l < "$HISTORY/$session.tsv" | tr -d '[:space:]')
    uint "$samples" || return 1
    previous=$(last_elapsed "$session") || previous=-1
}

sample_current() {
    local status="$1" current magnitude
    current=$(read_node "$BATTERY/current_now")
    magnitude=${current#-}
    uint "$magnitude" || return 1
    [ "$magnitude" -ne 0 ] || { printf '0\n'; return 0; }
    # Match the home screen's charging/discharging convention. Without a
    # known direction a gauge's magnitude cannot give a signed battery current.
    case "$status" in
        Charging) printf '%s\n' "$magnitude" ;;
        Discharging|"Not charging") printf '%s\n' "-$magnitude" ;;
        *) return 1 ;;
    esac
}

sample_status() {
    local key value control_session= selected_mode= control_state= control_reason= requested_mode= revision
    mode=- state=- reason=-
    [ -r "$DATA/status" ] || return 0
    while IFS='=' read -r key value; do
        case "$key" in
            session) control_session=$value ;;
            mode) selected_mode=$value ;;
            state) control_state=$value ;;
            reason) control_reason=$value ;;
        esac
    done < "$DATA/status"
    if valid_token "$control_session" && [ "$(read_node "$DATA/session")" = "$control_session" ]; then
        if [ -r "$DATA/mode.$control_session" ]; then
            read -r requested_mode revision 2>/dev/null < "$DATA/mode.$control_session"
        fi
        case "$requested_mode" in stock|slow|fast) selected_mode=$requested_mode ;; esac
        case "$selected_mode" in stock|slow|fast) mode=$selected_mode ;; esac
        case "$control_state" in stock|slow|fast|reduced|paused|unsupported) state=$control_state ;; esac
        case "$control_reason" in
            charge_limit|current_limit_unconfirmed|driver_changed|slow_gear_fallback|slow_current_above_target)
                reason=$control_reason ;;
        esac
    else
        case "$control_state" in unsupported|conflict) state=$control_state ;; esac
    fi
}

# Thin only the older half of a long connection, prioritizing state changes and gaps.
thin_samples() {
    awk -F '\t' -v half="$((MAX_SAMPLES / 2))" '
        NR > half { print; next }
        {
            gap = ($2 == "-" && $3 == "-" && $4 == "-" && $5 == "-" && $6 == "-" && $7 == "-")
            key = $6 FS $7 FS ($8 == "" ? "-" : $8)
            transition = (key != previous)
            previous = key
            if (NR % 4 == 1) {
                print
                kept_gap = gap
                kept_transition = 0
            } else if (gap && !kept_gap) {
                print
                kept_gap = 1
            } else if (!gap && transition && !kept_transition) {
                print
                kept_transition = 1
            } else if (NR % 4 == 0 && !kept_gap && !kept_transition) {
                print
            }
        }
    ' "$1" > "$HISTORY/samples.next" && mv -f "$HISTORY/samples.next" "$1" || return 1
    samples=$(wc -l < "$1" | tr -d '[:space:]')
    uint "$samples"
}

record_sample() {
    local elapsed="$1" mode="$2" state="$3" reason="$4" battery_status="$5"
    local file="$HISTORY/$session.tsv" percent temp current voltage gap=
    [ "$samples" -lt "$((MAX_SAMPLES - 1))" ] || thin_samples "$file" || return 1
    percent=$(read_node "$BATTERY/capacity")
    uint "$percent" && [ "$percent" -le 100 ] || percent=-
    temp=$(read_node "$BATTERY/temp")
    uint "${temp#-}" && [ "$temp" -ge -300 ] && [ "$temp" -le 850 ] || temp=-
    current=$(sample_current "$battery_status") || current=-
    voltage=$(read_node "$BATTERY/voltage_now")
    uint "$voltage" && [ "$voltage" -gt 0 ] || voltage=-

    if [ "$previous" -ge 0 ] && [ "$((elapsed - previous))" -gt 35 ]; then
        gap=$(printf '%s\t-\t-\t-\t-\t-\t-\t-\n' "$((previous + 1))")
    fi
    {
        if [ -n "$gap" ]; then printf '%s\n' "$gap"; fi
        printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
            "$elapsed" "$percent" "$temp" "$current" "$voltage" "$mode" "$state" "$reason"
    } >> "$file" || return 1
    samples=$((samples + 1))
    [ -z "$gap" ] || samples=$((samples + 1))
    previous=$elapsed
}

record_history() {
    local boot now elapsed connection session= samples=0 previous=-1 unplugged_at=
    local recorded_boot started_epoch started_at duration active
    local mode state reason battery_status previous_mode= previous_state= previous_reason=
    mkdir -p "$HISTORY" || return 1
    boot=$(read_boot)
    valid_token "$boot" || return 1
    prune_history || return 1
    recover_session || return 1

    while history_enabled; do
        now=$(uptime_seconds) || return 1
        connection=$(usb_state)
        case "$connection" in
            1)
                unplugged_at=
                if [ -z "$session" ]; then start_session "$now" || return 1; fi
                elapsed=$((now - started_at))
                sample_status
                battery_status=$(read_node "$BATTERY/status")
                if [ "$battery_status" = Full ] && [ "$state" != paused ]; then
                    state=full reason=-
                fi
                # Regular samples show the trend; extra samples fix the edges of mode segments.
                if [ "$elapsed" -gt "$previous" ] && {
                    [ "$previous" -lt 0 ] || [ "$((elapsed - previous))" -ge "$SAMPLE_INTERVAL" ] ||
                        [ "$mode" != "$previous_mode" ] || [ "$state" != "$previous_state" ] ||
                        [ "$reason" != "$previous_reason" ]
                }; then
                    record_sample "$elapsed" "$mode" "$state" "$reason" "$battery_status" || return 1
                    previous_mode=$mode previous_state=$state previous_reason=$reason
                fi
                ;;
            0)
                if [ -n "$session" ]; then
                    if [ -n "$unplugged_at" ]; then
                        finish_session "$((unplugged_at - started_at))" || return 1
                    else
                        unplugged_at=$now
                    fi
                fi
                ;;
            *) unplugged_at= ;;
        esac
        sleep 2
    done

    if [ -n "$session" ]; then
        elapsed=$(last_elapsed "$session") || elapsed=0
        finish_session "$elapsed"
    fi
}

run_recorder() {
    history_enabled && mkdir -p "$DATA" || return 1
    trap 'recording=0' INT TERM HUP
    exec 7<> "$DATA/history.lock" || return 1
    # One recorder owns both sampling and retry; a second boot invocation exits.
    flock -n 0 <&7 || return 0
    while history_enabled; do
        record_history
        history_enabled || break
        sleep 4
    done
}

case "$1" in
    list) history_list ;;
    show) history_show "$2" ;;
    record) run_recorder ;;
    *) exit 1 ;;
esac
