#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"
. "$MODDIR/charger.sh"

session= mode=stock state=idle temp= plan= requested_state= last_snapshot=
reason= plan_reason= fast_failure= last_selection=
selection_source=auto mode_sequence=0 sequenced_mode= announced_sequence=0
resume_since= resume_last_sample= resume_threshold=
missing_usb=0 reduced=0 fast_gear_retry_used=0
limit_scope= limit_attempts=0 limit_retry_at=0 limit_mismatch=
SLOW_GEAR_CONFIRM_SECONDS=4
SLOW_GEAR_FIRST_BACKOFF=15
SLOW_GEAR_MAX_BACKOFF=120
slow_gear_loss_at= slow_gear_retry_at=0 slow_gear_backoff=$SLOW_GEAR_FIRST_BACKOFF
slow_high_samples=0 slow_high_at=
FAST_GEAR_CONFIRM_SAMPLES=4
FAST_GEAR_STABLE_SAMPLES=30
fast_gear_samples=0 fast_stable_samples=0
fast_driver_gear=0 fast_cooling_guard=0
FAST_REARM_DELAY=4
fast_rearm_after=0 fast_rearm_samples=0 fast_rearm_used=0
fast_cooling_pending=0
cable_online=0

publish_status() {
    local snapshot mismatch=
    case "$reason" in
        driver_changed|current_limit_unconfirmed|slow_gear_fallback|slow_current_above_target|restore_failed)
            mismatch=$limit_mismatch ;;
    esac
    snapshot=$(printf 'session=%s\nmode=%s\nstate=%s\ntemp=%s\nreason=%s\nmode_revision=%s\nselection_source=%s\nmode_sequence=%s\nsequenced_mode=%s\nlimit_mismatch=%s\n' \
        "$session" "$mode" "$state" "$temp" "$reason" "$last_selection" \
        "$selection_source" "$mode_sequence" "$sequenced_mode" "$mismatch")
    [ "$snapshot" = "$last_snapshot" ] && [ -r "$DATA/status" ] && return 0
    atomic_write "$DATA/status" "$snapshot" && last_snapshot=$snapshot
}

notify_app() {
    deliver_cable_event "$@" </dev/null >/dev/null 2>&1 9>&- &
}

deliver_cable_provider() {
    local action="$1" token="$2" selected="$3" source="$4" seq="$5" reply
    set -- --user 0 --uri "content://$TOOLBOX_PACKAGE.charge.events" --method "$action" --arg "$token"
    if [ "$action" = CONNECTED ]; then
        set -- "$@" --extra supports_stock:b:true --extra "mode:s:$selected" \
            --extra "selection_source:s:$source" --extra "mode_sequence:l:$seq"
    fi
    reply=$(timeout 8 /system/bin/content call "$@" 2>&1)
    case "$reply" in
        *"Result: Bundle[{receipt=1}]"*|*"Result: Bundle[{receipt=2}]"*) return 0 ;;
    esac
    return 1
}

deliver_cable_event() {
    local action="$1" token="$2" selected="$3" source="$4" seq="$5" delay reply
    set -- --es session "$token"
    if [ "$action" = CONNECTED ]; then
        set -- "$@" --ez supports_stock true --es mode "$selected" --es selection_source "$source" --el mode_sequence "$seq"
    fi
    for delay in 0 3 12 35 60; do
        [ "$delay" = 0 ] || sleep "$delay"
        if [ "$action" = CONNECTED ]; then
            backend_enabled &&
                [ "$(read_node "$DATA/session")" = "$token" ] &&
                [ "$(sed -n 's/^mode_sequence=//p' "$DATA/status" 2>/dev/null)" = "$seq" ] || return
        fi
        # HyperOS can defer a broadcast to a cached app. Try the tool's root-only
        # provider first, and keep the broadcast for APK versions without it.
        if deliver_cable_provider "$action" "$token" "$selected" "$source" "$seq"; then return 0; fi
        # am reports result=0 even when no receiver ran. Only the app sets these acknowledgements.
        reply=$(timeout 12 /system/bin/am broadcast --user 0 --receiver-foreground --exclude-stopped-packages \
            -n "$TOOLBOX_PACKAGE/.charge.CableReceiver" -a "$TOOLBOX_PACKAGE.charge.CABLE_$action" "$@" 2>&1)
        case "$reply" in
            *"Broadcast completed: result=1"|*"Broadcast completed: result=1,"*|\
            *"Broadcast completed: result=2"|*"Broadcast completed: result=2,"*) return 0 ;;
        esac
        # An obsolete disconnect must never cancel the next connection's card.
        if [ "$action" = DISCONNECTED ] && [ -s "$DATA/session" ]; then return; fi
    done
    log_warning "充电通知 $action 未获应用确认"
}

