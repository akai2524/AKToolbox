/* Screenshot feature gates and capture coordination adapted from HyperCeiler.
 * Copyright (C) 2023-2026 HyperCeiler Contributions
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package dev.ak.toolbox.hook;

import android.app.BroadcastOptions;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.MediaStore;
import dev.ak.toolbox.Options;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class ScreenshotHooks {
    public static final String CAPTURE = "dev.ak.toolbox.CAPTURE_STATE";
    private static volatile Context appContext;
    private static boolean clipboardPublishInstalled;
    private ScreenshotHooks() {}

    public static void install(XC_LoadPackage.LoadPackageParam param) {
        install(param.classLoader, param.appInfo != null ? param.appInfo.sourceDir : null);
    }

    public static void install(ClassLoader loader) {
        install(loader, null);
    }

    public static void install(ClassLoader loader, String apkPath) {
        try {
            Class<?> utilClass = XposedHelpers.findClassIfExists("com.miui.screenshot.util.Util", loader);
            Method hookMethod = null;
            if (utilClass != null) {
                String targetMethod = findClipboardMethod(apkPath);
                if (targetMethod != null) {
                    try {
                        hookMethod = utilClass.getDeclaredMethod(targetMethod, Context.class);
                    } catch (NoSuchMethodException ignored) {}
                }
                if (hookMethod == null) {
                    // Fallback to known releases: 'p' (1.6.3.47+), 'o' (1.6.3.42 - 1.6.3.44)
                    for (String candidate : new String[]{"p", "o"}) {
                        try {
                            hookMethod = utilClass.getDeclaredMethod(candidate, Context.class);
                            if (hookMethod != null) break;
                        } catch (NoSuchMethodException ignored) {}
                    }
                }
            }

            if (hookMethod != null) {
                final Method target = hookMethod;
                XposedBridge.hookMethod(target, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        Context context = (Context) p.args[0];
                        if (context != null) appContext = context.getApplicationContext();
                        if (Options.enabled(context, Options.COPY)) p.setResult(false);
                    }
                });
                HookSupport.log("截屏复制 Hook 已加载: " + hookMethod.getName());
            } else {
                HookSupport.error("截屏复制 Hook", new NoSuchMethodError("未找到截屏剪贴板控制方法"));
            }
        } catch (Throwable error) {
            HookSupport.error("截屏复制 Hook", error);
        }

        installClipboardPublishHook();

        try {
            XposedHelpers.findAndHookMethod("com.miui.screenshot.core.util.DisplayCapture", loader,
                "captureDisplay", Context.class, int.class, Rect.class, String[].class, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        Context context = (Context) p.args[0];
                        if (!Options.enabled(context, Options.HIDE_STATUS)) return;
                        try {
                            signal(context, false, (int) p.args[1]);
                            p.setObjectExtra("ak.hidden", true);
                            // Let SystemUI apply the surface transaction before capture begins.
                            SystemClock.sleep(80);
                        } catch (Throwable error) { HookSupport.error("截屏隐藏开始", error); }
                    }
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (!Boolean.TRUE.equals(p.getObjectExtra("ak.hidden"))) return;
                        try { signal((Context) p.args[0], true, (int) p.args[1]); }
                        catch (Throwable error) { HookSupport.error("截屏隐藏恢复", error); }
                    }
                });
            HookSupport.log("截屏隐藏 Hook 已加载");
        } catch (Throwable error) { HookSupport.error("截屏隐藏 Hook", error); }
    }

    private static String findClipboardMethod(String apkPath) {
        if (apkPath == null) return null;
        try (ZipFile zip = new ZipFile(apkPath)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.startsWith("classes") && name.endsWith(".dex")) {
                    try (InputStream is = zip.getInputStream(entry)) {
                        byte[] bytes = is.readAllBytes();
                        String m = findInDex(bytes);
                        if (m != null) return m;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String findInDex(byte[] dex) {
        if (dex == null || dex.length < 112) return null;
        ByteBuffer buf = ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN);
        if (buf.getInt(0) != 0x0a786564) return null; // "dex\n"

        int stringIdsSize = buf.getInt(56);
        int stringIdsOff = buf.getInt(60);
        int typeIdsSize = buf.getInt(64);
        int typeIdsOff = buf.getInt(68);
        int methodIdsOff = buf.getInt(92);
        int classDefsSize = buf.getInt(96);
        int classDefsOff = buf.getInt(100);

        String targetStr = "mi_screen_shots_write_clipboard_enable";
        int targetStrIdx = -1;
        for (int i = 0; i < stringIdsSize; i++) {
            if (targetStr.equals(readString(dex, buf, stringIdsOff, i))) {
                targetStrIdx = i;
                break;
            }
        }
        if (targetStrIdx == -1) return null;

        String targetClass = "Lcom/miui/screenshot/util/Util;";
        int targetClassIdx = -1;
        for (int i = 0; i < typeIdsSize; i++) {
            int descIdx = buf.getInt(typeIdsOff + i * 4);
            if (targetClass.equals(readString(dex, buf, stringIdsOff, descIdx))) {
                targetClassIdx = i;
                break;
            }
        }
        if (targetClassIdx == -1) return null;

        for (int i = 0; i < classDefsSize; i++) {
            int off = classDefsOff + i * 32;
            int classIdx = buf.getInt(off);
            if (classIdx != targetClassIdx) continue;
            int classDataOff = buf.getInt(off + 24);
            if (classDataOff == 0) continue;

            int[] cursor = new int[]{classDataOff};
            int staticFieldsSize = readUleb128(dex, cursor);
            int instanceFieldsSize = readUleb128(dex, cursor);
            int directMethodsSize = readUleb128(dex, cursor);

            for (int f = 0; f < staticFieldsSize + instanceFieldsSize; f++) {
                readUleb128(dex, cursor);
                readUleb128(dex, cursor);
            }

            int lastMethodIdx = 0;
            for (int m = 0; m < directMethodsSize; m++) {
                int methodIdxDiff = readUleb128(dex, cursor);
                lastMethodIdx += methodIdxDiff;
                readUleb128(dex, cursor); // accessFlags
                int codeOff = readUleb128(dex, cursor);

                if (codeOff > 0) {
                    int insnsSize = buf.getInt(codeOff + 12);
                    int insnsStart = codeOff + 16;
                    int insnsEnd = insnsStart + insnsSize * 2;
                    for (int k = insnsStart; k <= insnsEnd - 4; k += 2) {
                        int opcode = dex[k] & 0xff;
                        if (opcode == 0x1a) { // const-string
                            int strIdx = buf.getShort(k + 2) & 0xffff;
                            if (strIdx == targetStrIdx) {
                                int mNameIdx = buf.getInt(methodIdsOff + lastMethodIdx * 8 + 4);
                                return readString(dex, buf, stringIdsOff, mNameIdx);
                            }
                        } else if (opcode == 0x1b) { // const-string/jumbo
                            int strIdx = buf.getInt(k + 2);
                            if (strIdx == targetStrIdx) {
                                int mNameIdx = buf.getInt(methodIdsOff + lastMethodIdx * 8 + 4);
                                return readString(dex, buf, stringIdsOff, mNameIdx);
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    private static int readUleb128(byte[] dex, int[] cursor) {
        int result = 0;
        int shift = 0;
        while (true) {
            byte b = dex[cursor[0]++];
            result |= (b & 0x7f) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
        }
        return result;
    }

    private static String readString(byte[] dex, ByteBuffer buf, int stringIdsOff, int idx) {
        int strOff = buf.getInt(stringIdsOff + idx * 4);
        int[] cursor = new int[]{strOff};
        readUleb128(dex, cursor); // skip length
        int start = cursor[0];
        int end = start;
        while (end < dex.length && dex[end] != 0) {
            end++;
        }
        return new String(dex, start, end - start, StandardCharsets.UTF_8);
    }

    private static void signal(Context context, boolean finished, int display) {
        Intent intent = new Intent(CAPTURE).setPackage("com.android.systemui")
            .putExtra("finished", finished).putExtra("display", display)
            .putExtra("sentAt", SystemClock.uptimeMillis()).addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        context.sendBroadcast(intent, null, BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
    }

    private static synchronized void installClipboardPublishHook() {
        if (clipboardPublishInstalled) return;
        try {
            XposedHelpers.findAndHookMethod(ClipboardManager.class, "setPrimaryClip", ClipData.class,
                new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        if (!(p.args[0] instanceof ClipData clip) || clip.getItemCount() == 0) return;
                        Uri uri = clip.getItemAt(0).getUri();
                        if (!isScreenshotMediaUri(uri)) return;
                        Context context = resolveClipboardContext(p.thisObject);
                        if (context == null || !Options.enabled(context, Options.COPY)) return;
                        publishPendingMedia(context, uri);
                    }
                });
            clipboardPublishInstalled = true;
            HookSupport.log("截屏剪贴板发布 Hook 已加载");
        } catch (Throwable error) {
            HookSupport.error("截屏剪贴板发布 Hook", error);
        }
    }

    private static Context resolveClipboardContext(Object clipboardManager) {
        if (clipboardManager != null) {
            try {
                Object field = XposedHelpers.getObjectField(clipboardManager, "mContext");
                if (field instanceof Context ctx) return ctx;
            } catch (Throwable ignored) {}
        }
        return appContext;
    }

    private static boolean isScreenshotMediaUri(Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme())) return false;
        String authority = uri.getAuthority();
        if (authority == null || (!"media".equals(authority) && !authority.endsWith("@media"))) return false;
        String path = uri.getPath();
        return path != null && path.contains("/images/media/");
    }

    private static void publishPendingMedia(Context context, Uri uri) {
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            values.putNull(MediaStore.MediaColumns.DATE_EXPIRES);
            int rows = context.getContentResolver().update(uri, values, null);
            HookSupport.log("截屏剪贴板已提前发布媒体条目: " + uri + " (rows=" + rows + ")");
        } catch (Throwable error) {
            HookSupport.error("截屏剪贴板发布媒体条目", error);
        }
    }
}
