package com.applauncher.dual;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.os.SystemClock;

import com.carlos.common.App;
import com.lody.virtual.client.core.VirtualCore;
import com.lody.virtual.client.ipc.VActivityManager;
import com.lody.virtual.client.ipc.VPackageManager;

import java.util.List;

/**
 * 极速启动内核（FastCore）
 *
 * 思路借鉴「元萝卜 / 伏羲X」这类免 root 虚拟引擎的启动方式：
 *   1) 宿主一打开就在后台预热 VA 引擎（等 va_core 就绪），点启动时不用再等；
 *   2) 目标应用的启动组件（Activity）解析一次就缓存，之后直接按 ComponentName 拉起；
 *   3) 拉起后立刻返回，不再在主线程/启动流程里阻塞 8 秒等进程 + 8 秒观察存活，
 *      存活确认放到后台异步做（失败只记日志，不拖慢启动）。
 *
 * 这样点击到目标界面出现只经过：startActivity → 系统冷启动 guest 进程。
 */
public final class FastCore {

    public static final String PREFS = "launcher_prefs";
    private static final String KEY_SPEC = "fast_spec_";
    private static final String KEY_FAST = "fast_launch";

    private static volatile boolean warmed = false;
    private static volatile boolean engineReady = false;

    private FastCore() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 是否走极速启动（默认开，可在设置里关掉退回旧的严格校验流程） */
    public static boolean fastMode(Context c) {
        try { return prefs(c).getBoolean(KEY_FAST, true); } catch (Throwable t) { return true; }
    }

    public static void setFastMode(Context c, boolean on) {
        prefs(c).edit().putBoolean(KEY_FAST, on).apply();
        App.log("FastCore: fast_launch=" + on);
    }

    /** 宿主启动时调一次：后台把引擎和启动组件都准备好 */
    public static void warmup(final Context ctx) {
        if (warmed) return;
        warmed = true;
        final Context c = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            long t0 = SystemClock.uptimeMillis();
            try {
                String pkg = prefs(c).getString("saved_package", null);
                if (pkg != null && !pkg.isEmpty()) resolveAndCache(c, pkg);
                // 等 va_core 引擎起来（最多 4 秒），之后 startActivity 直接命中
                for (int i = 0; i < 8; i++) {
                    try { if (VirtualCore.get().isEngineLaunched()) { engineReady = true; break; } }
                    catch (Throwable ignored) { }
                    try { Thread.sleep(500); } catch (InterruptedException ignored) { }
                }
            } catch (Throwable e) {
                App.log("FastCore 预热失败", e);
            }
            App.log("FastCore 预热完成 用时=" + (SystemClock.uptimeMillis() - t0)
                    + "ms 引擎就绪=" + engineReady + " 目标组件=" + cachedComponent(c,
                    prefs(c).getString("saved_package", "")));
        }, "fastcore-warm");
        t.setDaemon(true);
        t.start();
    }

    public static boolean engineReady() { return engineReady; }

    /** 解析目标包的启动 Activity，成功则写缓存并返回 "pkg/activity" */
    public static String resolveAndCache(Context ctx, String pkg) {
        try {
            VPackageManager pm = VPackageManager.get();
            Intent resolve = new Intent(Intent.ACTION_MAIN);
            resolve.addCategory(Intent.CATEGORY_INFO);
            resolve.setPackage(pkg);
            List<ResolveInfo> ris = pm.queryIntentActivities(resolve, resolve.resolveType(ctx), 0, 0);
            if (ris == null || ris.isEmpty()) {
                resolve = new Intent(Intent.ACTION_MAIN);
                resolve.addCategory(Intent.CATEGORY_LAUNCHER);
                resolve.setPackage(pkg);
                ris = pm.queryIntentActivities(resolve, resolve.resolveType(ctx), 0, 0);
            }
            if (ris == null || ris.isEmpty()) return null;
            ActivityInfo ai = ris.get(0).activityInfo;
            String comp = ai.packageName + "/" + ai.name;
            prefs(ctx).edit().putString(KEY_SPEC + pkg, comp).apply();
            App.log("FastCore: 缓存启动组件 " + pkg + " -> " + comp);
            return comp;
        } catch (Throwable t) {
            App.log("FastCore: 解析启动组件失败 " + pkg, t);
            return null;
        }
    }

    public static String cachedComponent(Context ctx, String pkg) {
        if (pkg == null) return null;
        try { return prefs(ctx).getString(KEY_SPEC + pkg, null); } catch (Throwable t) { return null; }
    }

    /**
     * 直接拉起目标应用（guest user0）。返回 VActivityManager 的 ret（0=成功）。
     * 组件优先用缓存，缓存没有才解析；整段只做一次调用，不再做任何等待/观察。
     */
    public static int start(Context ctx, String pkg) {
        long t0 = SystemClock.uptimeMillis();
        String comp = cachedComponent(ctx, pkg);
        if (comp == null || comp.isEmpty()) comp = resolveAndCache(ctx, pkg);
        if (comp == null || comp.isEmpty()) {
            App.log("FastCore: 没有可用的启动组件 pkg=" + pkg);
            return -1;
        }
        ComponentName cn = ComponentName.unflattenFromString(comp);
        if (cn == null) {
            App.log("FastCore: 组件格式不对 " + comp);
            return -1;
        }
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_LAUNCHER);
        i.setComponent(cn);
        i.setFlags(0x10000000);
        int r;
        try {
            r = VActivityManager.get().startActivity(i, 0);
        } catch (Throwable t) {
            App.log("FastCore: startActivity 异常 " + pkg, t);
            return -1;
        }
        long ms = SystemClock.uptimeMillis() - t0;
        App.log("FastCore: 拉起 " + pkg + " comp=" + comp + " ret=" + r + " 内核耗时=" + ms + "ms");
        return r;
    }
}