close_session() {
    local previous="$session" result=0
    rm -f "$DATA/session"
    if valid_token "$previous"; then
        rm -f "$DATA/mode.$previous"
        notify_app DISCONNECTED "$previous"
    fi
    session= mode=stock temp= plan= reduced=0 fast_failure= last_selection=
    reset_slow_plan
    selection_source=auto mode_sequence=0 sequenced_mode= announced_sequence=0
    fast_gear_retry_used=0 fast_rearm_after=0 fast_rearm_samples=0 fast_rearm_used=0
    fast_cooling_pending=0
    reset_resume_window
    if restore_limits; then
        resume_charge || { reason=restore_failed; result=1; }
    else
        # If handing the table back failed, keep a wired session below full speed.
        [ ! -e "$DATA/owned_thermal" ] || pause_charge
        reason=restore_failed
        result=1
    fi
    return "$result"
}

reset_resume_window() {
    resume_since= resume_last_sample= resume_threshold=
}

should_pause() {
    local lower_deci="$1" upper_deci="$2" pause_type="$3" now
    if [ "$lower_deci" -ne "$upper_deci" ] || [ "$pause_type" != thermal ] ||
        [ "$temp" -ge "$upper_deci" ]; then
        reset_resume_window
        [ "$temp" -ge "$upper_deci" ] ||
            { [ "$pause_type" = thermal ] && [ "$temp" -ge "$lower_deci" ]; }
        return $?
    fi

    if [ "$temp" -gt "$((lower_deci - 10))" ] || ! now=$(uptime_seconds); then
        reset_resume_window
        return 0
    fi
    # A long pause in sampling cannot count as observed cooling time.
    if [ "$resume_threshold" != "$lower_deci" ] || [ -z "$resume_last_sample" ] ||
        [ "$now" -lt "$resume_last_sample" ] || [ "$((now - resume_last_sample))" -gt 4 ]; then
        resume_since=$now
        resume_threshold=$lower_deci
    fi
    resume_last_sample=$now
    # Whole uptime seconds are truncated. Six steps guarantee five full seconds.
    [ "$((now - resume_since))" -lt 6 ]
}

apply_pause() {
    plan=
    reset_slow_plan
    if pause_charge "$1"; then
        state=paused
        restore_limits
    else
        state=unsupported
        reason=pause_failed
        restore_limits
    fi
}

apply_stock() {
    local revision="$1" source="$2" capacity_hold="$3"
    plan= plan_reason= fast_failure= reduced=0 temp=
    reset_slow_plan
    fast_rearm_after=0 fast_rearm_samples=0 fast_gear_retry_used=0
    fast_cooling_pending=0
    reset_resume_window
    state=unsupported requested_state=unsupported reason=restore_failed
    if [ -n "$capacity_hold" ] && ! pause_charge "capacity $capacity_hold"; then
        reason=pause_failed
        restore_limits
        return 1
    fi
    # Restore the driver controls before releasing a pause vote that we own.
    restore_limits && stock_limits_restored || return 1
    if [ -z "$capacity_hold" ] && [ -e "$DATA/owned_pause" ]; then
        resume_charge && [ ! -e "$DATA/owned_pause" ] && stock_limits_restored || return 1
    fi
    mode=stock state=stock requested_state=stock last_selection=$revision selection_source=$source
    if [ -n "$capacity_hold" ]; then
        state=paused reason=charge_limit
    elif [ "$source" = manual ]; then
        reason=user_stock
    else
        reason=auto_stock
    fi
}

