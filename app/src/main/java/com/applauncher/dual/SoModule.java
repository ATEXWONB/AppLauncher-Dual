package com.applauncher.dual;

import android.content.Context;
import android.content.SharedPreferences;

import com.carlos.common.App;

/**
 * 内置模块：动态库加载器。
 *
 * 它不作为一个独立 APK 安装，而是编在直装分身里，作为「内置模块」在
 * LSP（NPatch/Vector）注入目标进程的那一刻执行：
 *
 *   VClient#bindApplicationMainThread（字节码补丁）
 *     -> LspVector.onBindApplicationStart(pkg, proc)
 *       -> SoModule.bootstrap(host, pkg)      <-- 这里
 *         -> SoBootstrap 在 guest 进程内按顺序/并发加载 files/libso/*.so
 *
 * 因此：
 *   1) 加载发生在目标进程里，库天然就在「当前用户组进程」中，不需要任何外部工具；
 *   2) 总开关 lsp_enabled 关闭时整个链路不执行，动态库就一个都不会被加载；
 *   3) 哪个包被启动就只给哪个包加载（按 saved_package 对齐）。
 */
public final class SoModule {

    private static final String TAG = "SoModule";
    private static final String PREFS = "launcher_prefs";

    private static volatile boolean sClaimed;
    private static volatile String sPkg;

    private SoModule() { }

    public static boolean isClaimed() { return sClaimed; }

    public static String claimedPackage() { return sPkg; }

    /**
     * 由 LspVector 在 guest Application 创建之前调用。
     * 只做判定和交接，真正的加载转到后台线程（不阻塞进程启动）。
     */
    public static synchronized void bootstrap(Context host, String pkg) {
        if (sClaimed) {
            App.log("SoModule: already claimed in this process, skip");
            return;
        }
        if (host == null) {
            App.log("SoModule: host context null, skip");
            return;
        }
        SharedPreferences p;
        try {
            p = host.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            App.log("SoModule: prefs unavailable", t);
            return;
        }

        // 动态库开关：只看当前分身（VA userId）自己的 cfg_inject_<uid>。
        // 关掉动态库但开着 LSP -> 不加载；反之见下面：LSP 方案下载体是 LSP，LSP 关了也不能加载。
        final int uid = CloneCfg.currentUid();
        if (!CloneCfg.guestInject(host)) {
            App.log("SoModule: uid=" + uid + " inject=false -> 不加载任何动态库 pkg=" + pkg);
            InjectLog.w(host, "SoModule: 分身 uid=" + uid + " 动态库开关关闭，跳过加载 pkg=" + pkg);
            return;
        }
        // 自动修复档案：这一级要求「不加载 native 库」时直接跳过（抖音这类有自家 inline hook 的应用需要）
        if (AutoHeal.nowNoSo(host)) {
            App.log("SoModule: AutoHeal -> 本次不加载任何动态库 pkg=" + pkg);
            InjectLog.w(host, "SoModule: 自动修复级别=" + AutoHeal.describe(AutoHeal.level(host, pkg))
                    + " -> 跳过动态库加载 pkg=" + pkg);
            return;
        }
        // 选了「外挂方案」时不走内置模块，由 SoBootstrap 的兜底线程用 dlopen 加载
        if (!SoBootstrap.isLspEngine(host)) {
            App.log("SoModule: 当前为外挂方案，内置模块不接管");
            return;
        }
        // 当前方案是「LSP 模块加载」：动态库本身是靠 LSP 引擎（npatch/LSPlant 模块）装进目标进程的。
        // 这个分身把「加载 LSP 模块」关了 -> 载体没了，动态库就不该再加载（要不用 LSP 请去「动态库」
        // 页把外挂方案切成 dlopen/xDL）。之前这里只判 inject，导致关 LSP 仍加载动态库。
        if (!CloneCfg.guestLsp(host)) {
            App.log("SoModule: uid=" + uid + " 方案=LSP模块 但 lsp=false -> 不加载动态库 pkg=" + pkg);
            InjectLog.w(host, "SoModule: 加载方案=LSP模块，分身 uid=" + uid + " 已关闭 LSP 模块 -> 跳过动态库 pkg=" + pkg);
            return;
        }

        // 只给「当前启动的这个包」加载
        String target = null;
        try { target = p.getString("saved_package", null); } catch (Throwable ignored) { }
        if (target != null && !target.isEmpty() && pkg != null && !target.equals(pkg)) {
            App.log("SoModule: pkg=" + pkg + " 不是当前目标(" + target + ")，跳过");
            return;
        }

        sClaimed = true;
        sPkg = pkg;
        App.log("SoModule: 内置动态库模块接管 pid=" + android.os.Process.myPid()
                + " uid=" + uid + " pkg=" + pkg + " inject=on");
        InjectLog.w(host, "SoModule: 内置模块接管 pid=" + android.os.Process.myPid() + " pkg=" + pkg);

        // 交给 SoBootstrap 在后台按设置（延迟/顺序/并发）加载
        SoBootstrap.loadInGuest(host, pkg);
    }
}
