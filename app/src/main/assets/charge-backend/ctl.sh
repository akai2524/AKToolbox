#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"

[ "$(id -u)" -eq 0 ] || { echo '需要 KernelSU Root 授权'; exit 1; }
is_pandora || { echo '此充电功能仅适配小米 17 Pro'; exit 1; }
legacy_module_present && { echo '请先移除旧亮屏快充模块并重启'; exit 1; }
backend_enabled || {
    echo '请先在 AK 工具箱中启用充电后端'
    exit 1
}
mkdir -p "$DATA" || exit 1

case "$1" in
    history-list)
        exec sh "$MODDIR/history.sh" list
        ;;
    history-show)
        exec sh "$MODDIR/history.sh" show "$2"
        ;;
    configure)
        shift
        case "$#" in 4|5|6|7) ;; *) echo '充电设置参数不完整'; exit 1 ;; esac
        valid_config "$1" "$2" "$3" "$4" || { echo '请检查温度阈值和电流范围'; exit 1; }
        exec 8<> "$DATA/config.lock" || { echo '无法打开充电设置锁'; exit 1; }
        # Android mksh can close descriptors above 2 when starting an external command.
        timeout 3 flock -x 0 <&8 || { echo '无法锁定充电设置，请重试'; exit 1; }
        case "$#" in
            4|6)
                load_config || charge_limit=0
                set -- "$1" "$2" "$3" "$4" "$charge_limit"
                ;;
            7) set -- "$1" "$2" "$3" "$4" "$7" ;;
        esac
        valid_charge_limit "$5" || { echo '电量上限须为 5% 至 100%，或留空关闭'; exit 1; }
        atomic_write "$DATA/config" "$*" || { echo '无法保存充电设置'; exit 1; }
        ;;
    status)
        config_valid=1
        load_config || config_valid=0
        printf 'threshold1=%s\nthreshold2=%s\nslow_ma=%s\nreduced_ma=%s\nsupports_stock=1\nconfig_valid=%s\n' \
            "$lower" "$upper" "$slow_ma" "$reduced_ma" "$config_valid"
        printf 'supports_charge_limit=1\ncharge_limit=%s\n' "$charge_limit"
        if backend_worker_ready && snapshot=$(cat "$DATA/status" 2>/dev/null); then
            printf '%s\n' "$snapshot"
        else
            printf 'session=\nmode=stock\nselection_source=auto\nmode_sequence=0\nstate=backend_unavailable\ntemp=\nreason=backend_not_running\n'
        fi
        ;;
    mode)
        backend_worker_ready || { echo '温控后台尚未就绪，请返回工具箱首页重新打开温控设置'; exit 1; }
        valid_token "$2" || { echo '充电会话无效'; exit 1; }
        case "$3" in slow|fast|stock) ;; *) echo '充电模式无效'; exit 1 ;; esac
        case "$(sed -n 's/^state=//p' "$DATA/status" 2>/dev/null)" in
            conflict) echo '请先停用其他充电控制模块并重启'; exit 1 ;;
            unsupported)
                [ "$3" = stock ] || { echo '当前系统的充电接口不可用'; exit 1; }
                ;;
        esac
        if [ "$(read_node "$DATA/session")" != "$2" ] || [ "$(usb_state)" != 1 ]; then
            echo '充电器已断开，这次选择已失效'
            exit 1
        fi
        revision=$(read_node /proc/sys/kernel/random/uuid) || exit 1
        backend_worker_ready || { echo '温控后台已停止，档位没有更改'; exit 1; }
        atomic_write "$DATA/mode.$2" "$3 $revision" || { echo '无法切换充电模式'; exit 1; }
        if [ "$(read_node "$DATA/session")" != "$2" ]; then
            rm -f "$DATA/mode.$2"
            echo '充电会话已结束'
            exit 1
        fi
        printf '%s\n' "$revision"
        ;;
    *) exit 1 ;;
esac
