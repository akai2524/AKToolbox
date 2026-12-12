#!/system/bin/sh

umask 077

ROOT=/data/adb/ak_toolbox/charge
DATA=$ROOT/data
LEGACY=/data/adb/screenon_charge
ENABLED=$ROOT/enabled
ACTIVE_ENGINE=$ROOT/active_engine
BOOT_DIR=/data/adb/boot-completed.d
BOOT_HOOK=$BOOT_DIR/ak-toolbox-charge.sh
HOOK_COMMENT='# AK Toolbox charge boot hook'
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

legacy_installed() {
    [ -d /data/adb/modules/screenon_charge ] || [ -d /data/adb/modules_update/screenon_charge ]
}

read_active_engine() {
    safe_file "$ACTIVE_ENGINE" && IFS= read -r active < "$ACTIVE_ENGINE" && valid_version "$active" &&
        safe_file "$ROOT/engine-$active/launch.sh"
}

publish() {
    if [ -e "$1" ] || [ -L "$1" ]; then safe_file "$1" || return 1; fi
    printf '%s\n' "$2" > "$WORK/marker" && mv -f "$WORK/marker" "$1"
}

cleanup_setup() {
    [ -z "$BOOT_TEMP" ] || rm -f "$BOOT_TEMP"
    [ -z "$WORK" ] || rm -rf "$WORK"
}

safe_file() {
    [ -f "$1" ] && [ ! -L "$1" ] && [ -r "$1" ]
}

snapshot_history() {
    local source="$LEGACY/charging-history" archive="$WORK/charging-history"
    local id boot started_epoch started elapsed active extra
    if [ -d "$source" ]; then [ ! -L "$source" ] && [ -r "$source" ] && [ -x "$source" ] || return 1; fi
    [ ! -e "$source/index" ] || safe_file "$source/index" || return 1
    [ -f "$source/index" ] || return 0
    mkdir "$archive" && : > "$archive/index" && cp "$source/index" "$WORK/old-index" || return 1
    while IFS= read -r id; do
        case "$id" in *[!0-9a-f]*) return 1 ;; esac
        [ "${#id}" -eq 32 ] && safe_file "$source/$id.meta" || return 1
        IFS=' ' read -r boot started_epoch started elapsed active extra < "$source/$id.meta" || return 1
        [ -z "$extra" ] || return 1
        case "$active" in
            1) continue ;;
            0) ;;
            *) return 1 ;;
        esac
        safe_file "$source/$id.tsv" && cp "$source/$id.meta" "$source/$id.tsv" "$archive" &&
            printf '%s\n' "$id" >> "$archive/index" || return 1
    done < "$WORK/old-index"
    if [ -s "$archive/index" ]; then mv "$archive" "$DATA/charging-history"; fi
}

snapshot_legacy() {
    [ -f "$ROOT/legacy_snapshot" ] && return 0
    if [ ! -d "$LEGACY" ] && ! legacy_installed; then return 0; fi
    if [ -d "$LEGACY" ]; then [ ! -L "$LEGACY" ] && [ -r "$LEGACY" ] && [ -x "$LEGACY" ] || return 1; fi

    if [ ! -e "$DATA/config" ] && [ -e "$LEGACY/config" ]; then
        safe_file "$LEGACY/config" && cp "$LEGACY/config" "$WORK/config" &&
            mv "$WORK/config" "$DATA/config" || return 1
    fi
    if [ ! -e "$DATA/charging-history" ]; then snapshot_history || return 1; fi
    publish "$ROOT/legacy_snapshot" ready
}

