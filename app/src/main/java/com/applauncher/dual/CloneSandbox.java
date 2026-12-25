package com.applauncher.dual;

import android.content.Context;

import com.carlos.common.App;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 每个分身的「内部沙盒目录」——对标 fxx64 的四路径隔离方案。
 *
 * 统一放在宿主内部私有目录下（对外不可见，只有宿主进程能读写）：
 *   /data/user/0/com.applauncher.dual/files/clones/u<userId>/
 *       ├── data/<pkg>/         ← guest 的 /data/data/<pkg>（指向 VA 真实数据 files/vm/data/user/<uid>/<pkg>）
 *       └── storage/            ← guest 的 /sdcard（整卡虚拟根，交给 VA VirtualStorageManager）
 *             └── Android/
 *                   ├── data/<pkg>/    ← /sdcard/Android/data/<pkg>
 *                   ├── obb/<pkg>/     ← /sdcard/Android/obb/<pkg>
 *                   └── media/<pkg>/   ← /sdcard/Android/media/<pkg>
 *
 * 四条路径全部按 userId 分目录，分身之间互不可见；日志里逐条打印物理路径和 exists。
 */
public final class CloneSandbox {

    private CloneSandbox() { }

    public static File root(Context c, int userId) {
        return new File(new File(c.getFilesDir(), "clones"), "u" + userId);
    }

    public static File storage(Context c, int userId) {
        return new File(root(c, userId), "storage");
    }

    /** VA 自己按 userId 隔离的 /data/data 物理目录 */
    public static File vaDataDir(Context c, int userId, String pkg) {
        return new File(new File(c.getFilesDir(), "vm/data/user/" + userId), pkg);
    }

    public static String storageRootPath(Context c, int userId) {
        return storage(c, userId).getAbsolutePath();
    }

    /** 建好四条路径骨架 + 迁移旧目录（旧版外部 Android_va/<uid>）+ 返回虚拟卡根 */
    public static String prepare(Context c, String pkg, int userId) {
        File root = root(c, userId);
        File st = storage(c, userId);
        mk(root); mk(st);
        // 1) 旧位置数据迁移（只做一次；新卡根已有内容就不再动）
        try { migrateLegacy(c, userId, st); } catch (Throwable t) { App.log("CloneSandbox migrate failed", t); }
        // 2) 三条外部路径骨架
        mk(new File(st, "Android/data/" + pkg + "/files"));
        mk(new File(st, "Android/obb/" + pkg));
        mk(new File(st, "Android/media/" + pkg));
        // 3) /data/data/<pkg>：VA 真实数据目录 + 沙盒里的链接
        File realData = vaDataDir(c, userId, pkg);
        mk(realData);
        linkData(c, userId, pkg, realData);

        String sp = st.getAbsolutePath();
        StringBuilder sb = new StringBuilder();
        sb.append("CLONE-SANDBOX u").append(userId).append(" pkg=").append(pkg).append('\n');
        sb.append("  /data/data/").append(pkg).append(" -> ").append(realData.getAbsolutePath())
                .append(" exists=").append(realData.isDirectory()).append('\n');
        sb.append("  Android/data/").append(pkg).append(" -> ").append(sp).append("/Android/data/").append(pkg)
                .append(" exists=").append(new File(st, "Android/data/" + pkg).isDirectory()).append('\n');
        sb.append("  Android/obb/").append(pkg).append(" -> ").append(sp).append("/Android/obb/").append(pkg)
                .append(" exists=").append(new File(st, "Android/obb/" + pkg).isDirectory()).append('\n');
        sb.append("  Android/media/").append(pkg).append(" -> ").append(sp).append("/Android/media/").append(pkg)
                .append(" exists=").append(new File(st, "Android/media/" + pkg).isDirectory());
        App.log(sb.toString());
        InjectLog.w(c, sb.toString().replace('\n', ' '));
        return sp;
    }

    private static void linkData(Context c, int userId, String pkg, File realData) {
        try {
            File dir = new File(root(c, userId), "data");
            mk(dir);
            File link = new File(dir, pkg);
            if (link.exists()) return;   // 已经是链接或真实目录
            // 相对链接：<root>/data/<pkg> -> ../../../vm/data/user/<uid>/<pkg>
            String target = "../../../vm/data/user/" + userId + "/" + pkg;
            try {
                android.system.Os.symlink(target, link.getAbsolutePath());
                App.log("CloneSandbox: symlink " + link.getAbsolutePath() + " -> " + target);
            } catch (Throwable t) {
                App.log("CloneSandbox: symlink failed " + t + " (real data still at " + realData + ")");
            }
        } catch (Throwable t) {
            App.log("CloneSandbox linkData failed", t);
        }
    }

    /**
     * 旧版虚拟卡根迁移到分身的内部沙盒：
     * 旧位置 A：/storage/emulated/0/Android/data/com.applauncher.dual/files/Android_va/<uid>
     * 旧位置 B：/data/user/0/com.applauncher.dual/files/Android_va/<uid>
     * 新位置还没有 Android/ 数据、旧位置有时，整体搬过来（同盘 rename，失败再递归拷贝）。
     */
    private static void migrateLegacy(Context c, int userId, File newStorage) throws Exception {
        File marker = new File(newStorage, "Android");
        if (marker.isDirectory()) return;
        File internalOld = new File(new File(c.getFilesDir(), "Android_va"), String.valueOf(userId));
        File externalOld = null;
        try {
            File ext = c.getExternalFilesDir(null);
            if (ext != null) externalOld = new File(new File(ext, "Android_va"), String.valueOf(userId));
        } catch (Throwable ignored) { }
        File[] olds = new File[]{internalOld, externalOld};
        for (File old : olds) {
            if (old == null || !old.isDirectory()) continue;
            File oldAndroid = new File(old, "Android");
            if (!oldAndroid.isDirectory()) continue;
            long t0 = android.os.SystemClock.uptimeMillis();
            boolean ok = old.renameTo(newStorage);
            if (!ok) {
                // 新目录是我们刚建好的空目录，删掉再试 rename
                newStorage.delete();
                ok = old.renameTo(newStorage);
            }
            if (!ok) {
                mk(newStorage);
                copyDir(old, newStorage);
            }
            App.log("CloneSandbox: migrate legacy " + old + " -> " + newStorage
                    + " ok=" + ok + " 用时=" + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
            return;
        }
    }

    private static void copyDir(File src, File dst) throws Exception {
        if (src.isDirectory()) {
            if (!dst.exists() && !dst.mkdirs()) return;
            File[] cs = src.listFiles();
            if (cs != null) for (File c : cs) copyDir(c, new File(dst, c.getName()));
        } else if (src.isFile()) {
            InputStream in = new FileInputStream(src);
            try {
                OutputStream out = new FileOutputStream(dst);
                try {
                    byte[] b = new byte[65536];
                    int n;
                    while ((n = in.read(b)) > 0) out.write(b, 0, n);
                    out.flush();
                } finally { out.close(); }
            } finally { in.close(); }
        }
    }

    private static void mk(File f) {
        if (!f.isDirectory() && !f.mkdirs()) {
            App.log("CloneSandbox: mkdirs failed -> " + f.getAbsolutePath());
        }
    }
}