package com.applauncher.dual;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 每个分身（VA userId）独立的启动配置：是否加载动态库 / 是否加载 LSP 模块 / 是否模拟定位。
 *
 * 存储：launcher_prefs 里按 userId 分开：
 *   cfg_inject_<uid> / cfg_lsp_<uid> / cfg_vloc_<uid>
 * 没写过这个 key 的老分身回退到旧全局开关（inject_enabled / lsp_enabled / vloc_enabled），
 * 保证升级后老分身行为不变。
 *
 * guest 进程里通过 VUserHandle.myUserId() 拿到自己是哪个分身，读对应 uid 的配置，
 * 因此多个分身同时/先后启动互不干扰，也不会出现「A 分身关了动态库，B 分身还加载」。
 */
public final class CloneCfg {

    public static final String PREFS = "launcher_prefs";
    public static final String K_INJECT = "inject";
    public static final String K_LSP = "lsp";
    public static final String K_VLOC = "vloc";

    private CloneCfg() { }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(String kind, int uid) {
        return "cfg_" + kind + "_" + uid;
    }

    private static boolean get(Context c, int uid, String kind, boolean def) {
        try {
            SharedPreferences p = sp(c);
            if (uid >= 0) {
                String k = key(kind, uid);
                if (p.contains(k)) return p.getBoolean(k, def);
            }
            return p.getBoolean(kind + "_enabled", def);
        } catch (Throwable t) {
            return def;
        }
    }

    public static boolean inject(Context c, int uid) { return get(c, uid, K_INJECT, true); }
    public static boolean lsp(Context c, int uid) { return get(c, uid, K_LSP, true); }
    public static boolean vloc(Context c, int uid) { return get(c, uid, K_VLOC, true); }

    public static void setInject(Context c, int uid, boolean on) { set(c, uid, K_INJECT, on); }
    public static void setLsp(Context c, int uid, boolean on) { set(c, uid, K_LSP, on); }
    public static void setVloc(Context c, int uid, boolean on) { set(c, uid, K_VLOC, on); }

    public static void set(Context c, int uid, String kind, boolean on) {
        try {
            sp(c).edit().putBoolean(key(kind, uid), on).commit();
            com.carlos.common.App.log("CloneCfg: uid=" + uid + " " + kind + "=" + on);
        } catch (Throwable ignored) { }
    }

    /** 把一个分身的三个开关一次性写进 per-user 配置（打开配置页 / 老数据迁移时用） */
    public static void setAll(Context c, int uid, boolean inject, boolean lsp, boolean vloc) {
        try {
            sp(c).edit()
                    .putBoolean(key(K_INJECT, uid), inject)
                    .putBoolean(key(K_LSP, uid), lsp)
                    .putBoolean(key(K_VLOC, uid), vloc)
                    .commit();
        } catch (Throwable ignored) { }
    }

    /** 如果没有 per-user 记录，用 CloneStore 里该分身的字段初始化一份 */
    public static void ensureFor(Context c, CloneStore.Clone cl) {
        if (cl == null) return;
        try {
            SharedPreferences p = sp(c);
            SharedPreferences.Editor e = null;
            if (!p.contains(key(K_INJECT, cl.userId))) { e = p.edit(); e.putBoolean(key(K_INJECT, cl.userId), cl.inject); }
            if (!p.contains(key(K_LSP, cl.userId))) { if (e == null) e = p.edit(); e.putBoolean(key(K_LSP, cl.userId), cl.lsp); }
            if (!p.contains(key(K_VLOC, cl.userId))) { if (e == null) e = p.edit(); e.putBoolean(key(K_VLOC, cl.userId), cl.vloc); }
            if (e != null) e.commit();
        } catch (Throwable ignored) { }
    }

    /** 当前 guest 进程所属的 VA 分身 userId；拿不到返回 -1（走全局默认） */
    public static int currentUid() {
        try {
            Class<?> uh = Class.forName("com.lody.virtual.os.VUserHandle");
            Object v = uh.getMethod("myUserId").invoke(null);
            if (v instanceof Integer) return (Integer) v;
        } catch (Throwable ignored) { }
        return -1;
    }

    // ===== guest 进程内用（按自己的 VA userId 读） =====
    public static boolean guestInject(Context c) { return inject(c, currentUid()); }
    public static boolean guestLsp(Context c) { return lsp(c, currentUid()); }
    public static boolean guestVloc(Context c) { return vloc(c, currentUid()); }
}