reset_slow_plan() {
    limit_scope= limit_attempts=0 limit_retry_at=0 limit_mismatch=
    slow_gear_loss_at= slow_gear_retry_at=0 slow_gear_backoff=$SLOW_GEAR_FIRST_BACKOFF
    slow_high_samples=0 slow_high_at=
}

slow_gear_retry_due() {
    local now
    if [ "$1" != Charging ] || [ "$2" != 1 ] || ! now=$(uptime_seconds); then
        slow_gear_loss_at=
        return 1
    fi
    slow_gear_loss_at=${slow_gear_loss_at:-$now}
    [ "$now" -ge "$((slow_gear_loss_at + SLOW_GEAR_CONFIRM_SECONDS))" ] &&
        [ "$now" -ge "$slow_gear_retry_at" ] || return 1

    # Keep the backoff through short recoveries so a write the driver quickly
    # overwrites cannot start another burst of attempts.
    slow_gear_retry_at=$((now + slow_gear_backoff))
    slow_gear_backoff=$((slow_gear_backoff * 2))
    [ "$slow_gear_backoff" -le "$SLOW_GEAR_MAX_BACKOFF" ] || slow_gear_backoff=$SLOW_GEAR_MAX_BACKOFF
    return 0
}

observe_slow_current() {
    local limit="$(( $1 * 1000 ))" gauge= current margin now
    if [ "$2" = Charging ]; then gauge=$(read_node "$BATTERY/current_now"); fi
    current=${gauge#-}
    margin=$((limit * 15 / 100))
    [ "$margin" -ge 150000 ] || margin=150000
    if ! uint "$current" || [ "$current" -le "$((limit + margin))" ] ||
        [ "$current" -gt 30000000 ] || ! now=$(uptime_seconds); then
        slow_high_samples=0 slow_high_at=
        return
    fi
    if [ -z "$slow_high_at" ] || [ "$((now - slow_high_at))" -gt 6 ]; then slow_high_samples=0; fi
    slow_high_at=$now
    [ "$slow_high_samples" -ge 4 ] || slow_high_samples=$((slow_high_samples + 1))
    if [ "$slow_high_samples" -ge 4 ]; then
        reason=slow_current_above_target
        limit_mismatch="current_now:$limit:$current"
    fi
}

check_limited_plan() {
    requested_state=stock limit_mismatch= limit_reason= limit_can_retry=0
    if ! slow_gear_in_effect "$2"; then
        limit_reason=driver_changed
        restore_limits || { slow_gear_loss_at=; reason=restore_failed; return 1; }
    else
        requested_state=$1
        if ! slow_current_in_effect "$2"; then limit_reason=slow_gear_fallback; fi
    fi
}

apply_limited_plan() {
    local key="$1" desired="$2" limit="$3" battery_status="$4" now can_write=0 retry=0
    local scope="$mode/$last_selection/$limit" limit_reason limit_can_retry
    state=unsupported
    fast_rearm_after=0 fast_rearm_samples=0
    if [ "$scope" != "$limit_scope" ]; then
        reset_slow_plan
        limit_scope=$scope
    fi
    if [ "$key" != "$plan" ]; then
        # The slow and reduced labels can change without a different driver target.
        case "$plan" in
            "slow.$limit"|"reduced.$limit") ;;
            *) restore_limits || { reason=restore_failed; return 1; } ;;
        esac
        plan=$key
    fi
    if [ "$battery_status" = Charging ] || [ "$desired" = reduced ] || [ -e "$DATA/owned_pause" ]; then
        can_write=1
    fi
    if [ "$can_write" = 1 ] && [ "$limit_attempts" = 0 ]; then
        limit_attempts=1
        # Verify the actual driver settings below, including partial success of this write.
        charge_slowly "$limit" || :
    fi

    check_limited_plan "$desired" "$limit" || return 1
    if [ "$mode" = slow ] && [ "$limit_reason" = driver_changed ]; then
        # Gear recovery has its own schedule, independent of current-limit retries.
        limit_retry_at=0
        if slow_gear_retry_due "$battery_status" "$limit_can_retry"; then
            retry=1
            log_warning "夜间慢充尝试恢复厂商档位（$limit_mismatch）"
        fi
    elif [ -n "$limit_reason" ]; then
        if [ "$limit_attempts" = 1 ] && [ "$limit_retry_at" -eq 0 ] && now=$(uptime_seconds); then
            limit_retry_at=$((now + 4))
        fi
        # An uninitialised current node is not a safe rollback baseline. Keep
        # the single retry available until a readable setting needs tightening.
        if [ "$can_write" = 1 ] && [ "$limit_can_retry" = 1 ] && [ "$limit_retry_at" -gt 0 ] &&
            now=$(uptime_seconds) && [ "$now" -ge "$limit_retry_at" ]; then
            limit_attempts=2 limit_retry_at=0 retry=1
        fi
    else
        limit_retry_at=0
    fi
    if [ "$retry" = 1 ]; then
        charge_slowly "$limit" || :
        check_limited_plan "$desired" "$limit" || return 1
    fi
    [ "$limit_reason" = driver_changed ] || slow_gear_loss_at=
    [ -z "$limit_reason" ] || reason=$limit_reason
    state=$requested_state
    if [ "$state" = "$desired" ]; then
        # Sysfs control readback reports policy. Battery current is a separate observation.
        observe_slow_current "$limit" "$battery_status"
    else
        slow_high_samples=0 slow_high_at=
    fi
    resume_charge || { state=unsupported; reason=restore_failed; }
}

