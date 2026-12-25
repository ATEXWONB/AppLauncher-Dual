package com.applauncher.dual;

import android.content.Context;
import android.content.SharedPreferences;

import com.carlos.common.App;
import com.lody.virtual.client.core.VirtualCore;
import com.lody.virtual.client.ipc.VActivityManager;
import com.lody.virtual.os.VUserInfo;
import com.lody.virtual.os.VUserManager;
import com.lody.virtual.remote.VAppInstallerParams;
import com.lody.virtual.remote.VAppInstallerResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 多开分身清单 + VA 多用户分配。
 *
 * 一个「分身」= 一个 VA 用户（userId），数据天然隔离：
 *   /data/user/<uid>/<pkg>          （VA 内部 Android/data、shared_prefs、databases…）
 *   Android_va/<uid>/               （外部存储虚拟根，见 ExtRoot）
 *   VA VirtualLocation 也按 userId 分开存
 * 同一个包最多可以创建 1~999 个分身（MAX_PER_PKG），各占一个 userId，各自独立启动（不同 :pN 槽位）。
 */
public final class CloneStore {

    /** 同一个 App 最多允许的分身总数（超过则拒绝添加，提示“超出999上限”） */
    public static final int MAX_PER_PKG = 999;

    private static final String SP = "clone_store";
    private static final String KEY_LIST = "clones_json";
    private static final String KEY_NEXT_ID = "next_id";

    public static final class Clone {
        public int id;
        public String pkg;
        public String label;
        public int userId;
        public String apkPath;
        /** 每个分身独立的启动配置 */
        public boolean inject = true;
        public boolean lsp = true;
        public boolean vloc = true;

        public Clone() { }
        public Clone(int id, String pkg, String label, int userId, String apkPath) {
            this.id = id; this.pkg = pkg; this.label = label; this.userId = userId; this.apkPath = apkPath;
        }
    }

    public static final class CreateResult {
        public boolean ok;
        public int created;
        public String error;
        public List<Clone> added = new ArrayList<>();
    }

