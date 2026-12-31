#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"

[ "$(id -u)" -eq 0 ] && backend_enabled || exit 1
mkdir -p "$DATA" || exit 1
exec 9<> "$DATA/daemon.lock" || exit 1
flock -n 0 <&9 || exit 0

sleep_pid=
wake_flag=0
stop_flag=0

on_wake() {
    wake_flag=1
    [ -n "$sleep_pid" ] && kill "$sleep_pid" 2>/dev/null || true
}

on_stop() {
    stop_flag=1
    [ -n "$sleep_pid" ] && kill "$sleep_pid" 2>/dev/null || true
}

trap on_wake USR1
trap on_stop TERM INT HUP

atomic_write "$WORKER_READY" "$ENGINE_VERSION $$" || exit 1

# Active cycle in-memory state
c_id=
c_started_ms=0
c_ended_ms=0
c_start_lvl=0
c_end_lvl=0
c_on_ms=0
c_off_ms=0
c_on_mah_x1000=0
c_off_mah_x1000=0
c_on_mwh_x1000=0
c_off_mwh_x1000=0
c_on_drop_x100=0
c_off_drop_x100=0
c_max_temp=0
c_active=1

# Pending current-app RAM accumulator (flushed on app switch or periodic flush)
p_pkg=
p_fg_ms=0
p_mah_x1000=0
p_mwh_x1000=0
p_temp_wsum=0
p_max_temp=0

dirty=0
last_flush_up=0
last_sample_up=0
last_sample_lvl=-1
last_sample_chg=0
last_sample_pkg=

last_tick_up=0
last_lvl=-1
last_cc=-1
last_screen=1
was_plugged=0
plugged_since_up=0
plugged_start_lvl=-1

save_cycle_meta() {
    [ -n "$c_id" ] || return 0
    atomic_write "$DATA/cycle.$c_id.meta" \
        "$c_started_ms $c_ended_ms $c_start_lvl $c_end_lvl $c_on_ms $c_off_ms $c_on_mah_x1000 $c_off_mah_x1000 $c_on_mwh_x1000 $c_off_mwh_x1000 $c_on_drop_x100 $c_off_drop_x100 $c_max_temp $c_active"
}

flush_pending_app() {
    [ -n "$c_id" ] && [ -n "$p_pkg" ] && [ "$p_fg_ms" -gt 0 ] || {
        p_fg_ms=0; p_mah_x1000=0; p_mwh_x1000=0; p_temp_wsum=0; p_max_temp=0
        return 0
    }
    local apps_file="$DATA/cycle.$c_id.apps.tsv"
    local tmp_file="$DATA/cycle.$c_id.apps.$$.tmp"
    touch "$apps_file" 2>/dev/null || return 0
    awk -F '\t' -v OFS='\t' \
        -v pkg="$p_pkg" -v d_fg="$p_fg_ms" -v d_mah="$p_mah_x1000" \
        -v d_mwh="$p_mwh_x1000" -v d_tw="$p_temp_wsum" -v d_mt="$p_max_temp" '
        BEGIN { found = 0 }
        NF >= 6 && $1 == pkg {
            found = 1
            mt = ($6 + 0 > d_mt + 0) ? ($6 + 0) : (d_mt + 0)
            printf "%s\t%.0f\t%.0f\t%.0f\t%.0f\t%d\n", $1, $2 + d_fg, $3 + d_mah, $4 + d_mwh, $5 + d_tw, mt
            next
        }
        NF >= 6 { print }
        END {
            if (!found) {
                printf "%s\t%.0f\t%.0f\t%.0f\t%.0f\t%d\n", pkg, d_fg, d_mah, d_mwh, d_tw, d_mt
            }
        }
    ' "$apps_file" > "$tmp_file" && mv -f "$tmp_file" "$apps_file"
    p_fg_ms=0
    p_mah_x1000=0
    p_mwh_x1000=0
    p_temp_wsum=0
    p_max_temp=0
}

flush_all() {
    flush_pending_app
    if [ "$dirty" = 1 ]; then
        save_cycle_meta
        dirty=0
    fi
    last_flush_up=$(uptime_ms) || last_flush_up=0
}

