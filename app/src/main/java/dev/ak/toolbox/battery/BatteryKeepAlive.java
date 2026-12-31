package dev.ak.toolbox.battery;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Configures HyperOS battery optimization & background permissions via Root
 * when battery monitoring is enabled, and restores original values when disabled.
 */
public final class BatteryKeepAlive {
    private static final String TAG = "AKBatteryKeepAlive";
    private static final String PREFS = "ak_battery_keepalive_prefs";
    private static final String POWERKEEPER_URI = "content://com.miui.powerkeeper.configure/userTable";
    private static final String PKG = "dev.ak.toolbox";
    private static final String WHERE = "userId=0 AND pkgName='" + PKG + "'";

    private BatteryKeepAlive() {}

    public static void apply(Context context, boolean enable) {
        Context app = context.getApplicationContext();
        if (!PKG.equals(app.getPackageName()) || Process.myUid() / 100000 != 0) {
            return;
        }
        SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (enable) {
            enableKeepAlive(prefs);
        } else {
            restoreKeepAlive(prefs);
        }
    }

    private static void enableKeepAlive(SharedPreferences prefs) {
        // 1. Android Doze whitelist & AppOps
        try {
            String wl = runRoot("dumpsys deviceidle whitelist");
            if (wl != null && !wl.contains("," + PKG + ",")) {
                prefs.edit().putBoolean("added_doze", true).apply();
            }
            runRoot("dumpsys deviceidle whitelist +" + PKG);
        } catch (Exception ignored) {
        }

        for (String op : new String[]{"10008", "RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND", "GET_USAGE_STATS"}) {
            try {
                String current = readAppOp(op);
                if (current != null && !"allow".equals(current)) {
                    if (!prefs.contains("orig_op_" + op)) {
                        prefs.edit().putString("orig_op_" + op, current).apply();
                    }
                    runRoot("cmd appops set --user 0 " + PKG + " " + op + " allow");
                }
            } catch (Exception ignored) {
            }
        }

        // 2. HyperOS PowerKeeper bgControl = noRestrict
        try {
            String currentBg = readPowerKeeperBgControl();
            if (currentBg != null && !"noRestrict".equals(currentBg)) {
                if (!prefs.contains("orig_bgControl")) {
                    prefs.edit().putString("orig_bgControl", currentBg).apply();
                }
                runRoot("content update --uri " + POWERKEEPER_URI
                        + " --bind bgControl:s:noRestrict --where \"" + WHERE + "\"");
            }
        } catch (Exception error) {
            Log.w(TAG, "Unable to update HyperOS powerkeeper policy", error);
        }
    }

    private static void restoreKeepAlive(SharedPreferences prefs) {
        if (prefs.getBoolean("added_doze", false)) {
            try {
                runRoot("dumpsys deviceidle whitelist -" + PKG);
                prefs.edit().remove("added_doze").apply();
            } catch (Exception ignored) {
            }
        }

        for (String op : new String[]{"10008", "RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND"}) {
            String orig = prefs.getString("orig_op_" + op, null);
            if (orig == null) continue;
            try {
                String current = readAppOp(op);
                if ("allow".equals(current)) {
                    runRoot("cmd appops set --user 0 " + PKG + " " + op + " " + orig);
                }
                prefs.edit().remove("orig_op_" + op).apply();
            } catch (Exception ignored) {
            }
        }

        String origBg = prefs.getString("orig_bgControl", null);
        if (origBg != null && origBg.matches("[A-Za-z][A-Za-z0-9_]*")) {
            try {
                String current = readPowerKeeperBgControl();
                if ("noRestrict".equals(current)) {
                    runRoot("content update --uri " + POWERKEEPER_URI
                            + " --bind bgControl:s:" + origBg + " --where \"" + WHERE + "\"");
                }
                prefs.edit().remove("orig_bgControl").apply();
            } catch (Exception ignored) {
            }
        }
    }

    private static String readAppOp(String op) {
        String out = runRoot("cmd appops get --user 0 " + PKG + " " + op);
        if (out == null) return null;
        if (out.contains("No operations")) return "default";
        String name = "10008".equals(op) ? "(?:MIUIOP\\(10008\\)|10008)" : Pattern.quote(op);
        Matcher m = Pattern.compile("(?m)^\\s*" + name + "\\s*:\\s*(allow|ignore|deny|errored|default|foreground)\\b").matcher(out);
        if (!m.find()) return null;
        return "errored".equals(m.group(1)) ? "deny" : m.group(1);
    }

    private static String readPowerKeeperBgControl() {
        String out = runRoot("content query --uri " + POWERKEEPER_URI
                + " --projection bgControl --where \"" + WHERE + "\"");
        if (out == null) return null;
        Matcher m = Pattern.compile("(?m)^Row: \\d+\\s+bgControl=([A-Za-z][A-Za-z0-9_]*)\\s*$").matcher(out);
        if (!m.find()) return null;
        String val = m.group(1);
        return "null".equalsIgnoreCase(val) ? null : val;
    }

    private static String runRoot(String command) {
        java.lang.Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", command).redirectErrorStream(true).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            java.lang.Process ref = process;
            Thread reader = new Thread(() -> {
                try (InputStream in = ref.getInputStream()) {
                    byte[] buf = new byte[1024];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (out.size() < 32768) out.write(buf, 0, n);
                    }
                } catch (Exception ignored) {
                }
            }, "AK-keepalive");
            reader.start();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            reader.join(500);
            if (process.exitValue() != 0) return null;
            return out.toString(StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return null;
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }
}
