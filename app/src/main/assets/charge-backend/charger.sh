GEAR=$THERMAL/wired_ctrl_limit
CURRENT=$THERMAL/wired_chg_curr
CURRENT2=$THERMAL/wired_chg_curr2
DT_GATE=$THERMAL/wired_thermal_remove
CHARGE_ENABLE=$CHARGER/charge_interface/charge_enable
WAKE_NAME=screenon_charge_thermal
WAKE_LOCK=/sys/power/wake_lock
WAKE_UNLOCK=/sys/power/wake_unlock

charge_nodes_available() {
    [ -r "$BATTERY/temp" ] && [ -r "$BATTERY/status" ] &&
        [ -r "$DT_GATE" ] && [ -r "$GEAR" ] && [ -w "$GEAR" ] &&
        [ -r "$CHARGE_ENABLE" ] && [ -w "$CHARGE_ENABLE" ]
}

battery_temp() {
    local raw
    raw=$(read_node "$BATTERY/temp") || return 1
    uint "${raw#-}" && [ "$raw" -ge -300 ] && [ "$raw" -le 850 ] || return 1
    printf '%s\n' "$raw"
}

# Store the value this session observed before taking over. Restore it only if
# the node still contains our setting. A more recent driver vote takes priority.
set_owned_limit() {
    local node="$1" key="$2" original="$3" requested="$4" actual
    local before="${5:-$3}"
    local journal="$DATA/$key"
    [ "$before" != "$requested" ] || return 0
    [ ! -e "$journal" ] && [ "$(read_node "$node")" = "$before" ] || return 1
    atomic_write "$journal" "$original $requested" || return 1
    printf '%s\n' "$requested" 2>/dev/null > "$node" || return 1
    actual=$(read_node "$node") || return 1
    [ "$actual" = "$requested" ] && return 0
    # Current is quantized on some kernel versions. Accept rounding down by
    # at most 2%, and store the observed value for a guarded restore.
    [ "$key" != owned_gear ] && uint "$actual" &&
        [ "$actual" -lt "$requested" ] && [ "$actual" -ge "$((requested * 98 / 100))" ] &&
        atomic_write "$journal" "$original $actual"
}

restore_limit() {
    local node="$1" journal="$DATA/$2" original applied actual
    [ -r "$journal" ] || return 0
    read -r original applied < "$journal" || return 1
    uint "$original" && uint "$applied" || return 1
    actual=$(read_node "$node") || return 1
    if [ "$actual" = "$applied" ]; then
        printf '%s\n' "$original" 2>/dev/null > "$node" || return 1
        [ "$(read_node "$node")" = "$original" ] || return 1
    fi
    rm -f "$journal"
}

owns_limit() {
    local node="$1" journal="$DATA/$2" original= applied= actual=
    [ -r "$journal" ] || return 0
    if read -r original applied < "$journal" && actual=$(read_node "$node") && [ "$actual" = "$applied" ]; then
        return 0
    fi
    uint "$applied" || applied=unknown
    uint "$actual" || actual=unknown
    limit_mismatch="${node##*/}:$applied:$actual"
    return 1
}

limits_still_applied() {
    # check_fast_controls owns the gear check for fast mode, including driver transitions.
    { [ "$1" = fast ] || owns_limit "$GEAR" owned_gear; } && owns_limit "$CURRENT" owned_current &&
        owns_limit "$CURRENT2" owned_current2
}

restore_limits() {
    local result=0
    restore_thermal_table || return 1
    restore_limit "$GEAR" owned_gear || return 1
    restore_limit "$CURRENT" owned_current || result=1
    restore_limit "$CURRENT2" owned_current2 || result=1
    return "$result"
}

read_gear() {
    local gear
    gear=$(read_node "$GEAR") || return 1
    uint "$gear" && [ "$gear" -le 15 ] || return 1
    printf '%s\n' "$gear"
}

slow_gear_target() {
    if [ "$1" -lt 2400 ]; then printf '14\n'; else printf '12\n'; fi
}

