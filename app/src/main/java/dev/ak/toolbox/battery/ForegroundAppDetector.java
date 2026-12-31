package dev.ak.toolbox.battery;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.PowerManager;
import android.os.Process;
import android.text.TextUtils;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ForegroundAppDetector {
    public static final class ForegroundApp {
        public final String packageName;
        public final String appName;
        public final boolean screenOn;

        public ForegroundApp(String packageName, String appName, boolean screenOn) {
            this.packageName = packageName == null ? "" : packageName;
            this.appName = appName == null ? "" : appName;
            this.screenOn = screenOn;
        }

        public String displayText() {
            if (!screenOn) {
                return "息屏待机";
            }
            if (packageName.isEmpty()) {
                return "等待前台进程";
            }
            if (appName.isEmpty() || appName.equals(packageName)) {
                return packageName;
            }
            return appName + " (" + packageName + ")";
        }
    }

    private static final Pattern RESUMED_PKG_PATTERN = Pattern.compile("u\\d+\\s+([a-zA-Z0-9._]+)/");
    private final Context appContext;
    private final ConcurrentHashMap<String, String> labelCache = new ConcurrentHashMap<>();
    private volatile String lastPackage = "";
    private long lastEventQueryEndMs;
    private boolean rootGrantAttempted;
    private boolean rootBootstrapAttempted;

    public ForegroundAppDetector(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public static boolean hasUsageStatsPermission(Context context) {
        AppOpsManager appOps = context.getSystemService(AppOpsManager.class);
        if (appOps == null) {
            return false;
        }
        int mode = appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.getPackageName());
        return mode == AppOpsManager.MODE_ALLOWED;
    }

    public boolean ensureUsagePermissionWithRoot() {
        if (hasUsageStatsPermission(appContext)) {
            return true;
        }
        if (rootGrantAttempted) {
            return false;
        }
        rootGrantAttempted = true;
        String pkg = appContext.getPackageName();
        runRootCommand("appops set " + pkg + " GET_USAGE_STATS allow", 3000);
        return hasUsageStatsPermission(appContext);
    }

    public void resetPermissionAttempt() {
        rootGrantAttempted = false;
        rootBootstrapAttempted = false;
    }

    public ForegroundApp detect() {
        PowerManager pm = appContext.getSystemService(PowerManager.class);
        boolean screenOn = pm == null || pm.isInteractive();
        if (!screenOn) {
            return new ForegroundApp("", "息屏待机", false);
        }

        String detected = null;
        if (hasUsageStatsPermission(appContext) || ensureUsagePermissionWithRoot()) {
            detected = queryUsageEvents();
        }
        if (!TextUtils.isEmpty(detected)) {
            lastPackage = detected;
        } else if (TextUtils.isEmpty(lastPackage) && !rootBootstrapAttempted) {
            rootBootstrapAttempted = true;
            String rootPkg = queryRootTopPackage();
            if (!TextUtils.isEmpty(rootPkg)) {
                lastPackage = rootPkg;
            }
        }
        String pkg = lastPackage;
        return new ForegroundApp(pkg, resolveLabel(pkg), true);
    }

    private String queryUsageEvents() {
        UsageStatsManager usm = appContext.getSystemService(UsageStatsManager.class);
        if (usm == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        long begin = lastEventQueryEndMs > 0
                ? Math.max(now - 60_000L, lastEventQueryEndMs - 2_000L)
                : now - 30 * 60_000L;
        lastEventQueryEndMs = now;
        try {
            UsageEvents events = usm.queryEvents(begin, now);
            if (events == null) {
                return null;
            }
            UsageEvents.Event event = new UsageEvents.Event();
            String latest = null;
            while (events.hasNextEvent()) {
                events.getNextEvent(event);
                int type = event.getEventType();
                if (type == UsageEvents.Event.ACTIVITY_RESUMED) {
                    String pkg = event.getPackageName();
                    if (!TextUtils.isEmpty(pkg) && !"com.android.systemui".equals(pkg)) {
                        latest = pkg;
                    }
                }
            }
            return latest;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private String queryRootTopPackage() {
        String output = runRootCommand(
                "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -n 3",
                3000);
        if (TextUtils.isEmpty(output)) {
            return null;
        }
        Matcher matcher = RESUMED_PKG_PATTERN.matcher(output);
        while (matcher.find()) {
            String pkg = matcher.group(1);
            if (!TextUtils.isEmpty(pkg) && !"com.android.systemui".equals(pkg)) {
                return pkg;
            }
        }
        return null;
    }

    public String resolveLabel(String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return "";
        }
        String cached = labelCache.get(packageName);
        if (cached != null) {
            return cached;
        }
        String label = packageName;
        try {
            PackageManager pm = appContext.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(packageName, 0);
            CharSequence seq = pm.getApplicationLabel(info);
            if (!TextUtils.isEmpty(seq)) {
                label = seq.toString().trim();
            }
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
        }
        labelCache.put(packageName, label);
        return label;
    }

    private static String runRootCommand(String cmd, long timeoutMs) {
        java.lang.Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return "";
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }
}