    private CloneStore() { }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    public static synchronized List<Clone> list(Context c) {
        List<Clone> out = new ArrayList<>();
        try {
            String js = sp(c).getString(KEY_LIST, "[]");
            JSONArray arr = new JSONArray(js);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Clone cl = new Clone();
                cl.id = o.optInt("id", 0);
                cl.pkg = o.optString("pkg", "");
                cl.label = o.optString("label", "");
                cl.userId = o.optInt("userId", 0);
                cl.apkPath = o.optString("apkPath", "");
                cl.inject = o.optBoolean("inject", true);
                cl.lsp = o.optBoolean("lsp", true);
                cl.vloc = o.optBoolean("vloc", true);
                if (!cl.pkg.isEmpty()) out.add(cl);
            }
        } catch (Throwable t) {
            App.log("CloneStore.list parse failed", t);
        }
        return out;
    }

    private static synchronized void saveLocked(Context c, List<Clone> l) {
        JSONArray arr = new JSONArray();
        try {
            for (Clone cl : l) {
                JSONObject o = new JSONObject();
                o.put("id", cl.id);
                o.put("pkg", cl.pkg);
                o.put("label", cl.label == null ? "" : cl.label);
                o.put("userId", cl.userId);
                o.put("apkPath", cl.apkPath == null ? "" : cl.apkPath);
                o.put("inject", cl.inject);
                o.put("lsp", cl.lsp);
                o.put("vloc", cl.vloc);
                arr.put(o);
            }
        } catch (Throwable t) {
            App.log("CloneStore.save encode failed", t);
        }
        sp(c).edit().putString(KEY_LIST, arr.toString()).commit();
    }

    public static synchronized void addLegacyIfNeeded(Context c, String pkg, String label) {
        if (pkg == null || pkg.isEmpty()) return;
        List<Clone> cur = list(c);
        if (!cur.isEmpty()) return;
        List<Clone> l = new ArrayList<>(cur);
        l.add(new Clone(1, pkg, label == null ? pkg : label, 0, ""));
        sp(c).edit().putString(KEY_LIST, encode(l)).putInt(KEY_NEXT_ID, 2).commit();
        App.log("CloneStore: 迁移旧版单分身 -> id=1 pkg=" + pkg + " userId=0");
    }

    private static String encode(List<Clone> l) {
        JSONArray arr = new JSONArray();
        try {
            for (Clone cl : l) {
                JSONObject o = new JSONObject();
                o.put("id", cl.id);
                o.put("pkg", cl.pkg);
                o.put("label", cl.label == null ? "" : cl.label);
                o.put("userId", cl.userId);
                o.put("apkPath", cl.apkPath == null ? "" : cl.apkPath);
                o.put("inject", cl.inject);
                o.put("lsp", cl.lsp);
                o.put("vloc", cl.vloc);
                arr.put(o);
            }
        } catch (Throwable ignored) { }
        return arr.toString();
    }

    public static synchronized Clone byId(Context c, int id) {
        for (Clone cl : list(c)) if (cl.id == id) return cl;
        return null;
    }

    public static synchronized Clone byUser(Context c, int userId) {
        for (Clone cl : list(c)) if (cl.userId == userId) return cl;
        return null;
    }

    public static synchronized int countForPkg(Context c, String pkg) {
        int n = 0;
        for (Clone cl : list(c)) if (cl.pkg.equals(pkg)) n++;
        return n;
    }

    /** 该包所有分身，按创建顺序 */
    public static synchronized List<Clone> forPkg(Context c, String pkg) {
        List<Clone> out = new ArrayList<>();
        for (Clone cl : list(c)) if (cl.pkg.equals(pkg)) out.add(cl);
        return out;
    }

    /**
     * 创建 count 个分身（后台线程调用）。要求 VA 引擎已就绪。
     * 若基础包还没装进 VA：先按 dynamic 免拷贝模式装一次（装进 user0）；
     * 然后每个分身：VUserManager.createUser 拿新 userId → installPackageAsUser(userId, pkg)。
     */
    public static CreateResult addClones(Context c, String pkg, String label, String apkPath, int count) {
        CreateResult r = new CreateResult();
        if (pkg == null || pkg.isEmpty()) { r.error = "pkg empty"; return r; }
        if (count < 1) count = 1;
        int existing = countForPkg(c, pkg);
        if (existing >= MAX_PER_PKG) {
            r.error = "超出999上限：该应用已有 " + existing + " 个分身，无法继续添加";
            return r;
        }
        if (existing + count > MAX_PER_PKG) {
            r.error = "超出999上限：该应用已有 " + existing + " 个分身，最多还能再创建 "
                    + (MAX_PER_PKG - existing) + " 个（本次选择了 " + count + " 个）";
            return r;
        }
        if (count > MAX_PER_PKG) count = MAX_PER_PKG;
        try {
            // 保证基础包已安装到 VA（user0）
            boolean installed = VirtualCore.get().isAppInstalled(pkg);
            if (!installed) {
                VAppInstallerParams params = new VAppInstallerParams(VAppInstallerParams.MODE_FULL_INSTALL);
                VAppInstallerResult res = VirtualCore.get().installPackage(android.net.Uri.parse("package:" + pkg), params);
                App.log("CloneStore: installPackage " + pkg + " status=" + (res == null ? "null" : res.status));
                if (res == null || res.status != VAppInstallerResult.STATUS_SUCCESS) {
                    r.error = "安装到容器失败 status=" + (res == null ? -1 : res.status);
                    return r;
                }
            }
        } catch (Throwable t) {
            App.log("CloneStore: ensure base install failed", t);
            r.error = "安装异常 " + t;
            return r;
        }

        List<Clone> all = list(c);
        int nextId = sp(c).getInt(KEY_NEXT_ID, 1);
        for (Clone cl : all) if (cl.id >= nextId) nextId = cl.id + 1;

        // 同一个包已有分身时沿用它的名字（新旧标签不一致时统一显示）
        String baseLabel = (label == null || label.isEmpty()) ? pkg : label;
        for (Clone cl : all) {
            if (cl.pkg.equals(pkg) && cl.label != null && !cl.label.isEmpty()) { baseLabel = cl.label; break; }
        }
        int made = 0;
        Throwable lastErr = null;
        for (int i = 0; i < count; i++) {
            try {
                VUserInfo u = null;
                try {
                    u = VUserManager.get().createUser("分身", 0);
                } catch (Throwable t) {
                    lastErr = t;
                    App.log("CloneStore: createUser failed at #" + i, t);
                }
                if (u == null) continue;
                int uid = u.id;
                boolean ins = false;
                try { ins = VirtualCore.get().isAppInstalledAsUser(uid, pkg); } catch (Throwable ignored) { }
                if (!ins) {
                    try { ins = VirtualCore.get().installPackageAsUser(uid, pkg); }
                    catch (Throwable t) { lastErr = t; App.log("CloneStore: installPackageAsUser failed uid=" + uid, t); }
                }
                if (!ins) {
                    // 该用户不可用：清掉，不占坑
                    try { VUserManager.get().removeUser(uid); } catch (Throwable ignored) { }
                    continue;
                }
                Clone cl = new Clone(nextId++, pkg, baseLabel, uid,
                        apkPath == null ? "" : apkPath);
                all.add(cl);
                r.added.add(cl);
                made++;
                // 每成功一个就落盘一次，最多 999 个中途被杀也不丢
                saveLocked(c, all);
                sp(c).edit().putInt(KEY_NEXT_ID, nextId).commit();
                App.log("CloneStore: created id=" + cl.id + " pkg=" + pkg + " userId=" + uid
                        + " (" + made + "/" + count + ")");
            } catch (Throwable t) {
                lastErr = t;
                App.log("CloneStore: create clone #" + i + " failed", t);
            }
        }
        r.created = made;
        r.ok = made > 0;
        if (made < count) {
            r.error = "仅成功 " + made + "/" + count + (lastErr == null ? "" : ("：" + lastErr.getMessage()));
            App.log("CloneStore: addClones partial " + made + "/" + count + " err=" + r.error);
        }
        return r;
    }

    /** 保存某个分身的独立启动配置（同时同步到 per-user 的 CloneCfg） */
    public static synchronized void setCfg(Context c, int cloneId, boolean inject, boolean lsp, boolean vloc) {
        List<Clone> all = list(c);
        for (Clone cl : all) {
            if (cl.id == cloneId) {
                cl.inject = inject;
                cl.lsp = lsp;
                cl.vloc = vloc;
                saveLocked(c, all);
                CloneCfg.setAll(c, cl.userId, inject, lsp, vloc);
                App.log("CloneStore.setCfg id=" + cloneId + " uid=" + cl.userId
                        + " inject=" + inject + " lsp=" + lsp + " vloc=" + vloc);
                return;
            }
        }
    }

    /** 删除一个分身：杀进程 → 卸载该用户 → 删用户（数据一起清）→ 移出清单 */
    public static boolean removeClone(Context c, int cloneId) {
        List<Clone> all = list(c);
        Clone target = null;
        for (Clone cl : all) if (cl.id == cloneId) target = cl;
        if (target == null) return false;
        try {
            if (target.userId == 0) {
                // user0 是 VA 基础用户不能删：只从清单移除（数据保留在 user0）
                App.log("CloneStore: remove user0 clone id=" + cloneId + "（仅移出清单）");
            } else {
                try { VActivityManager.get().killAppByPkg(target.pkg, target.userId); } catch (Throwable t) { App.log("removeClone kill failed", t); }
                try { VirtualCore.get().uninstallPackageAsUser(target.pkg, target.userId); } catch (Throwable t) { App.log("removeClone uninstallAsUser failed", t); }
                try { VUserManager.get().removeUser(target.userId); } catch (Throwable t) { App.log("removeClone removeUser failed", t); }
            }
        } catch (Throwable t) {
            App.log("CloneStore.removeClone error", t);
        }
        all.remove(target);
        saveLocked(c, all);
        App.log("CloneStore: removed id=" + cloneId + " pkg=" + target.pkg + " userId=" + target.userId);
        return true;
    }

    /** 当前 VA 用户里已被本清单占用的 userId 集合 */
    public static Set<Integer> usedUserIds(List<Clone> list) {
        Set<Integer> s = new HashSet<>();
        for (Clone cl : list) s.add(cl.userId);
        return s;
    }
}