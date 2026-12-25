package com.applauncher.dual;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ResolveInfo;
import android.os.SystemClock;

import com.carlos.common.App;
import com.lody.virtual.client.core.VirtualCore;
import com.lody.virtual.client.ipc.VActivityManager;
import com.lody.virtual.client.ipc.VPackageManager;
import com.lody.virtual.remote.ClientConfig;

import java.util.List;

/**
 * 极速启动内核（FastCore v3）—— 按元萝卜（Meta Wolf 1.0.12）的思路重写启动链路：
 *
 * 元萝卜快的原因（拆包结论）：
 *   1) 槽位是 manifest 里预先声明死的（:stub1..24），点图标 = 一次 startActivity(STUBn)；
 *   2) 点击路径上没有任何前置重活：不现场安装、不现场解析、不现场建目录、不 sleep 轮询；
 *   3) 宿主/引擎常驻（“后台保持存活”），点开时目标进程已经热着。
 *
 * 我们原来点击“启动双开”时，是在点击线程里现场做：解析 APK、检查/转 dynamic 安装、
 * LspHooks.prepare、写注入标记、下发定位、杀旧进程等待、建目录+写虚拟存储…… 走完才
 * startActivity。现在把这些全部挪到点击之前（prepare），点击只剩最后那一下：
 *
 *   prepare(ctx, pkg)    ← 后台做完：安装/组件缓存 / LSP 清单 / 注入准备 / 定位 / 虚拟存储
 *   prewarmSlot(ctx,pkg) ← 元萝卜式“槽位保活”：VActivityManager.initProcess 让 VA 直接把
 *                          guest 进程（:pN 槽）在后台拉起来（走 ShadowContentProvider 的
 *                          _VA_|_init_process_，和正常冷启动同一个入口，只是不显示界面）
 *   start(ctx, pkg)      ← 点击时只做这一次 binder 调用：intent → VActivityManager.startActivity
 *
 * 已预热的 guest 进程 mBoundApplication 还是 null（Application 尚未绑定，isAppRunning=false），
 * 所以“分身已在运行”的判定不会被预热误触发，依然只在真的跑起来时才提示。
 */
public final class FastCore {

    public static final String PREFS = "launcher_prefs";
    private static final String KEY_SPEC = "fast_spec_";
    private static final String KEY_FAST = "fast_launch";
    private static final String KEY_PREPARED_AT = "fast_prepared_at_";

    /** 由 LauncherActivity 提供的“完整预准备”实现（安装/存储/注入/定位/槽位预热等） */
    public interface Preparer {
        boolean prepare(String pkg, int userId);
    }

    private static volatile boolean warmed = false;
    private static volatile boolean engineReady = false;
    private static volatile Preparer preparer;
    private static volatile boolean slotWarm = false;
    private static volatile String warmPkg = null;
    private static volatile String lastStartInfo = "";

    private FastCore() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static void setPreparer(Preparer p) { preparer = p; }

    /** 是否走极速启动（默认开，可在设置里关掉退回旧的严格校验流程） */
    public static boolean fastMode(Context c) {
        try { return prefs(c).getBoolean(KEY_FAST, true); } catch (Throwable t) { return true; }
    }

    public static void setFastMode(Context c, boolean on) {
        prefs(c).edit().putBoolean(KEY_FAST, on).apply();
        App.log("FastCore: fast_launch=" + on);
    }

    // ===== 预准备状态（按 包名 + 分身 userId 分别记录） =====

    private static String keyOf(String pkg, int userId) {
        return KEY_PREPARED_AT + pkg + "@" + userId;
    }

    public static boolean isPrepared(Context ctx, String pkg, int userId) {
        if (pkg == null) return false;
        try { return prefs(ctx).getLong(keyOf(pkg, userId), 0) > 0; } catch (Throwable t) { return false; }
    }

    public static void markPrepared(Context ctx, String pkg, int userId) {
        if (pkg == null) return;
        prefs(ctx).edit().putLong(keyOf(pkg, userId), SystemClock.uptimeMillis()).apply();
    }

    /** 配置变了（换库 / 开关 LSP / 改延迟 / 改数据目录 / 改定位）→ 该分身预准备作废，等下次重新 prepare */
    public static void invalidate(Context ctx, String pkg, int userId) {
        if (pkg == null) return;
        try { prefs(ctx).edit().remove(keyOf(pkg, userId)).apply(); } catch (Throwable ignored) { }
        App.log("FastCore: 预准备作废 pkg=" + pkg + " userId=" + userId);
    }

    public static boolean slotWarm() { return slotWarm; }
    public static String lastStartInfo() { return lastStartInfo; }