apply_plan() {
    local key="$1" desired="$2" retry=0 automatic=0 now previous_state="$state"
    local observe_driver=0
    state=unsupported
    if [ "$key" != "$plan" ] || [ "$desired" != fast ]; then
        fast_rearm_after=0 fast_rearm_samples=0
    fi
    if [ "$desired" = fast ] && [ "$key" = "$plan" ] && [ "$requested_state" = stock ]; then
        if [ "$fast_failure" = fast_waiting_for_driver ]; then
            observe_driver=1
        elif [ "$fast_rearm_after" -gt 0 ] && [ "$fast_rearm_used" = 0 ] &&
            now=$(uptime_seconds) && [ "$now" -ge "$fast_rearm_after" ]; then
            observe_driver=1
        fi
    fi
    if [ "$observe_driver" = 1 ]; then
        # Retry only after the driver has independently released its gear limit.
        if fast_rearm_available; then
            fast_rearm_samples=$((fast_rearm_samples + 1))
        else
            fast_rearm_samples=0
        fi
        if [ "$fast_rearm_samples" -ge 2 ]; then
            automatic=1 retry=1
            [ "$fast_failure" = fast_waiting_for_driver ] || fast_rearm_used=1
            fast_rearm_after=0 fast_rearm_samples=0
        fi
    fi
    if [ "$key" != "$plan" ] || [ "$retry" = 1 ]; then
        restore_limits || { reason=restore_failed; return 1; }
        plan_reason= limit_mismatch=
        requested_state=unsupported
        case "$desired" in
            fast)
                if [ "$fast_cooling_pending" = 1 ] && [ "$automatic" = 0 ]; then
                    # Our reduced-mode votes have been released above. Let the
                    # stock thermal table settle before requesting fast again.
                    requested_state=stock fast_failure=fast_waiting_for_driver
                    fast_rearm_used=0
                elif charge_fast "$automatic"; then
                    requested_state=fast fast_cooling_pending=0
                fi
                ;;
            *) requested_state=stock ;;
        esac
        if [ "$requested_state" = unsupported ]; then
            restore_limits || { reason=restore_failed; return 1; }
            requested_state=stock
            if [ "$automatic" = 1 ] && [ "$fast_failure" = fast_gear_changed ] &&
                [ "$fast_rearm_used" = 0 ] && now=$(uptime_seconds); then
                # The gear changed between the qualifying samples and entry.
                fast_rearm_after=$((now + FAST_REARM_DELAY))
            fi
        fi
        plan=$key
    fi
    if [ "$requested_state" = fast ]; then
        if renew_thermal_guard; then
            check_fast_controls
        else
            fast_failure=thermal_monitor_unavailable
        fi
        if [ -n "$fast_failure" ]; then
            restore_limits || { reason=restore_failed; return 1; }
            requested_state=stock
            if [ "$previous_state" = fast ] && [ "$fast_failure" = fast_gear_changed ] &&
                [ "$fast_rearm_used" = 0 ] && now=$(uptime_seconds); then
                fast_rearm_after=$((now + FAST_REARM_DELAY))
            fi
        fi
    fi
    if ! limits_still_applied "$requested_state"; then
        restore_limits || { reason=restore_failed; return 1; }
        requested_state=stock
        case "$desired" in
            fast) fast_failure=driver_changed ;;
            *) plan_reason=driver_changed ;;
        esac
    fi
    state=$requested_state
    if [ "$desired" = fast ] && [ "$state" = stock ]; then
        reason=$fast_failure
    elif [ "$state" = fast ] && [ "$fast_driver_gear" != 0 ]; then
        reason=fast_driver_gear
    elif [ -n "$plan_reason" ]; then
        reason=$plan_reason
    fi
    resume_charge || { state=unsupported; reason=restore_failed; }
}

