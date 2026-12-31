package dev.ak.toolbox.battery;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

import dev.ak.toolbox.BuildConfig;

public final class BatteryBackend {
    private static final String TAG = "AKBatteryBackend";
    private static final String SETUP_ASSET = "battery-setup.sh";
    private static final String ENGINE_ASSETS = "battery-backend";
    private static final String CTL_PATH = "/data/adb/ak_toolbox/battery/engine-";

    public enum Result { READY, DISABLED, UNSUPPORTED, ERROR, UPGRADE_REQUIRED }

    public static final class Snapshot {
        public final boolean fromDaemon;
        public final List<BatteryStatsStore.Cycle> cycles;
        public final BatteryStatsStore.Cycle selectedCycle;
        public final List<BatteryStatsStore.Sample> samples;
        public final List<BatteryStatsStore.AppStat> apps;

        public Snapshot(boolean fromDaemon,
                        List<BatteryStatsStore.Cycle> cycles,
                        BatteryStatsStore.Cycle selectedCycle,
                        List<BatteryStatsStore.Sample> samples,
                        List<BatteryStatsStore.AppStat> apps) {
            this.fromDaemon = fromDaemon;
            this.cycles = cycles;
            this.selectedCycle = selectedCycle;
            this.samples = samples;
            this.apps = apps;
        }
    }

    private BatteryBackend() {}

    public static Result ensureReady(Context context) {
        Result status = runSetup(context, "status", 15);
        if (status == Result.UPGRADE_REQUIRED || status == Result.DISABLED) {
            return enable(context);
        }
        return status;
    }

    public static Result enable(Context context) {
        return runSetup(context, "enable", 30);
    }

    public static Result disable(Context context) {
        return runSetup(context, "disable", 25);
    }

    public static boolean isDaemonRunning() {
        String out = runCtl("status", 5);
        return out != null && out.contains("running=1");
    }

    public static boolean resetCurrentCycle() {
        return runCtl("reset", 8) != null;
    }

    public static Snapshot loadSnapshot(Context context, long wantedCycleId) {
        String arg = wantedCycleId > 0 ? "snapshot " + wantedCycleId : "snapshot";
        String out = runCtl(arg, 10);
        if (out == null || !out.contains("---CYCLES---")) {
            return null;
        }
        ForegroundAppDetector resolver = new ForegroundAppDetector(context);
        List<BatteryStatsStore.Cycle> cycles = new ArrayList<>();
        List<BatteryStatsStore.Sample> samples = new ArrayList<>();
        List<BatteryStatsStore.AppStat> apps = new ArrayList<>();
        long targetId = -1;
        int section = 0; // 1=cycles, 2=samples, 3=apps

        for (String line : out.split("\\r?\\n")) {
            if ("---CYCLES---".equals(line)) {
                section = 1;
                continue;
            }
            if (line.startsWith("---TARGET=") && line.endsWith("---")) {
                String val = line.substring("---TARGET=".length(), line.length() - 3).trim();
                try {
                    if (!val.isEmpty()) targetId = Long.parseLong(val);
                } catch (NumberFormatException ignored) {
                }
                continue;
            }
            if ("---SAMPLES---".equals(line)) {
                section = 2;
                continue;
            }
            if ("---APPS---".equals(line)) {
                section = 3;
                continue;
            }
            if (line.isEmpty()) {
                continue;
            }
            if (section == 1) {
                BatteryStatsStore.Cycle cycle = parseCycle(line);
                if (cycle != null) cycles.add(cycle);
            } else if (section == 2) {
                BatteryStatsStore.Sample sample = parseSample(line);
                if (sample != null) samples.add(sample);
            } else if (section == 3) {
                BatteryStatsStore.AppStat stat = parseAppStat(line, resolver);
                if (stat != null) apps.add(stat);
            }
        }

        apps.sort(Comparator.comparingDouble((BatteryStatsStore.AppStat a) -> a.mahUsed).reversed()
                .thenComparingLong(a -> -a.foregroundMs));

        BatteryStatsStore.Cycle selected = null;
        for (BatteryStatsStore.Cycle c : cycles) {
            if (c.id == targetId) {
                selected = c;
                break;
            }
        }
        if (selected == null && !cycles.isEmpty()) {
            selected = cycles.get(0);
        }
        return new Snapshot(true, cycles, selected, samples, apps);
    }

