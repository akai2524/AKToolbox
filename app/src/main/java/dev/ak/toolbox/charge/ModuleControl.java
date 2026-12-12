package dev.ak.toolbox.charge;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

final class ModuleControl {
    private static final String RESOLVE_ENGINE = """
        base=/data/adb/ak_toolbox/charge
        [ -f "$base/enabled" ] && [ ! -e "$base/data/stopping" ] || exit 42
        version=$(cat "$base/active_engine") || exit 42
        case "$version" in ''|*[!0-9]*) exit 42;; esac
        script="$base/engine-$version/ctl.sh"
        [ -f "$script" ] || exit 42
        """;
    private static final String EMPTY_FAILURE = "温控后台未执行命令。请检查 KernelSU 的 Root 授权和后台状态。";
    private static final int CAPTURE_LIMIT = 8 * 1024;
    private static final int HISTORY_CAPTURE_LIMIT = 2 * 1024 * 1024;
    private static final Pattern SESSION = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern MODE_REVISION = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    static final int MIN_THRESHOLD1 = 30;
    static final int MAX_THRESHOLD1 = 50;
    static final int MIN_THRESHOLD2 = 35;
    static final int MAX_THRESHOLD2 = 50;
    static final int MIN_SLOW = 500;
    static final int MAX_SLOW = 1800;
    static final int MIN_REDUCED = 500;
    static final int MAX_REDUCED = 3000;
    static final int MIN_CHARGE_LIMIT = 5;
    static final int MAX_CHARGE_LIMIT = 100;

    private ModuleControl() {}

    static boolean validSession(String value) {
        return value != null && SESSION.matcher(value).matches();
    }

    static String modeRevision(Result result) {
        return MODE_REVISION.matcher(result.text).matches() ? result.text : "";
    }

    static boolean isModeConfirmed(Map<String, String> values, String session,
                                   ChargeMode mode, String revision) {
        if (!validSession(session) || mode == null || !session.equals(values.get("session"))
                || !mode.key.equals(values.get("mode"))) {
            return false;
        }
        if ("auto".equals(values.get("selection_source"))) {
            return false;
        }
        String accepted = values.get("sequenced_mode");
        if (accepted != null && (!accepted.equals(mode.key + "/manual")
                || "unsupported".equals(values.get("state")))) {
            return false;
        }
        // Older modules accept slow and fast without reporting a request revision.
        if (revision == null || revision.isEmpty()) {
            return mode != ChargeMode.STOCK;
        }
        if (!revision.equals(values.get("mode_revision"))) {
            return false;
        }
        return mode != ChargeMode.STOCK
                || ("stock".equals(values.get("state")) && "user_stock".equals(values.get("reason")))
                || isChargeLimitPaused(values);
    }

    static boolean isChargeLimitPaused(Map<String, String> values) {
        return "paused".equals(values.get("state")) && "charge_limit".equals(values.get("reason"));
    }

    static Result status(Context context) {
        return run(context, "status", 18_000);
    }

    static Result liveStatus(Context context) {
        return run(context, "status", 4_000);
    }

    static Result confirmationStatus(Context context, long timeoutMillis) {
        return run(context, "status", timeoutMillis);
    }

    static Result historyList(Context context) {
        return run(context, "history-list", 8_000, CAPTURE_LIMIT);
    }

    static Result historySamples(Context context, String session) {
        if (!validSession(session)) {
            return new Result(false, "充电记录无效。");
        }
        return run(context, "history-show " + session, 8_000, HISTORY_CAPTURE_LIMIT);
    }

    static boolean validThresholdOrder(int threshold1, int threshold2) {
        return threshold2 == threshold1 || threshold2 - threshold1 >= 2;
    }

    static Result configure(Context context, int threshold1, int threshold2, int slow, int reduced,
                            Integer chargeLimit) {
        if (threshold1 < MIN_THRESHOLD1 || threshold1 > MAX_THRESHOLD1
                || threshold2 < MIN_THRESHOLD2 || threshold2 > MAX_THRESHOLD2
                || !validThresholdOrder(threshold1, threshold2) || slow < MIN_SLOW || slow > MAX_SLOW
                || reduced < MIN_REDUCED || reduced > MAX_REDUCED) {
            return new Result(false, "温度或电流超出允许范围。");
        }
        String command = "configure " + threshold1 + " " + threshold2 + " " + slow + " " + reduced;
        if (chargeLimit != null) {
            if (chargeLimit != 0 && (chargeLimit < MIN_CHARGE_LIMIT || chargeLimit > MAX_CHARGE_LIMIT)) {
                return new Result(false, "电量上限超出允许范围。");
            }
            command += " " + chargeLimit;
        }
        return run(context, command, 8_000);
    }

    static Result selectMode(Context context, String session, ChargeMode mode) {
        if (!validSession(session)) {
            return new Result(false, "这次充电已结束。");
        }
        if (mode == null) {
            return new Result(false, "充电模式无效。");
        }
        return run(context, "mode " + session + " " + mode.key, 6_000);
    }

    private static Result run(Context context, String arguments, long timeoutMillis) {
        return run(context, arguments, timeoutMillis, CAPTURE_LIMIT);
    }

    private static Result run(Context context, String arguments, long timeoutMillis, int captureLimit) {
        Process process = null;
        File capture = null;
        try {
            Context storage = context.createDeviceProtectedStorageContext();
            capture = File.createTempFile("charge-", ".tmp", storage.getCacheDir());
            String command = RESOLVE_ENGINE + "exec /system/bin/sh \"$script\" " + arguments;
            process = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .redirectOutput(capture)
                    .start();
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                return new Result(false, "温控后台没有及时响应。请检查 KernelSU 的 Root 授权。");
            }
            int exit = process.exitValue();
            if (exit == 42) {
                return new Result(false, "请返回 AK工具箱首页，重新打开温控设置并启用后台。");
            }
            if (captureLimit == HISTORY_CAPTURE_LIMIT && capture.length() > captureLimit) {
                return new Result(false, "这次充电记录过长，无法读取。");
            }
            String output = readCapture(capture, captureLimit);
            if (exit != 0 && output.isEmpty()) {
                return new Result(false, EMPTY_FAILURE);
            }
            return new Result(exit == 0, output);
        } catch (IOException error) {
            return new Result(false, "无法调用温控后台。请确认 KernelSU 已授予 AK工具箱 Root 权限。");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new Result(false, "命令已中断。");
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            if (capture != null) {
                capture.delete();
            }
        }
    }

    private static String readCapture(File capture, int captureLimit) throws IOException {
        try (FileInputStream input = new FileInputStream(capture);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            while (output.size() < captureLimit) {
                int count = input.read(buffer, 0, Math.min(buffer.length, captureLimit - output.size()));
                if (count < 0) {
                    break;
                }
                output.write(buffer, 0, count);
            }
            return new String(output.toByteArray(), StandardCharsets.UTF_8).trim();
        }
    }

    static final class Result {
        final boolean success;
        final String text;

        Result(boolean success, String text) {
            this.success = success;
            this.text = text;
        }

        Map<String, String> values() {
            Map<String, String> values = new HashMap<>();
            for (String line : text.split("\\r?\\n")) {
                int equals = line.indexOf('=');
                if (equals > 0) {
                    values.put(line.substring(0, equals), line.substring(equals + 1));
                }
            }
            return values;
        }
    }
}
