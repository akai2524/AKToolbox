package dev.ak.toolbox.charge;

import android.content.Context;
import android.util.Log;
import dev.ak.toolbox.BuildConfig;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

public final class ChargeBackend {
    private static final String SETUP_ASSET = "charge-setup.sh";
    private static final String ENGINE_ASSETS = "charge-backend";

    public enum Result { READY, SETUP_REQUIRED, MIGRATED, LEGACY_CONFLICT, UNSUPPORTED, ERROR, UPGRADE_REQUIRED }

    private ChargeBackend() {}

    public static Result open(Context context) {
        Result result = run(context, "open", 17);
        return result == Result.UPGRADE_REQUIRED ? enable(context) : result;
    }
    public static Result enable(Context context) { return run(context, "enable", 45); }
    static Result disable(Context context) { return run(context, "disable", 45); }

    private static Result run(Context context, String action, int timeoutSeconds) {
        File staging = null;
        File payload = null;
        Process process = null;
        try {
            staging = Files.createTempDirectory(context.getCacheDir().toPath(), "charge-setup-").toFile();
            File setup = new File(staging, SETUP_ASSET);
            File log = new File(staging, "setup.log");
            payload = new File(staging, "payload");
            copyAsset(context, SETUP_ASSET, setup);
            if ("enable".equals(action)) copyEngine(context, payload);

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
                Log.w("AKToolboxCharge", action + " timed out");
                return Result.ERROR;
            }
            int exit = process.exitValue();
            Result result = switch (exit) {
                case 0 -> Result.READY;
                case 41 -> Result.SETUP_REQUIRED;
                case 42 -> Result.MIGRATED;
                case 43 -> Result.LEGACY_CONFLICT;
                case 45 -> Result.UNSUPPORTED;
                case 47 -> Result.UPGRADE_REQUIRED;
                default -> Result.ERROR;
            };
            if (result == Result.ERROR) {
                try (InputStream diagnostics = Files.newInputStream(log.toPath())) {
                    String detail = new String(diagnostics.readNBytes(1024), java.nio.charset.StandardCharsets.UTF_8);
                    Log.w("AKToolboxCharge", action + " failed (" + exit + "): " + detail.trim());
                }
            }
            return result;
        } catch (IOException | SecurityException error) {
            Log.w("AKToolboxCharge", "Could not run " + action, error);
            return Result.ERROR;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return Result.ERROR;
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            deleteStaging(payload);
            deleteStaging(staging);
        }
    }

    private static void copyEngine(Context context, File destination) throws IOException {
        Files.createDirectory(destination.toPath());
        String[] assets = context.getAssets().list(ENGINE_ASSETS);
        if (assets == null || assets.length == 0) throw new IOException("后台脚本缺失");
        for (String name : assets) {
            if (name.endsWith(".sh")) copyAsset(context, ENGINE_ASSETS + "/" + name, new File(destination, name));
        }
    }

    private static void copyAsset(Context context, String name, File destination) throws IOException {
        try (InputStream input = context.getAssets().open(name)) {
            Files.copy(input, destination.toPath());
        }
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static void deleteStaging(File directory) {
        if (directory == null) return;
        File[] files = directory.listFiles();
        if (files != null) for (File file : files) file.delete();
        directory.delete();
    }
}