prune_cycles() {
    [ -r "$INDEX" ] || return 0
    local tmp="$DATA/index.$$.tmp"
    head -n "$KEEP_CYCLES" "$INDEX" > "$tmp" && mv -f "$tmp" "$INDEX"
    local retained file base
    retained=$(tr '\n' ' ' < "$INDEX")
    for file in "$DATA"/cycle.*.meta "$DATA"/cycle.*.samples.tsv "$DATA"/cycle.*.apps.tsv; do
        [ -e "$file" ] || continue
        base=${file##*/cycle.}
        base=${base%%.*}
        case " $retained " in
            *" $base "*) continue ;;
            *) rm -f "$file" ;;
        esac
    done
}

start_new_cycle() {
    local ts="$1" lvl="$2" temp="$3" replace_current="$4"
    flush_all
    if [ -n "$c_id" ]; then
        if [ "$replace_current" = 1 ]; then
            rm -f "$DATA/cycle.$c_id.meta" "$DATA/cycle.$c_id.samples.tsv" "$DATA/cycle.$c_id.apps.tsv"
            if [ -r "$INDEX" ]; then
                grep -Fxv "$c_id" "$INDEX" > "$DATA/index.$$.tmp" 2>/dev/null || : > "$DATA/index.$$.tmp"
                mv -f "$DATA/index.$$.tmp" "$INDEX"
            fi
        else
            c_active=0
            c_ended_ms=$ts
            save_cycle_meta
        fi
    fi

    c_id=$ts
    c_started_ms=$ts
    c_ended_ms=0
    c_start_lvl=$lvl
    c_end_lvl=$lvl
    c_on_ms=0
    c_off_ms=0
    c_on_mah_x1000=0
    c_off_mah_x1000=0
    c_on_mwh_x1000=0
    c_off_mwh_x1000=0
    c_on_drop_x100=0
    c_off_drop_x100=0
    c_max_temp=$temp
    c_active=1
    p_pkg=
    p_fg_ms=0; p_mah_x1000=0; p_mwh_x1000=0; p_temp_wsum=0; p_max_temp=0

    : > "$DATA/cycle.$c_id.samples.tsv"
    : > "$DATA/cycle.$c_id.apps.tsv"
    save_cycle_meta
    {
        printf '%s\n' "$c_id"
        if [ -r "$INDEX" ]; then
            grep -Fxv "$c_id" "$INDEX" 2>/dev/null | head -n "$((KEEP_CYCLES - 1))"
        fi
    } > "$DATA/index.$$.tmp" && mv -f "$DATA/index.$$.tmp" "$INDEX"
    prune_cycles
    dirty=0
    last_sample_up=0
}

recover_active_cycle() {
    [ -r "$INDEX" ] || return 1
    local first_id
    IFS= read -r first_id < "$INDEX" || return 1
    uint "$first_id" && [ -r "$DATA/cycle.$first_id.meta" ] || return 1
    local s e sl el onm offm onmah offmah onmwh offmwh ond offd mt act extra
    read -r s e sl el onm offm onmah offmah onmwh offmwh ond offd mt act extra < "$DATA/cycle.$first_id.meta" || return 1
    [ "$act" = 1 ] || return 1
    c_id=$first_id
    c_started_ms=$s; c_ended_ms=$e; c_start_lvl=$sl; c_end_lvl=$el
    c_on_ms=$onm; c_off_ms=$offm
    c_on_mah_x1000=$onmah; c_off_mah_x1000=$offmah
    c_on_mwh_x1000=$onmwh; c_off_mwh_x1000=$offmwh
    c_on_drop_x100=$ond; c_off_drop_x100=$offd
    c_max_temp=$mt; c_active=1
    return 0
}

append_sample() {
    local ts="$1" screen="$2" pkg="$3"
    local sf="$DATA/cycle.$c_id.samples.tsv"
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
        "$ts" "$b_level" "$b_temp" "$b_cur_ma" "$b_volt" "$screen" "$b_charging" "$pkg" >> "$sf"
    local count
    count=$(wc -l < "$sf" 2>/dev/null | tr -d '[:space:]')
    if uint "$count" && [ "$count" -gt "$((MAX_SAMPLES + 120))" ]; then
        awk 'NR > 400 || NR % 2 == 0' "$sf" > "$sf.$$.tmp" && mv -f "$sf.$$.tmp" "$sf"
    fi
}

