#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"

[ "$(id -u)" -eq 0 ] || { echo '需要 Root 权限'; exit 1; }
mkdir -p "$DATA" || exit 1

wake_daemon() {
    local v p rest
    [ -r "$WORKER_READY" ] || return 1
    IFS=' ' read -r v p rest 2>/dev/null < "$WORKER_READY" || return 1
    uint "$p" && [ "$p" -gt 1 ] && kill -USR1 "$p" 2>/dev/null
}

request_flush() {
    worker_ready || return 0
    : > "$DATA/flush_req"
    wake_daemon
    local i
    for i in 1 2 3 4 5 6 7 8 9 10; do
        [ ! -e "$DATA/flush_req" ] && return 0
        sleep 0.1
    done
    rm -f "$DATA/flush_req"
}

case "$1" in
    snapshot)
        request_flush
        wanted="$2"
        target=
        printf '%s\n' '---CYCLES---'
        if [ -r "$INDEX" ]; then
            while IFS= read -r id; do
                uint "$id" && [ -r "$DATA/cycle.$id.meta" ] || continue
                IFS= read -r meta < "$DATA/cycle.$id.meta" || continue
                printf '%s %s\n' "$id" "$meta"
                if [ -z "$target" ] || [ "$id" = "$wanted" ]; then
                    target=$id
                fi
            done < "$INDEX"
        fi
        printf '%s\n' "---TARGET=$target---"
        printf '%s\n' '---SAMPLES---'
        if uint "$target" && [ -r "$DATA/cycle.$target.samples.tsv" ]; then
            cat "$DATA/cycle.$target.samples.tsv"
        fi
        printf '%s\n' '---APPS---'
        if uint "$target" && [ -r "$DATA/cycle.$target.apps.tsv" ]; then
            cat "$DATA/cycle.$target.apps.tsv"
        fi
        ;;
    list)
        request_flush
        [ -r "$INDEX" ] || exit 0
        while IFS= read -r id; do
            uint "$id" && [ -r "$DATA/cycle.$id.meta" ] || continue
            IFS= read -r meta < "$DATA/cycle.$id.meta" || continue
            printf '%s %s\n' "$id" "$meta"
        done < "$INDEX"
        ;;
    samples)
        id="$2"
        uint "$id" && [ -r "$DATA/cycle.$id.samples.tsv" ] || exit 0
        cat "$DATA/cycle.$id.samples.tsv"
        ;;
    apps)
        id="$2"
        uint "$id" && [ -r "$DATA/cycle.$id.apps.tsv" ] || exit 0
        cat "$DATA/cycle.$id.apps.tsv"
        ;;
    reset)
        if worker_ready; then
            : > "$DATA/reset_req"
            wake_daemon
            for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
                [ ! -e "$DATA/reset_req" ] && exit 0
                sleep 0.1
            done
            rm -f "$DATA/reset_req"
        else
            if [ -r "$INDEX" ]; then
                IFS= read -r first_id < "$INDEX" || first_id=
                if uint "$first_id"; then
                    rm -f "$DATA/cycle.$first_id.meta" "$DATA/cycle.$first_id.samples.tsv" "$DATA/cycle.$first_id.apps.tsv"
                    grep -Fxv "$first_id" "$INDEX" > "$DATA/index.$$.tmp" 2>/dev/null || : > "$DATA/index.$$.tmp"
                    mv -f "$DATA/index.$$.tmp" "$INDEX"
                fi
            fi
        fi
        ;;
    live)
        [ -r "$DATA/live" ] && cat "$DATA/live"
        ;;
    status)
        if worker_ready; then
            echo "running=1"
        else
            echo "running=0"
        fi
        ;;
    *)
        exit 1
        ;;
esac
