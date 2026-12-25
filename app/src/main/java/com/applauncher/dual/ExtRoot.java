package com.applauncher.dual;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

/**
 * 外部存储虚拟根的唯一解析入口。
 *
 * 用户在「设置 → 分身数据目录」里选 Android/data 还是 Android/media，
 * 或者直接填自定义绝对路径；这里把它换算成 guest 看到的那张「虚拟 SD 卡」的物理根。
 * 根下面统一是 Android/{data,media,obb}/&lt;包名&gt;。
 */
public final class ExtRoot {

    public static final String SP = "launcher_prefs";
    /** 默认：Android/data/&lt;host&gt;/files/Android_va/0（兼容最好） */
    public static final String DATA_BASE =
            "/storage/emulated/0/Android/data/com.applauncher.dual/files/Android_va/0";
    /** 外部可见：Android/media/&lt;host&gt;/0（文件管理器/电脑能直接打开） */
    public static final String MEDIA_BASE =
            "/storage/emulated/0/Android/media/com.applauncher.dual/0";

    private ExtRoot() { }

    /** 当前生效的虚拟根；自定义路径优先，其次看 data/media 开关 */
    public static String resolve(Context ctx) {
        try {
            SharedPreferences p = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE);
            String custom = p.getString("ext_media_custom_path", "");
            if (custom != null) {
                custom = custom.trim();
                while (custom.length() > 1 && custom.endsWith("/"))
                    custom = custom.substring(0, custom.length() - 1);
                if (!custom.isEmpty()) return custom;
            }
            return p.getBoolean("ext_media_dir", false) ? MEDIA_BASE : DATA_BASE;
        } catch (Throwable t) {
            return DATA_BASE;
        }
    }

    public static boolean isCustom(Context ctx) {
        String s = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
                .getString("ext_media_custom_path", "");
        return s != null && !s.trim().isEmpty();
    }

    /**
     * 某个分身（VA userId）专属的虚拟根：默认根末尾就是 "/0"（user0），
     * 多开时把它换成 "/&lt;userId&gt;"，每个分身各自一张独立的虚拟 SD 卡。
     * 自定义路径的情况在原路径后拼 "/u&lt;userId&gt;"（user0 直接用原路径）。
     */
    public static String resolveForUser(Context ctx, int userId) {
        // 用户自定义路径优先（保持旧行为）；其次显式切到 Android/media；默认走分身内部沙盒
        if (isCustom(ctx)) return resolve(ctx) + (userId > 0 ? "/u" + userId : "");
        try {
            SharedPreferences p = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE);
            if (p.getBoolean("ext_media_dir", false)) return MEDIA_BASE + "/" + userId;
        } catch (Throwable ignored) { }
        // v1.5：四路径隔离——虚拟卡根落到每个分身自己的内部目录 files/clones/u<userId>/storage
        return CloneSandbox.storageRootPath(ctx, userId);
    }

    /** 建好根与 guest 的 Android/{data,media,obb}/&lt;pkg&gt; 骨架，返回根（user0，兼容旧调用） */
    public static String prepare(Context ctx, String pkg) {
        return prepare(ctx, pkg, 0);
    }

    /** 建好该分身专属根与 guest 的 Android/{data,media,obb}/&lt;pkg&gt; 骨架，返回根 */
    public static String prepare(Context ctx, String pkg, int userId) {
        String root = resolveForUser(ctx, userId);
        pruneDup(root);
        mk(root);
        mk(root + "/Android/data/" + pkg + "/files");
        mk(root + "/Android/media/" + pkg);
        mk(root + "/Android/obb/" + pkg);
        return root;
    }

    private static void mk(String p) {
        File f = new File(p);
        if (!f.exists() && !f.mkdirs()) {
            com.carlos.common.App.log("ExtRoot: mkdirs failed -> " + p);
        }
    }

    /** 清掉 <root>/Android/Android 这种空壳套娃（VA 按 root+"/Android" 算外部目录留下的） */
    private static void pruneDup(String root) {
        File dup = new File(root, "Android/Android");
        if (dup.isDirectory()) {
            boolean ok = deleteIfEmpty(dup);
            com.carlos.common.App.log("ExtRoot: prune " + dup + " -> " + ok);
        }
    }

    /** VA 建骨架的时间分散，后台清扫一段时间（只删全空目录） */
    public static void sweepDupAsync(final String root) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < 40; i++) {
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        return;
                    }
                    pruneDup(root);
                }
            }
        }, "vs-prune-host");
        t.setDaemon(true);
        t.start();
    }

    private static boolean deleteIfEmpty(File f) {
        File[] cs = f.listFiles();
        if (cs != null) for (File c : cs) if (!deleteIfEmpty(c)) return false;
        return f.delete();
    }
}