cap_current_node() {
    local node="$1" name="$2" max_ua="$3" original="$4" current
    [ -e "$node" ] || return 0
    uint "$original" || return 1
    # 0 is an uninitialised driver reading, not a restorable current limit.
    [ "$original" -gt 0 ] || return 0
    [ "$max_ua" -le "$original" ] || max_ua=$original
    current=$(read_node "$node") || return 1
    uint "$current" || return 1
    [ "$current" -gt "$max_ua" ] || return 0
    [ -w "$node" ] && set_owned_limit "$node" "$name" "$original" "$max_ua" "$current"
}

charge_slowly() {
    local max_ua="$(( $1 * 1000 ))" gear desired original_current original_current2 result=0
    desired=$(slow_gear_target "$1")
    gear=$(read_gear) || return 1
    # Gear changes can alter these readings. Capture the baseline first.
    original_current=$(read_node "$CURRENT")
    original_current2=$(read_node "$CURRENT2")
    if [ "$gear" -lt "$desired" ]; then
        set_owned_limit "$GEAR" owned_gear "$gear" "$desired" || return 1
    fi
    cap_current_node "$CURRENT" owned_current "$max_ua" "$original_current" || result=1
    cap_current_node "$CURRENT2" owned_current2 "$max_ua" "$original_current2" || result=1
    return "$result"
}

forget_replaced_limit() {
    local journal="$DATA/$1" observed="$2" original applied
    [ -r "$journal" ] || return 0
    read -r original applied < "$journal" || return 1
    uint "$original" && uint "$applied" || return 1
    [ "$observed" = "$applied" ] || rm -f "$journal"
}

slow_gear_in_effect() {
    local desired gear
    desired=$(slow_gear_target "$1")
    gear=$(read_gear)
    if [ -n "$gear" ] && forget_replaced_limit owned_gear "$gear" && [ "$gear" -ge "$desired" ]; then
        return 0
    fi
    if [ -n "$gear" ] && [ "$gear" -lt "$desired" ]; then limit_can_retry=1; fi
    limit_mismatch="${GEAR##*/}:$desired:${gear:-unknown}"
    return 1
}

slow_current_node_in_effect() {
    local node="$1" name="$2" desired="$3" actual
    [ -e "$node" ] || [ -e "$DATA/$name" ] || return 0
    actual=$(read_node "$node")
    if uint "$actual" && [ "$actual" -gt 0 ] && forget_replaced_limit "$name" "$actual" &&
        [ "$actual" -le "$desired" ]; then
        return 0
    fi
    uint "$actual" || actual=unknown
    if [ "$actual" != unknown ] && [ "$actual" -gt "$desired" ] && [ -w "$node" ]; then limit_can_retry=1; fi
    limit_mismatch="${node##*/}:$desired:$actual"
    return 1
}

slow_current_in_effect() {
    local max_ua="$(( $1 * 1000 ))" result=0
    if [ ! -e "$CURRENT" ] && [ ! -e "$CURRENT2" ]; then
        limit_mismatch="${CURRENT##*/}:$max_ua:unknown"
        return 1
    fi
    # Verify live readings even for limits that were already low and needed no write.
    slow_current_node_in_effect "$CURRENT" owned_current "$max_ua" || result=1
    slow_current_node_in_effect "$CURRENT2" owned_current2 "$max_ua" || result=1
    return "$result"
}

renew_thermal_guard() {
    local now
    [ "${SCREENON_SUPERVISED:-0}" = 1 ] && [ -w "$WAKE_LOCK" ] && [ -w "$WAKE_UNLOCK" ] || return 1
    now=$(uptime_seconds) || return 1
    # Keep the worker and supervisor runnable through the rollback window.
    printf '%s 15000000000\n' "$WAKE_NAME" 2>/dev/null > "$WAKE_LOCK" &&
        atomic_write "$DATA/thermal_heartbeat" "$now"
}