consume_cable() {
    local connected
    connected=$(usb_state)
    case "$connected" in
        1) missing_usb=0; return 0 ;;
        0)
            [ "$missing_usb" -ge 2 ] || missing_usb=$((missing_usb + 1))
            # A brief drop during charger renegotiation is not a new cable.
            if [ "$missing_usb" -ge 2 ]; then
                state=idle
                close_session || state=unsupported
            elif [ ! -e "$DATA/owned_pause" ]; then
                case "$plan" in
                    slow.*|reduced.*)
                        # Keep lower current through a transient negotiation drop.
                        state=unsupported ;;
                    *)
                        restore_limits
                        plan=
                        if valid_token "$session"; then state=stock; fi ;;
                esac
                if valid_token "$session"; then reason=cable_interrupted; fi
            fi
            ;;
        *)
            missing_usb=0
            restore_limits
            plan=
            state=unsupported
            reason=cable_interrupted
            ;;
    esac
    return 1
}

charge_pause_limit() {
    local previous="$1" capacity resume_at=$((charge_limit - 5))
    [ "$resume_at" -ge 1 ] || resume_at=1
    capacity=$(read_node "$BATTERY/capacity")
    if uint "$capacity" && [ "$capacity" -le 100 ]; then
        [ "$capacity" -ge "$charge_limit" ] || {
            [ "$previous" = "$charge_limit" ] && [ "$capacity" -gt "$resume_at" ]
        } || return 1
    else
        # An unreadable gauge must not clear an active pause for this limit.
        [ "$previous" = "$charge_limit" ] || return 1
    fi
    printf '%s\n' "$charge_limit"
}

