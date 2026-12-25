package com.applauncher.dual;

import android.content.Context;

import com.carlos.common.App;

/**
 * LSPlant（liblsplant.so）集成入口 —— 借鉴 fxx64_247192.apk（Foza/SandVXposed 系）。
 *
 * 拆解结论（libfoza.so / liblsplant.so）：
 *  - fxx64 用 libfoza.so 作为 JNI 桥，链接独立的 liblsplant.so，调用 LSPlant v2 的
 *    C++ 接口：lsplant::v2::Init(JNIEnv*, const InitInfo&) 与
 *    lsplant::v2::Hook(JNIEnv*, target, hook, backup)，
 *    InitInfo 里给出 inline hooker（DobbyHook）与 3 个命名前缀 string_view；
 *    本质上就是「LSPlant 负责 ART 方法替换 + Dobby 负责 native inline hook」。
 *  - 我们的 LSP 引擎（assets/npatch/libnpatch-arm64.so）内置的是同一套 LSPlant
 *    （字符串里可见 "LSPlant Hook" / "Failed to initialize LSPlant hooking framework." / DobbyHook），
 *    所以从 v1.5 起把独立的 liblsplant.so 也放进 libs/arm64-v8a 一并打包，
 *    由本类在宿主进程做加载自检，后续可直接通过它做 ART hook。
 */
public final class LsPlant {

    private static final String TAG = "LsPlant";
    private static volatile int sState = 0; // 0=未尝试 1=成功 -1=失败

    private LsPlant() { }

    /** 宿主进程加载 liblsplant.so 自检；失败不影响任何功能 */
    public static synchronized boolean ensureLoaded(Context ctx) {
        if (sState != 0) return sState == 1;
        try {
            System.loadLibrary("lsplant");
            sState = 1;
            App.log("LsPlant: liblsplant.so 加载成功（LSPlant v2 ART hook 引擎就绪）");
            InjectLog.w(ctx, "LsPlant: liblsplant.so loaded ok (v2 Init/Hook symbols available)");
            return true;
        } catch (Throwable t) {
            sState = -1;
            App.log("LsPlant: liblsplant.so 加载失败 " + t);
            InjectLog.w(ctx, "LsPlant: load failed " + t);
            return false;
        }
    }

    public static boolean isLoaded() { return sState == 1; }
}