restore_thermal_table() {
    if [ -e "$DATA/owned_thermal" ]; then
        case "$(read_node "$DT_GATE")" in 0|1) ;; *) return 1 ;; esac
        restore_limit "$DT_GATE" owned_thermal || return 1
    fi
    if [ -e "$DATA/thermal_heartbeat" ]; then
        rm -f "$DATA/thermal_heartbeat"
        printf '%s\n' "$WAKE_NAME" 2>/dev/null > "$WAKE_UNLOCK" || true
    fi
}

fast_table_is_owned() {
    fast_failure=thermal_control_unavailable
    [ -e "$DATA/owned_thermal" ] || return 1
    case "$(read_node "$DT_GATE")" in
        1) return 0 ;;
        0) fast_failure=thermal_table_restored ;;
    esac
    return 1
}

# Request zero once. A valid newer driver vote supersedes ours, including a
# change between the comparison and the read-back. I/O failures still fail closed.
request_fast_gear() {
    local original="$1" expected="$2" current journal="$DATA/owned_gear"
    [ ! -e "$journal" ] || return 1
    current=$(read_gear) || return 1
    if [ "$current" != "$expected" ]; then
        fast_driver_gear=$current
        return 0
    fi
    if [ "$current" = 0 ]; then
        # Switching the thermal table may itself have cleared the original gear.
        [ "$original" = 0 ] || atomic_write "$journal" "$original 0"
        return $?
    fi
    atomic_write "$journal" "$original 0" || return 1
    printf '0\n' 2>/dev/null > "$GEAR" || return 1
    current=$(read_gear) || return 1
    if [ "$current" != 0 ]; then
        rm -f "$journal" || return 1
    fi
    fast_driver_gear=$current
}

check_fast_controls() {
    local gear reread
    fast_table_is_owned || return 1
    gear=$(read_gear)
    if [ "$gear" = 0 ]; then
        fast_driver_gear=0 fast_gear_samples=0
        if [ "$fast_gear_retry_used" = 1 ] || [ "$fast_rearm_used" = 1 ]; then
            # A later, separate driver transition should have a recovery opportunity.
            fast_stable_samples=$((fast_stable_samples + 1))
            if [ "$fast_stable_samples" -ge "$FAST_GEAR_STABLE_SAMPLES" ]; then
                fast_gear_retry_used=0 fast_rearm_used=0 fast_stable_samples=0 fast_cooling_guard=0
            fi
        fi
        fast_failure=
        return 0
    fi
    fast_stable_samples=0

    # Re-read immediately to distinguish a read failure from a valid driver gear.
    reread=$(read_gear)
    # Either nonzero observation supersedes our old vote, even when the
    # driver has already returned to zero by the time we read it again.
    if [ -e "$DATA/owned_gear" ] && { [ -n "$gear" ] || [ "${reread:-0}" != 0 ]; }; then
        rm -f "$DATA/owned_gear" || { fast_failure=restore_failed; return 1; }
    fi
    fast_table_is_owned || return 1
    if [ "$reread" = 0 ]; then
        fast_driver_gear=0 fast_gear_samples=0
        fast_failure=
        return 0
    fi
    if [ -z "$gear" ]; then
        fast_failure=fast_gear_read_failed
        return 1
    fi

    fast_failure=fast_gear_changed
    if [ -z "$reread" ]; then
        fast_failure=fast_gear_reread_failed
        return 1
    fi
    if [ "$fast_driver_gear" != 0 ]; then
        fast_driver_gear=$reread fast_failure=
        return 0
    fi
    # Several valid nonzero gears can be stages of a single driver adjustment.
    # Leave the driver's gear in effect while sampling on separate charging ticks.
    fast_gear_samples=$((fast_gear_samples + 1))
    if [ "$fast_gear_samples" -lt "$FAST_GEAR_CONFIRM_SAMPLES" ]; then
        fast_failure=
        return 0
    fi
    fast_gear_samples=0
    if [ "$fast_gear_retry_used" != 0 ]; then
        if [ "$fast_cooling_guard" = 1 ]; then
            return 1
        fi
        fast_driver_gear=$reread fast_failure=
        return 0
    fi
    fast_gear_retry_used=1
    # The driver's most recent gear becomes the rollback value.
    if ! request_fast_gear "$reread" "$reread"; then
        fast_failure=fast_gear_retry_unconfirmed
        return 1
    fi
    fast_failure=
}