    private static BatteryStatsStore.Cycle parseCycle(String line) {
        String[] p = line.trim().split("\\s+");
        if (p.length < 15) return null;
        try {
            long id = Long.parseLong(p[0]);
            long startedMs = Long.parseLong(p[1]);
            long endedMs = Long.parseLong(p[2]);
            int startLvl = Integer.parseInt(p[3]);
            int endLvl = Integer.parseInt(p[4]);
            long onMs = Long.parseLong(p[5]);
            long offMs = Long.parseLong(p[6]);
            double onMah = Long.parseLong(p[7]) / 1000.0;
            double offMah = Long.parseLong(p[8]) / 1000.0;
            double onMwh = Long.parseLong(p[9]) / 1000.0;
            double offMwh = Long.parseLong(p[10]) / 1000.0;
            double onDrop = Long.parseLong(p[11]) / 100.0;
            double offDrop = Long.parseLong(p[12]) / 100.0;
            int maxTemp = Integer.parseInt(p[13]);
            boolean active = "1".equals(p[14]);
            return new BatteryStatsStore.Cycle(id, startedMs, endedMs, startLvl, endLvl,
                    onMs, offMs, onMah, offMah, onMwh, offMwh, onDrop, offDrop, maxTemp, active);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static BatteryStatsStore.Sample parseSample(String line) {
        String[] p = line.split("\t", -1);
        if (p.length < 8) return null;
        try {
            return new BatteryStatsStore.Sample(
                    Long.parseLong(p[0]),
                    Integer.parseInt(p[1]),
                    Integer.parseInt(p[2]),
                    Integer.parseInt(p[3]),
                    Integer.parseInt(p[4]),
                    "1".equals(p[5]),
                    "1".equals(p[6]),
                    p[7]);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static BatteryStatsStore.AppStat parseAppStat(String line, ForegroundAppDetector resolver) {
        String[] p = line.split("\t", -1);
        if (p.length < 6) return null;
        String pkg = p[0];
        if (TextUtils.isEmpty(pkg)) return null;
        try {
            long fgMs = Long.parseLong(p[1]);
            double mah = Long.parseLong(p[2]) / 1000.0;
            double mwh = Long.parseLong(p[3]) / 1000.0;
            double tempWsum = Double.parseDouble(p[4]);
            int maxTemp = Integer.parseInt(p[5]);
            double avgTemp = fgMs > 0 ? tempWsum / fgMs : 0.0;
            String label = resolver.resolveLabel(pkg);
            return new BatteryStatsStore.AppStat(pkg, label, fgMs, mah, mwh, avgTemp, maxTemp);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String runCtl(String args, int timeoutSeconds) {
        String cmd = "busybox=/data/adb/ksu/bin/busybox; "
                + "ver=$(cat /data/adb/ak_toolbox/battery/active_engine 2>/dev/null); "
                + "[ -n \"$ver\" ] && [ -r \"" + CTL_PATH + "$ver/ctl.sh\" ] || exit 1; "
                + "if [ -x \"$busybox\" ]; then export ASH_STANDALONE=1; exec \"$busybox\" sh \""
                + CTL_PATH + "$ver/ctl.sh\" " + args + "; else exit 1; fi";
        java.lang.Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(false).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            java.lang.Process pRef = process;
            Thread reader = new Thread(() -> {
                try (InputStream in = pRef.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (out.size() < 2_000_000) out.write(buf, 0, n);
                    }
                } catch (IOException ignored) {
                }
            }, "AK-batt-ctl");
            reader.start();
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            reader.join(1000);
            if (process.exitValue() != 0) {
                return null;
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (Exception error) {
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static Result runSetup(Context context, String action, int timeoutSeconds) {
        File staging = null;
        File payload = null;
        java.lang.Process process = null;
        try {
            staging = Files.createTempDirectory(context.getCacheDir().toPath(), "battery-setup-").toFile();
            File setup = new File(staging, SETUP_ASSET);
            File log = new File(staging, "setup.log");
            payload = new File(staging, "payload");
            copyAsset(context, SETUP_ASSET, setup);
            if ("enable".equals(action)) {
                copyEngine(context, payload);
            }
            String arguments = shellQuote(setup.getAbsolutePath()) + " " + action + " "
                    + BuildConfig.VERSION_CODE + " " + shellQuote(payload.getAbsolutePath());
            String command = "busybox=/data/adb/ksu/bin/busybox; if [ -x \"$busybox\" ]; then "
                    + "export ASH_STANDALONE=1; exec \"$busybox\" sh " + arguments
                    + "; else exec /system/bin/sh " + arguments + "; fi";
            process = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .redirectOutput(log)
                    .start();
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                Log.w(TAG, action + " timed out");
                return Result.ERROR;
            }
            int exit = process.exitValue();
            Result res = switch (exit) {
                case 0 -> Result.READY;
                case 41 -> Result.DISABLED;
                case 45 -> Result.UNSUPPORTED;
                case 47 -> Result.UPGRADE_REQUIRED;
                default -> Result.ERROR;
            };
            if (res == Result.ERROR) {
                try (InputStream in = Files.newInputStream(log.toPath())) {
                    String detail = new String(in.readNBytes(1024), StandardCharsets.UTF_8);
                    Log.w(TAG, action + " failed (" + exit + "): " + detail.trim());
                }
            }
            return res;
        } catch (Exception error) {
            Log.w(TAG, "Setup error for " + action, error);
            return Result.ERROR;
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            deleteDir(payload);
            deleteDir(staging);
        }
    }

    private static void copyEngine(Context context, File dest) throws IOException {
        Files.createDirectory(dest.toPath());
        String[] assets = context.getAssets().list(ENGINE_ASSETS);
        if (assets == null || assets.length == 0) {
            throw new IOException("battery-backend assets missing");
        }
        for (String name : assets) {
            if (name.endsWith(".sh")) {
                copyAsset(context, ENGINE_ASSETS + "/" + name, new File(dest, name));
            }
        }
    }

    private static void copyAsset(Context context, String name, File dest) throws IOException {
        try (InputStream in = context.getAssets().open(name)) {
            Files.copy(in, dest.toPath());
        }
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static void deleteDir(File dir) {
        if (dir == null) return;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) f.delete();
        }
        dir.delete();
    }
}