charge_tick() {
    local selection= revision= source=auto config_valid=1 battery_status limit lower_deci upper_deci
    local pause_type= previous_limit= capacity_hold=
    reason= cable_online=0
    if charge_conflict; then
        close_session
        state=conflict
        return
    fi
    consume_cable || {
        fast_rearm_samples=0
        slow_gear_loss_at=
        reset_resume_window
        return
    }
    cable_online=1
    if ! valid_token "$session"; then
        session=$(read_node /proc/sys/kernel/random/uuid | tr -d '-')
        valid_token "$session" && atomic_write "$DATA/session" "$session" || {
            session= state=unsupported reason=session_unavailable
            return
        }
    fi
    if [ -r "$DATA/mode.$session" ]; then
        read -r selection revision 2>/dev/null < "$DATA/mode.$session"
    fi
    case "$selection" in
        fast|stock|slow) source=manual ;;
        *) selection=stock revision= ;;
    esac
    load_config || config_valid=0
    if [ -e "$DATA/owned_pause" ]; then
        IFS=' ' read -r pause_type previous_limit < "$DATA/owned_pause" || pause_type=thermal
        # Older journals may use 1 for thermal or include the schedule before the limit.
        case "$pause_type" in night|capacity) pause_type=capacity ;; *) pause_type=thermal ;; esac
        previous_limit=${previous_limit##*/}
    fi
    if [ "$charge_limit" -gt 0 ]; then
        capacity_hold=$(charge_pause_limit "$previous_limit")
    fi
    if [ "$selection" = stock ]; then
        apply_stock "$revision" "$source" "$capacity_hold"
        return
    fi
    if ! charge_nodes_available; then
        reason=thermal_control_unavailable
    elif [ "$config_valid" != 1 ]; then
        reason=config_invalid
    elif ! temp=$(battery_temp); then
        reason=temperature_unavailable
    fi
    if [ -n "$reason" ]; then
        slow_gear_loss_at=
        reset_resume_window
        if [ -n "$capacity_hold" ]; then
            mode=$selection last_selection=$revision selection_source=$source
            reason=charge_limit
            apply_pause "${pause_type:-capacity} $capacity_hold"
        else
            # A thermal pause still needs a valid temperature before release.
            restore_limits && { [ "$pause_type" != capacity ] || resume_charge; } || reason=restore_failed
            plan= state=unsupported
        fi
        return
    fi
    # A new selection may retry a plan the driver did not accept.
    if [ "$revision" != "$last_selection" ] && [ "$requested_state" = stock ]; then
        case "$plan" in
            fast)
                if [ "$fast_failure" != fast_waiting_for_driver ]; then
                    plan= fast_gear_retry_used=0
                fi
                ;;
            slow.*|reduced.*) plan= ;;
        esac
    fi
    last_selection=$revision mode=$selection selection_source=$source
    [ "$mode" = fast ] || fast_cooling_pending=0
    lower_deci=$((lower * 10))
    upper_deci=$((upper * 10))
    if should_pause "$lower_deci" "$upper_deci" "$pause_type"; then
        [ "$mode" != fast ] || fast_cooling_pending=1
        apply_pause "thermal${capacity_hold:+ $capacity_hold}"
    elif [ -n "$capacity_hold" ]; then
        reason=charge_limit
        apply_pause "capacity $capacity_hold"
    else
        battery_status=$(read_node "$BATTERY/status")
        if [ "$lower" -eq "$upper" ]; then
            reduced=0
        elif [ "$temp" -ge "$lower_deci" ]; then
            reduced=1
        elif [ "$temp" -le "$((lower_deci - 10))" ] || [ "$pause_type" = thermal ]; then
            reduced=0
        fi
        if [ "$reduced" = 1 ]; then
            [ "$mode" != fast ] || fast_cooling_pending=1
            limit=$reduced_ma
            if [ "$mode" = slow ] && [ "$slow_ma" -lt "$limit" ]; then limit=$slow_ma; fi
            apply_limited_plan "reduced.$limit" reduced "$limit" "$battery_status"
        elif [ "$mode" = slow ] && [ "$battery_status" != Full ]; then
            if [ "$battery_status" = Charging ] || [ -e "$DATA/owned_pause" ]; then
                apply_limited_plan "slow.$slow_ma" slow "$slow_ma" "$battery_status"
            else
                reason=charging_inactive
                case "$plan" in
                    slow.*|reduced.*) apply_limited_plan "slow.$slow_ma" slow "$slow_ma" "$battery_status" ;;
                    *) apply_plan stock stock ;;
                esac
            fi
        elif [ "$mode" = fast ]; then
            if [ "$temp" -lt 150 ]; then
                reason=battery_cold
            elif [ "$battery_status" = Full ]; then
                reason=battery_full
            elif [ "$battery_status" != Charging ]; then
                reason=charging_inactive
            elif [ "$(read_node "$BATTERY/health")" != Good ]; then
                reason=battery_health
            fi
            if [ -z "$reason" ]; then
                apply_plan fast fast
            else
                apply_plan stock stock
            fi
        else
            reason=battery_full
            reset_slow_plan
            apply_plan stock stock
        fi
    fi

}