write_live() {
    local ts="$1" screen="$2" pkg="$3"
    atomic_write "$DATA/live" "$(printf 'ts=%s\nlevel=%s\ntemp=%s\ncurrent_ma=%s\nvoltage_mv=%s\nscreen_on=%s\ncharging=%s\nfull=%s\nplugged=%s\npkg=%s\ncycle_id=%s\n' \
        "$ts" "$b_level" "$b_temp" "$b_cur_ma" "$b_volt" "$screen" "$b_charging" "$b_full" "$b_plugged" "$pkg" "$c_id")"
}

# Initial load
read_battery_snapshot
init_ts=$(now_ms)
[ "$b_level" -ge 0 ] || b_level=0
if ! recover_active_cycle; then
    start_new_cycle "$init_ts" "$b_level" "$b_temp" 0
fi
last_screen=$(read_screen_on)
last_tick_up=$(uptime_ms) || last_tick_up=0
last_flush_up=$last_tick_up
last_lvl=$b_level
last_cc=$b_cc
was_plugged=$b_plugged
[ "$was_plugged" = 1 ] && { plugged_since_up=$last_tick_up; plugged_start_lvl=$b_level; }

while [ "$stop_flag" = 0 ] && backend_enabled; do
    wake_flag=0
    now_ts=$(now_ms)
    now_up=$(uptime_ms) || now_up=$((last_tick_up + 4000))
    read_battery_snapshot
    screen_on=$(read_screen_on)
    fg_pkg=
    if [ "$screen_on" = 1 ]; then
        fg_pkg=$(read_foreground_pkg)
    fi

    # Handle manual reset request
    if [ -e "$DATA/reset_req" ]; then
        rm -f "$DATA/reset_req"
        start_new_cycle "$now_ts" "$b_level" "$b_temp" 1
        append_sample "$now_ts" "$screen_on" "$fg_pkg"
        last_sample_up=$now_up
        last_sample_lvl=$b_level
        last_sample_chg=$b_charging
        last_sample_pkg=$fg_pkg
        last_tick_up=$now_up
        last_lvl=$b_level
        last_cc=$b_cc
        write_live "$now_ts" "$screen_on" "$fg_pkg"
        continue
    fi

    # Cycle auto-segmentation on unplug after charging
    force_sample=0
    if [ "$b_plugged" = 1 ] && [ "$was_plugged" = 0 ]; then
        plugged_since_up=$now_up
        plugged_start_lvl=$b_level
        force_sample=1
    elif [ "$b_plugged" = 0 ] && [ "$was_plugged" = 1 ]; then
        charged_ms=0
        [ "$plugged_since_up" -gt 0 ] && charged_ms=$((now_up - plugged_since_up))
        gained=0
        [ "$plugged_start_lvl" -ge 0 ] && [ "$b_level" -ge 0 ] && gained=$((b_level - plugged_start_lvl))
        if [ "$b_level" -ge 90 ] || [ "$gained" -ge 2 ] || [ "$charged_ms" -ge 60000 ]; then
            start_new_cycle "$now_ts" "$b_level" "$b_temp" 0
        fi
        plugged_since_up=0
        plugged_start_lvl=-1
        force_sample=1
    fi
    was_plugged=$b_plugged

    # Accumulate interval metrics in RAM
    dt_ms=$((now_up - last_tick_up))
    if [ "$dt_ms" -gt 0 ] && [ "$dt_ms" -lt 14400000 ]; then
        if [ "$b_level" -ge 0 ]; then
            c_end_lvl=$b_level
        fi
        [ "$b_temp" -gt "$c_max_temp" ] && c_max_temp=$b_temp

        if [ "$b_plugged" = 0 ] && [ "$b_charging" = 0 ]; then
            drop_x100=0
            if [ "$last_lvl" -ge 0 ] && [ "$b_level" -ge 0 ] && [ "$last_lvl" -gt "$b_level" ]; then
                drop_x100=$(( (last_lvl - b_level) * 100 ))
            fi

            mah_x1000=0
            mwh_x1000=0
            if [ "$last_screen" = 0 ] && [ "$dt_ms" -gt 15000 ] && [ "$last_cc" -gt 0 ] && [ "$b_cc" -gt 0 ] && [ "$last_cc" -gt "$b_cc" ]; then
                # Hardware coulomb counter delta in uAh == mAh * 1000!
                mah_x1000=$((last_cc - b_cc))
                v_mv=$b_volt
                [ "$v_mv" -gt 0 ] || v_mv=3850
                mwh_x1000=$(( mah_x1000 * v_mv / 1000 ))
            else
                abs_ma=${b_cur_ma#-}
                if uint "$abs_ma" && [ "$abs_ma" -gt 0 ]; then
                    # mah_x1000 = abs_ma * dt_ms / 3600
                    mah_x1000=$(( abs_ma * dt_ms / 3600 ))
                    v_mv=$b_volt
                    [ "$v_mv" -gt 0 ] || v_mv=3850
                    mwh_x1000=$(( mah_x1000 * v_mv / 1000 ))
                fi
            fi

            if [ "$last_screen" = 1 ] && [ "$screen_on" = 1 ]; then
                c_on_ms=$((c_on_ms + dt_ms))
                c_on_mah_x1000=$((c_on_mah_x1000 + mah_x1000))
                c_on_mwh_x1000=$((c_on_mwh_x1000 + mwh_x1000))
                c_on_drop_x100=$((c_on_drop_x100 + drop_x100))

                if [ -n "$fg_pkg" ]; then
                    if [ -n "$p_pkg" ] && [ "$p_pkg" != "$fg_pkg" ]; then
                        flush_pending_app
                    fi
                    p_pkg=$fg_pkg
                    p_fg_ms=$((p_fg_ms + dt_ms))
                    p_mah_x1000=$((p_mah_x1000 + mah_x1000))
                    p_mwh_x1000=$((p_mwh_x1000 + mwh_x1000))
                    if [ "$b_temp" -gt 0 ]; then
                        p_temp_wsum=$((p_temp_wsum + b_temp * dt_ms))
                        [ "$b_temp" -gt "$p_max_temp" ] && p_max_temp=$b_temp
                    fi
                fi
            else
                c_off_ms=$((c_off_ms + dt_ms))
                c_off_mah_x1000=$((c_off_mah_x1000 + mah_x1000))
                c_off_mwh_x1000=$((c_off_mwh_x1000 + mwh_x1000))
                c_off_drop_x100=$((c_off_drop_x100 + drop_x100))
            fi
            dirty=1
        fi
    fi

    # Screen state change -> flush immediately
    if [ "$screen_on" != "$last_screen" ]; then
        flush_all
        force_sample=1
    fi

    last_tick_up=$now_up
    last_lvl=$b_level
    [ "$b_cc" -gt 0 ] && last_cc=$b_cc
    last_screen=$screen_on

    # Record timeline sample point
    sample_age=$((now_up - last_sample_up))
    if [ "$force_sample" = 1 ] || [ "$last_sample_up" = 0 ] || \
       [ "$sample_age" -ge 30000 ] || \
       [ "$b_level" != "$last_sample_lvl" ] || \
       [ "$b_charging" != "$last_sample_chg" ] || \
       { [ -n "$fg_pkg" ] && [ "$fg_pkg" != "$last_sample_pkg" ]; }; then
        append_sample "$now_ts" "$screen_on" "$fg_pkg"
        last_sample_up=$now_up
        last_sample_lvl=$b_level
        last_sample_chg=$b_charging
        last_sample_pkg=$fg_pkg
    fi

    # Batch flush to disk every 30s (screen on) / 60s (screen off) or on demand
    flush_interval=30000
    [ "$screen_on" = 0 ] && flush_interval=60000
    if [ -e "$DATA/flush_req" ] || [ $((now_up - last_flush_up)) -ge "$flush_interval" ]; then
        flush_all
        rm -f "$DATA/flush_req"
    fi

    write_live "$now_ts" "$screen_on" "$fg_pkg"

    [ "$stop_flag" = 0 ] && backend_enabled || break
    interval=4
    [ "$screen_on" = 0 ] && interval=30
    sleep "$interval" &
    sleep_pid=$!
    wait "$sleep_pid" 2>/dev/null || true
    sleep_pid=
done

flush_all
rm -f "$WORKER_READY"
exit 0