    /** 宿主启动时调一次：后台把引擎就绪、组件就绪，然后做完整预准备（含槽位预热） */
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
            // 引擎起来后做完整预准备（安装/存储/注入/定位 + 槽位预热）。失败不影响旧流程。
            String pkg = null;
            int uid = 0;
            try {
                pkg = prefs(c).getString("saved_package", null);
                uid = prefs(c).getInt("saved_user_id", 0);
            } catch (Throwable ignored) { }
            Preparer p = preparer;
            if (p != null && pkg != null && !pkg.isEmpty() && engineReady && !isPrepared(c, pkg, uid)) {
                try { p.prepare(pkg, uid); } catch (Throwable e) { App.log("FastCore 预准备异常", e); }
            } else if (pkg != null && isPrepared(c, pkg, uid)) {
                App.log("FastCore: " + pkg + "@" + uid + " 已预准备，跳过重复 prepare");
            }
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
     * 元萝卜式「槽位保活 / 后台预热」：
     * 直接调 VA 服务端 VActivityManagerService.initProcess(pkg, processName, 0, PROCESS_TYPE_OTHER)，
     * 服务端挑一个空闲槽位（:p0 … :p99）→ 通过 content://<pkg>.virtual_stub_N 的
     * _VA_|_init_process_ 调过去 → 系统把 :pN 进程拉起来 → VClient.initProcess 完成客户端初始化并
     * attach 回服务端。和正常冷启动走的是同一条路，只是这里不启动任何 Activity、不显示界面。
     * 之后点击 startActivity 时 ProcessRecord 已存在且 client 已 attach，省掉 fork + VA 客户端初始化。
     */
    /**
     * 在拉起 guest 进程之前，把「即将进入 guest 的包名」写到宿主 files/shadowhook_guest_pkg。
     * 字节系 App（抖音等）自带 libshadowhook.so，宿主自带 shim（app/libs/.../libshadowhook.so）
     * 会在 guest 进程里读取本文件：命中字节系包名时不初始化宿主的 shadowhook，避免两份
     * shadowhook 同时 inline hook linker 的 soinfo::call_constructors 造成无限递归 SIGSEGV。
     */
    public static void markGuestPkg(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) return;
        try {
            java.io.File f = new java.io.File(ctx.getFilesDir(), "shadowhook_guest_pkg");
            java.io.File tmp = new java.io.File(ctx.getFilesDir(), "shadowhook_guest_pkg.tmp");
            java.io.FileOutputStream fo = new java.io.FileOutputStream(tmp);
            fo.write(pkg.getBytes("UTF-8"));
            fo.getFD().sync();
            fo.close();
            tmp.renameTo(f);
        } catch (Throwable t) {
            App.log("FastCore.markGuestPkg failed pkg=" + pkg, t);
        }
    }

    public static boolean prewarmSlot(Context ctx, String pkg, int userId) {
        long t0 = SystemClock.uptimeMillis();
        try {
            markGuestPkg(ctx, pkg);
            ApplicationInfo ai = VPackageManager.get().getApplicationInfo(pkg, 0, userId);
            String processName = (ai != null && ai.processName != null && !ai.processName.isEmpty())
                    ? ai.processName : pkg;
            // 第 3 个参数就是 VA 的 userId：同一个包不同分身 → 各自独立的 guest 进程（不同 :pN 槽）
            ClientConfig cfg = VActivityManager.get().initProcess(pkg, processName, userId);
            slotWarm = cfg != null;
            warmPkg = pkg;
            App.log("FastCore: 槽位预热 " + pkg + "@" + userId + " process=" + processName
                    + " vpid=" + (cfg == null ? "null" : String.valueOf(cfg.vpid))
                    + " ok=" + (cfg != null) + " 用时=" + (SystemClock.uptimeMillis() - t0) + "ms");
            return cfg != null;
        } catch (Throwable t) {
            slotWarm = false;
            App.log("FastCore: 槽位预热失败 " + pkg + "@" + userId, t);
            return false;
        }
    }

    /**
     * 点击瞬间只做这一步：缓存的 ComponentName 拼 Intent → VActivityManager.startActivity。
     * 不再做任何安装/解析/建目录/等待。返回 VActivityManager 的 ret（0=成功）。
     */
    public static int start(Context ctx, String pkg, int userId) {
        long t0 = SystemClock.uptimeMillis();
        markGuestPkg(ctx, pkg);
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
            r = VActivityManager.get().startActivity(i, userId);
        } catch (Throwable t) {
            App.log("FastCore: startActivity 异常 " + pkg, t);
            return -1;
        }
        long ms = SystemClock.uptimeMillis() - t0;
        lastStartInfo = "pkg=" + pkg + "@" + userId + " comp=" + comp + " ret=" + r + " slotWarm=" + slotWarm
                + " 内核耗时=" + ms + "ms";
        App.log("FastCore: 拉起 " + lastStartInfo);
        return r;
    }
}