[ "$(id -u)" -eq 0 ] && is_pandora || exit 1
[ "$1" = cleanup ] || backend_enabled || exit 1
mkdir -p "$DATA" || exit 1
session=$(read_node "$DATA/session")

if valid_token "$session" && [ -r "$DATA/status" ]; then
    # Carry over the mode sequence only for the same cable session.
    saved_token= saved_sequence= saved_mode=
    while IFS='=' read -r name value; do
        case "$name" in
            session) saved_token=$value ;;
            mode_sequence) saved_sequence=$value ;;
            sequenced_mode) saved_mode=$value ;;
        esac
    done < "$DATA/status"
    if [ "$saved_token" = "$session" ] && uint "$saved_sequence"; then
        mode_sequence=$saved_sequence sequenced_mode=$saved_mode
    fi
fi

if [ "$1" = cleanup ]; then
    close_session
    result=$?
    [ "$result" = 0 ] || state=unsupported
    publish_status
    exit "$result"
fi

worker_cleanup() {
    local result
    close_session
    publish_status
    result=$?
    clear_worker_ready "$$"
    return "$result"
}

backend_process_matches "$SCREENON_SUPERVISOR_PID" "$MODDIR/boot-completed.sh" || {
    log_warning "温控引擎 $ENGINE_VERSION 工作进程找不到监督器"
    exit 1
}
trap 'worker_cleanup; exit' INT TERM
ready=0 ready_error=0
while backend_enabled && kill -0 "$SCREENON_SUPERVISOR_PID" 2>/dev/null; do
    charge_tick
    accepted=0
    if [ "$cable_online" = 1 ] && valid_token "$session" && [ "$state" != unsupported ]; then
        case "$mode/$state/$reason" in
            stock/stock/user_stock|stock/stock/auto_stock|stock/paused/charge_limit|fast/*|slow/*) accepted=1 ;;
        esac
    fi
    if [ "$accepted" = 1 ] && [ "$sequenced_mode" != "$mode/$selection_source" ]; then
        mode_sequence=$((mode_sequence + 1))
        sequenced_mode="$mode/$selection_source"
    fi
    if publish_status; then
        if [ "$ready" = 0 ]; then
            if atomic_write "$WORKER_READY" "$ENGINE_VERSION $$ $SCREENON_SUPERVISOR_PID"; then
                ready=1
                log_backend i "温控引擎 $ENGINE_VERSION 已发布首个状态"
            elif [ "$ready_error" = 0 ]; then
                ready_error=1
                log_warning "温控引擎 $ENGINE_VERSION 无法写入工作进程就绪标记"
            fi
        fi
        if [ "$accepted" = 1 ] && [ "$announced_sequence" != "$mode_sequence" ]; then
            announced_sequence=$mode_sequence
            notify_app CONNECTED "$session" "$mode" "$selection_source" "$mode_sequence"
        fi
    elif [ "$ready_error" = 0 ]; then
        ready_error=1
        log_warning "温控引擎 $ENGINE_VERSION 无法写入后台状态"
    fi
    if [ -e "$DATA/owned_thermal" ]; then sleep 1; else sleep 2; fi
done
worker_cleanup
