#!/system/bin/sh

umask 077

ROOT=/data/adb/ak_toolbox/battery
DATA=$ROOT/data
ENABLED=$ROOT/enabled
ACTIVE_ENGINE=$ROOT/active_engine
BOOT_DIR=/data/adb/boot-completed.d
BOOT_HOOK=$BOOT_DIR/ak-toolbox-battery.sh
HOOK_COMMENT='# AK Toolbox battery stats boot hook'
BUSYBOX=/data/adb/ksu/bin/busybox
export ASH_STANDALONE=1

fail() {
    printf '%s\n' "$1" >&2
    exit 1
}

valid_version() {
    case "$1" in ''|0*|*[!0-9]*) return 1 ;; esac
    [ "${#1}" -le 10 ]
}

safe_file() {
    [ -f "$1" ] && [ ! -L "$1" ] && [ -r "$1" ]
}

publish() {
    if [ -e "$1" ] || [ -L "$1" ]; then safe_file "$1" || return 1; fi
    printf '%s\n' "$2" > "$WORK/marker" && mv -f "$WORK/marker" "$1"
}

cleanup_setup() {
    [ -z "$BOOT_TEMP" ] || rm -f "$BOOT_TEMP"
    [ -z "$WORK" ] || rm -rf "$WORK"
}

managed_hook() {
    safe_file "$BOOT_HOOK" && grep -Fxq "$HOOK_COMMENT" "$BOOT_HOOK"
}

install_boot_hook() {
    [ ! -L "$BOOT_DIR" ] && mkdir -p "$BOOT_DIR" || return 1
    if [ -e "$BOOT_HOOK" ] || [ -L "$BOOT_HOOK" ]; then managed_hook || return 1; fi
    BOOT_TEMP=$(mktemp "$BOOT_DIR/.ak-toolbox-battery.XXXXXXXX") || return 1
    cat > "$BOOT_TEMP" <<'BOOT' || return 1
#!/system/bin/sh
# AK Toolbox battery stats boot hook
root=/data/adb/ak_toolbox/battery
[ -f "$root/enabled" ] || exit 0
IFS= read -r version 2>/dev/null < "$root/active_engine" || exit 1
case "$version" in ''|0*|*[!0-9]*) exit 1 ;; esac
[ "${#version}" -le 10 ] || exit 1
busybox=/data/adb/ksu/bin/busybox
[ -x "$busybox" ] || exit 1
export ASH_STANDALONE=1
exec "$busybox" sh "$root/engine-$version/launch.sh"
BOOT
    chmod 700 "$BOOT_TEMP" && mv -f "$BOOT_TEMP" "$BOOT_HOOK" || return 1
    BOOT_TEMP=
}

install_engine() {
    local engine="$ROOT/engine-$VERSION" script staged="$WORK/engine"
    for script in common launch daemon ctl; do
        safe_file "$PAYLOAD/$script.sh" || return 1
    done
    if [ -d "$engine" ]; then
        [ ! -L "$engine" ] || return 1
        local same=1
        for script in "$PAYLOAD"/*.sh; do
            safe_file "$script" && safe_file "$engine/${script##*/}" &&
                cmp -s "$script" "$engine/${script##*/}" || { same=0; break; }
        done
        [ "$same" = 1 ] && return 0
        rm -rf "$engine" || return 1
    fi
    mkdir "$staged" || return 1
    for script in "$PAYLOAD"/*.sh; do
        safe_file "$script" && cp "$script" "$staged/" || return 1
    done
    chmod 700 "$staged"/*.sh 2>/dev/null || true
    mv "$staged" "$engine"
}

stop_daemon() {
    local version pid rest
    rm -f "$ENABLED"
    mkdir -p "$DATA" || return 1
    : > "$DATA/stopping" || return 1
    if [ -r "$DATA/worker_ready" ]; then
        IFS=' ' read -r version pid rest 2>/dev/null < "$DATA/worker_ready" || true
        case "$pid" in ''|*[!0-9]*) pid= ;; esac
        if [ -n "$pid" ] && [ "$pid" -gt 1 ]; then
            kill -TERM "$pid" 2>/dev/null || true
            local i
            for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
                kill -0 "$pid" 2>/dev/null || break
                sleep 0.2
            done
            kill -KILL "$pid" 2>/dev/null || true
        fi
    fi
    rm -f "$DATA/worker_ready"
}

prune_old_engines() {
    local dir base
    for dir in "$ROOT"/engine-*; do
        [ -d "$dir" ] || continue
        base=${dir##*/engine-}
        [ "$base" = "$VERSION" ] && continue
        rm -rf "$dir" 2>/dev/null || true
    done
}

ACTION="$1"
VERSION="$2"
PAYLOAD="$3"

[ "$(id -u)" -eq 0 ] || fail '需要 Root 权限'
[ -x "$BUSYBOX" ] || exit 45
valid_version "$VERSION" || fail '版本号无效'

BOOT_TEMP=
WORK=
trap cleanup_setup EXIT
mkdir -p /data/adb/ak_toolbox "$ROOT" "$DATA" || fail '无法创建数据目录'
WORK=$(mktemp -d "$ROOT/.setup.XXXXXXXX") || fail '无法创建临时目录'

case "$ACTION" in
    status)
        if [ ! -f "$ENABLED" ]; then
            exit 41
        fi
        IFS= read -r active 2>/dev/null < "$ACTIVE_ENGINE" || exit 47
        [ "$active" = "$VERSION" ] || exit 47
        if [ -r "$DATA/worker_ready" ]; then
            IFS=' ' read -r wv wp rest 2>/dev/null < "$DATA/worker_ready" || true
            if [ "$wv" = "$VERSION" ] && [ -n "$wp" ] && kill -0 "$wp" 2>/dev/null; then
                exit 0
            fi
        fi
        "$BUSYBOX" sh "$ROOT/engine-$VERSION/launch.sh" || exit 1
        exit 0
        ;;
    enable)
        stop_daemon || fail '无法停止旧后台进程'
        install_engine || fail '无法安装电量统计后台脚本'
        publish "$ACTIVE_ENGINE" "$VERSION" || fail '无法记录引擎版本'
        install_boot_hook || fail '无法写入开机脚本'
        rm -f "$DATA/stopping" || fail '无法清除停止标记'
        publish "$ENABLED" 1 || fail '无法写入启用标记'
        prune_old_engines
        "$BUSYBOX" sh "$ROOT/engine-$VERSION/launch.sh" || fail '无法启动电量统计后台'
        exit 0
        ;;
    disable)
        if [ -e "$BOOT_HOOK" ] || [ -L "$BOOT_HOOK" ]; then
            managed_hook && rm -f "$BOOT_HOOK" || fail '无法移除开机脚本'
        fi
        stop_daemon || fail '无法停止后台进程'
        exit 0
        ;;
    *)
        fail '未知操作'
        ;;
esac