install_engine() {
    local engine="$ROOT/engine-$VERSION" script
    local staged="$WORK/engine"
    for script in launch ctl common charger daemon history boot-completed; do
        safe_file "$PAYLOAD/$script.sh" || return 1
    done
    if [ -d "$engine" ]; then
        [ ! -L "$engine" ] || return 1
        for script in "$PAYLOAD"/*.sh; do
            safe_file "$script" && safe_file "$engine/${script##*/}" &&
                cmp -s "$script" "$engine/${script##*/}" || return 1
        done
        return 0
    fi
    mkdir "$staged" || return 1
    for script in "$PAYLOAD"/*.sh; do
        safe_file "$script" && cp "$script" "$staged/" || return 1
    done
    mv "$staged" "$engine"
}

managed_hook() {
    safe_file "$BOOT_HOOK" && grep -Fxq "$HOOK_COMMENT" "$BOOT_HOOK"
}

install_boot_hook() {
    [ ! -L "$BOOT_DIR" ] && mkdir -p "$BOOT_DIR" || return 1
    if [ -e "$BOOT_HOOK" ] || [ -L "$BOOT_HOOK" ]; then managed_hook || return 1; fi
    BOOT_TEMP=$(mktemp "$BOOT_DIR/.ak-toolbox-charge.XXXXXXXX") || return 1
    cat > "$BOOT_TEMP" <<'BOOT' || return 1
#!/system/bin/sh
# AK Toolbox charge boot hook
root=/data/adb/ak_toolbox/charge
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

lock_daemon() {
    exec 9<> "$DATA/daemon.lock" || return 1
    timeout 16 flock -x 0 <&9
}

has_unrestored_controls() {
    local entry recorded current
    for entry in owned_thermal owned_pause owned_gear owned_current owned_current2 thermal_heartbeat; do
        [ -e "$DATA/$entry" ] || continue
        recorded=$(cat "$DATA/boot_id" 2>/dev/null) || return 0
        current=$(cat /proc/sys/kernel/random/boot_id) || return 0
        [ -z "$recorded" ] || [ -z "$current" ] || [ "$recorded" = "$current" ]
        return $?
    done
    return 1
}

stop_engine() {
    rm -f "$ENABLED" && : > "$DATA/stopping" || return 1
    if [ -e "$BOOT_HOOK" ] || [ -L "$BOOT_HOOK" ]; then
        managed_hook && rm -f "$BOOT_HOOK" || return 1
    fi
    lock_daemon || return 1
    if has_unrestored_controls; then
        ! legacy_installed && read_active_engine &&
            timeout 8 "$BUSYBOX" sh "$ROOT/engine-$active/daemon.sh" cleanup 8>&- 9>&- || return 1
        if has_unrestored_controls; then return 1; fi
    fi
}

launch_engine() {
    "$BUSYBOX" sh "$ROOT/engine-$active/launch.sh" 8>&- 9>&-
}

[ "$#" -eq 3 ] || fail '温控后台参数不正确。'
[ "$(id -u)" = 0 ] || exit 46
[ "$(getprop ro.product.vendor.device)" = pandora ] || [ "$(getprop ro.product.device)" = pandora ] || exit 45
[ -x "$BUSYBOX" ] && { [ -x /data/adb/ksud ] || [ -x /data/adb/ksu/bin/ksud ]; } || exit 45
ACTION=$1
VERSION=$2
PAYLOAD=$3
valid_version "$VERSION" || fail '温控引擎版本无效。'
case "$ACTION" in open|enable|disable) ;; *) fail '未知温控操作。' ;; esac
if [ "$ACTION" = open ] && [ ! -f "$ENABLED" ]; then exit 41; fi

[ ! -L /data/adb/ak_toolbox ] && [ ! -L "$ROOT" ] && [ ! -L "$DATA" ] || fail '温控数据目录无效。'
mkdir -p "$DATA" && chmod 700 /data/adb/ak_toolbox "$ROOT" "$DATA" || fail '无法准备温控数据目录。'
exec 8<> "$ROOT/setup.lock" || fail '无法创建温控配置锁。'
timeout 12 flock -x 0 <&8 || fail '温控后台正在配置，请稍后重试。'

case "$ACTION" in
    open)
        [ -f "$ENABLED" ] && [ ! -e "$DATA/stopping" ] && read_active_engine || exit 41
        if legacy_installed; then exit 43; fi
        if [ "$active" -lt "$VERSION" ]; then exit 47; fi
        launch_engine || fail '无法启动温控后台。'
        ;;
    enable)
        WORK=$(mktemp -d "$ROOT/.setup.XXXXXXXX") || fail '无法准备温控安装目录。'
        BOOT_TEMP=
        trap cleanup_setup EXIT
        trap 'exit 1' HUP INT TERM
        snapshot_legacy || fail '无法备份旧模块的温控设置和充电曲线，请重试。'
        if legacy_installed; then
            [ -f "$ROOT/legacy_snapshot" ] || snapshot_legacy || fail '无法备份旧模块的温控资料。'
            exit 42
        fi
        install_engine || fail '无法安装温控引擎。'

        if [ -f "$ENABLED" ] && [ ! -e "$DATA/stopping" ] && read_active_engine && [ "$active" = "$VERSION" ]; then
            install_boot_hook && launch_engine || fail '无法启动温控后台。'
            exit 0
        fi
        stop_engine || fail '无法停止旧温控后台或确认原厂控制已恢复。'
        if legacy_installed; then
            [ -f "$ROOT/legacy_snapshot" ] || snapshot_legacy || fail '无法备份旧模块的温控资料。'
            exit 42
        fi
        publish "$ACTIVE_ENGINE" "$VERSION" && install_boot_hook && rm -f "$DATA/stopping" &&
            publish "$ENABLED" enabled || fail '无法启用温控后台。'
        exec 9>&-
        active=$VERSION
        if ! launch_engine; then
            stop_engine || fail '启动温控后台失败，且无法确认已完整停止。'
            fail '无法启动温控后台。'
        fi
        ;;
    disable)
        stop_engine || fail '未能确认温控后台已停止或原厂控制已恢复。'
        ;;
esac