stock_limits_restored() {
    [ ! -e "$DATA/owned_thermal" ] && [ ! -e "$DATA/owned_gear" ] &&
        [ ! -e "$DATA/owned_current" ] && [ ! -e "$DATA/owned_current2" ] &&
        [ "$(read_node "$DT_GATE")" = 0 ]
}

fast_rearm_available() {
    [ ! -e "$DATA/owned_pause" ] && stock_limits_restored && [ "$(read_gear)" = 0 ]
}

charge_fast() {
    local already_ready="${1:-0}" gear after_gate
    fast_gear_samples=0 fast_stable_samples=0 fast_driver_gear=0 fast_cooling_guard=$already_ready
    fast_gear_retry_used=$already_ready
    fast_failure=thermal_control_unavailable
    [ -w "$DT_GATE" ] && [ "$(read_node "$DT_GATE")" = 0 ] || return 1
    fast_failure=fast_gear_read_failed
    gear=$(read_gear) || return 1
    if [ "$already_ready" = 1 ] && [ "$gear" != 0 ]; then
        fast_failure=fast_gear_changed
        return 1
    fi
    fast_failure=thermal_monitor_unavailable
    renew_thermal_guard || return 1
    fast_failure=thermal_table_restored
    set_owned_limit "$DT_GATE" owned_thermal 0 1 || return 1
    # Switching the table can also reset the gear. Apply the gear afterwards.
    fast_failure=fast_gear_read_failed
    after_gate=$(read_gear) || return 1
    if [ "$already_ready" = 1 ]; then
        [ "$after_gate" = 0 ] || { fast_failure=fast_gear_changed; return 1; }
    else
        fast_failure=fast_gear_retry_unconfirmed
        request_fast_gear "$gear" "$after_gate" || return 1
        [ "$fast_driver_gear" = 0 ] || fast_gear_retry_used=1
    fi
    fast_failure=
}

vote_state() {
    # This is the read-back format used by the published Pandora MCA backend.
    local votes vote
    votes=$(cat "$CHARGE_ENABLE" 2>/dev/null) || return 1
    vote=$(printf '%s\n' "$votes" | awk '
        /(^|[^[:alnum:]_])qsc[[:space:]]+0([^[:digit:]]|$)/ { result=0; exit }
        /(^|[^[:alnum:]_])qsc[[:space:]]+1([^[:digit:]]|$)/ { result=1 }
        END { if (result != "") print result }
    ')
    printf '%s\n' "${vote:-absent}"
}

pause_charge() {
    local current stored ownership="${1:-thermal}"
    current=$(vote_state) || return 1
    if [ "$current" = 0 ]; then
        # An existing vote owned by another instance is not ours to clear.
        stored=$(read_node "$DATA/owned_pause") || return 1
        [ "$stored" = "$ownership" ] || atomic_write "$DATA/owned_pause" "$ownership"
        return $?
    fi
    atomic_write "$DATA/owned_pause" "$ownership" || return 1
    printf 'qsc all 0\n' 2>/dev/null > "$CHARGE_ENABLE" && [ "$(vote_state)" = 0 ]
}

resume_charge() {
    local current
    [ -e "$DATA/owned_pause" ] || return 0
    current=$(vote_state) || return 1
    if [ "$current" != 1 ]; then
        printf 'qsc all 1\n' 2>/dev/null > "$CHARGE_ENABLE" || return 1
        current=$(vote_state) || return 1
        [ "$current" != 0 ] || return 1
    fi
    rm -f "$DATA/owned_pause"
}
