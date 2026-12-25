package com.applauncher.dual;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;

import com.carlos.R;
import com.carlos.common.App;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * MCP 工具实现：把启动器里的每个按钮、每个分身、应用列表、全部设置项、日志、
 * 以及同 UID 内存安全审计（模块/读写/精确搜索/模糊搜索）都暴露成 MCP tools。
 */
public final class McpTools {

    public static int TOOL_COUNT = 0;
    private static JSONArray TOOLS;
    private static final String PREFS = "launcher_prefs";

    private McpTools() { }

    public static void onServerStarted() {
        try { App.log("McpTools: 已注册 " + TOOL_COUNT + " 个 MCP 工具"); } catch (Throwable ignored) { }
    }

    // =====================================================================
    // 工具清单（tools/list）
    // =====================================================================

    public static synchronized JSONArray toolList() {
        if (TOOLS != null) return TOOLS;
        JSONArray arr = new JSONArray();
        try {
            // ---------- 界面 / 按钮 ----------
            arr.put(tool("ui_state", "查看启动器当前界面状态：当前页(tab)、配置页是否打开、当前选中的分身及其开关、分身数量、是否正在启动等。",
                    props("无参数"), none()));
            arr.put(tool("ui_open_page", "切换底部导航页（等同于点击底部 tab 按钮）。",
                    props("page", enumStr("launch", "libs", "lsp", "settings"), "launch=启动页(分身网格) libs=库管理 lsp=LSP模块 settings=设置"),
                    req("page")));
            arr.put(tool("ui_press", "点击启动器里的按钮/开关（按控件 id 语义名，触发它真正的点击逻辑）。",
                    props("target", enumStr("tab_launch", "tab_libs", "tab_lsp", "tab_settings",
                                    "add_clone", "cfg_back", "launch", "inject_switch", "lsp_switch", "vloc_switch",
                                    "row_dir_data", "row_dir_media", "row_dir_custom", "row_delay", "row_load_mode",
                                    "row_stealth", "row_about", "row_log", "row_vloc", "row_clear_log"),
                            "按钮名：add_clone=启动页「+ 添加应用」(会打开应用列表 Activity)；cfg_back=配置页「‹ 返回」；launch=配置页「启动」按钮；tab_*=底部四个导航；inject_switch/lsp_switch/vloc_switch=配置页三个开关行；row_*=设置页各项"),
                    req("target")));
            arr.put(tool("ui_tap", "在启动器界面上的像素坐标模拟一次点击（触摸 DOWN/UP，等同手指点一下）。",
                    props2("x", "number", "屏幕像素 X", "y", "number", "屏幕像素 Y"),
                    req2("x", "y")));
            arr.put(tool("ui_screenshot", "截取启动器当前界面 PNG（保存到 cache/mcp_screenshot.png 并返回 base64 图片内容），用来肉眼确认界面是否正常。",
                    props2("scale", "number", "缩放比例 0.05~1，默认 0.4（越小越快）", "save", "boolean", "是否保存到 cache/mcp_screenshot.png，默认 true"),
                    none()));
            arr.put(tool("ui_layout", "列出当前界面可见的按钮文本与位置（resource-id、文本、屏幕坐标范围），用于找坐标点。",
                    props("无参数"), none()));

            // ---------- 应用列表 ----------
            arr.put(tool("app_list", "列出设备上已安装的可启动应用（名称/包名/版本/是否系统应用/已有分身数），可按关键字过滤。",
                    props2("filter", "string", "按应用名或包名子串过滤（不区分大小写）", "clonesOnly", "boolean", "只返回已有分身的应用", "limit", "integer", "最多返回数量，默认 200"),
                    none()));

            // ---------- 分身 ----------
            arr.put(tool("clone_list", "列出启动页网格里的全部分身（id/userId/包名/显示名/是否加载动态库/是否加载LSP/是否模拟定位/当前运行中的 guest pid）。",
                    props("无参数"), none()));
            arr.put(tool("clone_open_config", "点击某个分身图标：进入该分身的启动配置页（同时设为当前选中分身、开始后台预热）。参数：id 或 userId 或 pkg 任选其一。",
                    props2("id", "integer", "分身 id（clone_list 返回的 id）", "userId", "integer", "VA userId（0~99）", "pkg", "string", "包名（该包有多个分身时取第一个）"),
                    none()));
            arr.put(tool("clone_close_config", "在配置页点击「‹ 返回」回到分身网格。", props("无参数"), none()));
            arr.put(tool("clone_set_cfg", "修改某个分身的启动配置开关（是否加载动态库 inject / 是否加载 LSP 模块 lsp / 是否模拟定位 vloc）。等同点击配置页对应的开关并保存。参数：id 或 userId 定位分身，inject/lsp/vloc 至少给一个。",
                    props2("id", "integer", "分身 id", "userId", "integer", "VA userId", "inject", "boolean", "是否加载动态库", "lsp", "boolean", "是否加载 LSP 模块", "vloc", "boolean", "是否模拟定位"),
                    none()));
            arr.put(tool("clone_add", "添加 N 个新分身（等同于：点「+ 添加应用」→ 选应用 → 滑块选数量 → 确定）。每个分身是独立 VA 用户、数据隔离。",
                    props2("pkg", "string", "应用包名", "label", "string", "应用名称（可省）", "count", "integer", "创建数量 1~999，默认 1；同一个 App 已有分身总数 + count 超过 999 时返回错误"),
                    req("pkg")));
            arr.put(tool("clone_delete", "删除某个分身（等同于长按分身→删除：杀该分身进程、卸载该用户下的包、清空其隔离数据）。",
                    props2("id", "integer", "分身 id", "userId", "integer", "VA userId"),
                    none()));
            arr.put(tool("clone_launch", "启动某个分身：自动选中该分身→进入配置页→点「启动」→等待 guest 进程出现，返回新进程 pid、存活状态和最新日志。",
                    props2("id", "integer", "分身 id", "userId", "integer", "VA userId", "pkg", "string", "包名", "waitMs", "integer", "等待进程出现的毫秒数，默认 12000"),
                    none()));

            // ---------- 设置 / prefs ----------
            arr.put(tool("settings_get", "读取设置页全部设置项（数据目录模式、自定义目录、注入延迟、库加载顺序、启动提示、模拟定位总开关与坐标、虚拟存储开关、MCP 开关/端口等）及全部 prefs 原始键值。",
                    props("无参数"), none()));
            arr.put(tool("prefs_all", "读取 launcher_prefs 里的全部键值（含分身独立配置 cfg_*）。", props("无参数"), none()));
            arr.put(tool("prefs_get", "读取 launcher_prefs 里某一个键的值。", props("key", str("键名")), req("key")));
            arr.put(tool("prefs_set", "写入 launcher_prefs 里任意一个键（设置里的任何东西都可以这样配）。type 可省，默认按现有值类型或自动推断；改 mcp_enabled/mcp_port 会立即生效。",
                    props2("key", "string", "键名", "value", "string", "值（布尔 true/false、整数、小数或字符串）", "type", "string", "boolean|int|long|float|string（可省）"),
                    req2("key", "value")));
            arr.put(tool("setting_set", "修改某个设置项（同 prefs_set，但会对常用设置键做校验/归一化，例如 so_load_mode 只能是 par/seq/chain，inject_delay_ms 自动夹到 0~30000）。",
                    props2("key", "string", "设置键名（见 settings_get）", "value", "string", "新值"),
                    req2("key", "value")));
            arr.put(tool("prefs_remove", "删除 launcher_prefs 里的某个键（恢复默认值）。", props("key", str("键名")), req("key")));

            // ---------- MCP 自身 ----------
            arr.put(tool("mcp_status", "查看内置 MCP 服务状态：是否运行、端口、访问地址、工具数量。", props("无参数"), none()));
            arr.put(tool("mcp_start", "启动内置 MCP 服务（可选指定端口并持久化）。", props("port", integer("端口 1024~65535，可省")), none()));
            arr.put(tool("mcp_stop", "关闭内置 MCP 服务（本次调用会先返回结果再停服务；之后只能通过设置页开关重新开启）。", props("无参数"), none()));

            // ---------- 日志 ----------
            arr.put(tool("log_tail", "读取启动器运行日志末尾 N 行（支持关键字过滤），用来确认启动/注入/配置是否正常。",
                    props2("lines", "integer", "返回最后多少行，默认 120（最大 2000）", "filter", "string", "只保留包含该子串的行", "source", "string", "log（默认，cache/log/log.txt）或 inject（files/inject.log）"),
                    none()));
            arr.put(tool("log_clear", "清空日志文件（同设置页「清除所有日志」）。", props("无参数"), none()));

            // ---------- 内存安全审计（同 UID，无 root） ----------
            arr.put(tool("mem_processes", "列出当前 UID 下可审计的进程（同包名宿主/VA 核心/各分身 guest 进程等），可按进程名子串过滤。",
                    props("filter", str("按进程名/cmdline 子串过滤，可省")), none()));
            arr.put(tool("mem_maps", "读取某个进程 /proc/<pid>/maps 内存段列表（start/end/perms/offset/path），可按路径子串和权限过滤，用于找可写数据段或匿名段。",
                    props2("pid", "integer", "进程 pid（可改用 pkg）", "pkg", "string", "用应用包名自动选其第一个进程 pid", "filter", "string", "只保留 path 包含该子串的段（anon=匿名段）", "perms", "string", "只看包含这些权限字符的段，如 rw", "limit", "integer", "最多返回段数，默认 500"),
                    none()));
            arr.put(tool("mem_modules", "获取某个进程加载的模块列表（.so / APK / dex 等文件映射）：模块路径、基址(base)、结束地址、总大小、是否可执行(代码段)，相当于「获取模块」。",
                    props2("pid", "integer", "进程 pid", "pkg", "string", "或用包名自动选进程", "filter", "string", "模块路径子串过滤（如 libc、libminecraft）"),
                    none()));
            arr.put(tool("mem_read", "从目标进程内存地址读一段字节（十六进制 + ASCII），最多 65536 字节。",
                    props2("pid", "integer", "进程 pid", "pkg", "string", "或包名", "addr", "string", "起始地址，十六进制 0x 前缀或十进制", "size", "integer", "读取字节数，默认 256"),
                    req("addr")));
            arr.put(tool("mem_write", "向目标进程内存地址写入字节（格式 hex/base64/utf8，或给 type+value 直接写整数/浮点）。写入后会回读校验并返回读回的内容。",
                    props2("pid", "integer", "进程 pid", "pkg", "string", "或包名", "addr", "string", "目标地址", "data", "string", "要写入的数据（hex 字符串/base64/文本，取决于 format）",
                            "format", "string", "hex（默认）|base64|utf8|int32|int64|float|double|int16|byte", "type", "string", "与 value 搭配：byte|int16|int32|int64|float|double|string", "value", "string", "与 type 搭配的数值/字符串"),
                    req("addr")));
            arr.put(tool("mem_read_value", "按类型读取目标进程一个地址的值：byte/int16/int32/int64/float/double/string/hex。",
                    props2("pid", "integer", "进程 pid", "pkg", "string", "或包名", "addr", "string", "地址", "type", "string", "byte|int16|int32|int64|float|double|string|hex（默认 int32）", "len", "integer", "string/hex 读取长度，默认 64"),
                    req("addr")));
            arr.put(tool("mem_write_value", "按类型向目标进程一个地址写入值并回读校验，例如把生命值改成 9999：type=int32 value=9999。",
                    props2("pid", "integer", "进程 pid", "pkg", "string", "或包名", "addr", "string", "地址", "type", "string", "byte|int16|int32|int64|float|double|string", "value", "string", "新值"),
                    req2("addr", "value")));
            arr.put(tool("mem_search", "在目标进程可读内存里精确搜索一个值（int32/float/double/int64/int16/byte/hex/string），返回匹配地址列表并创建模糊搜索会话 sessionId（最多保留 8 个会话，最多 200MB/次扫描）。",
                    props2("pid", "integer", "进程 pid", "pkg", "string", "或包名", "type", "string", "int32（默认）|int64|int16|byte|float|double|hex|string",
                            "value", "string", "要搜的值：数值写数字，hex 写十六进制串，string 写文本",
                            "align", "integer", "地址对齐字节数，默认=类型字节宽（float/int32=4）；可设 1 不限对齐",
                            "range", "string", "地址范围 0x起始-0x结束，可省（默认全部可读段）",
                            "path", "string", "只搜 path 含该子串的段（如 libminecraft、anon 表示匿名段），可省",
                            "perms", "string", "权限过滤，如 rw 只搜可写段，可省",
                            "maxMb", "integer", "最多扫描多少 MB，默认 256", "limit", "integer", "最多返回多少个地址，默认 200（最大 5000）"),
                    req2("type", "value")));
            arr.put(tool("mem_refine", "模糊搜索精炼：基于上一次 mem_search/mem_refine 的 sessionId，读取每个候选地址的当前值并按条件筛选（changed=数值变了 / unchanged=没变 / eq=等于 / ne=不等于 / gt=大于 / lt=小于 / increased=比上次变大 / decreased=比上次变小）。反复调用即可缩小到目标地址。",
                    props2("sessionId", "string", "mem_search 返回的会话 id", "op", "string", "changed|unchanged|eq|ne|gt|lt|increased|decreased", "value", "string", "op 为 eq/ne/gt/lt 时要比较的值"),
                    req2("sessionId", "op")));
            arr.put(tool("mem_session_close", "关闭一个模糊搜索会话释放内存。", props("sessionId", str("会话 id")), req("sessionId")));

            TOOL_COUNT = arr.length();
            TOOLS = arr;
        } catch (Throwable t) {
            App.log("McpTools.toolList build failed", t);
        }
        return arr;
    }

    // ---------- schema helpers ----------
    private static JSONObject p(String type, String desc) {
        try { JSONObject o = new JSONObject(); o.put("type", type); o.put("description", desc); return o; } catch (Throwable t) { return new JSONObject(); }
    }

    private static JSONObject props(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            if (kv.length == 2 && kv[0] instanceof String && kv[1] instanceof JSONObject) {
                o.put((String) kv[0], kv[1]);
            }
        } catch (Throwable ignored) { }
        return o;
    }

    private static JSONObject props2(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 2 < kv.length; i += 3) {
                if (kv[i] instanceof String && kv[i + 1] instanceof String && kv[i + 2] instanceof String) {
                    o.put((String) kv[i], p((String) kv[i + 1], (String) kv[i + 2]));
                }
            }
        } catch (Throwable ignored) { }
        return o;
    }

    private static JSONObject enumStr(String... values) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "string");
            JSONArray a = new JSONArray();
            for (String v : values) a.put(v);
            o.put("enum", a);
        } catch (Throwable ignored) { }
        return o;
    }

    private static JSONObject str(String desc) { return p("string", desc); }
    private static JSONObject integer(String desc) { return p("integer", desc); }

    private static JSONArray req(String... names) {
        JSONArray a = new JSONArray();
        for (String n : names) a.put(n);
        return a;
    }
    private static JSONArray req2(String... names) { return req(names); }
    private static JSONArray none() { return new JSONArray(); }

    private static JSONObject tool(String name, String desc, JSONObject properties, JSONArray required) throws Exception {
        JSONObject t = new JSONObject();
        t.put("name", name);
        t.put("description", desc);
        JSONObject schema = new JSONObject();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        t.put("inputSchema", schema);
        return t;
    }

    // 修正 props() 的重载歧义：props("key", str("...")) 用两个参数
    private static JSONObject props(String name, JSONObject def, String desc) throws Exception {
        JSONObject o = new JSONObject();
        def.put("description", desc);
        o.put(name, def);
        return o;
    }

    // =====================================================================
    // 工具分发
    // =====================================================================

    public static JSONObject call(String name, JSONObject a, MemTools mem, Context ctx) {
        try {
            if (ctx == null) {
                LauncherActivity act = McpServer.activity();
                ctx = act == null ? null : act.getApplicationContext();
            }
            switch (name) {
                // UI
                case "ui_state": return okText(uiState().toString(2));
                case "ui_open_page": return uiOpenPage(a);
                case "ui_press": return uiPress(a);
                case "ui_tap": return uiTap(a);
                case "ui_screenshot": return uiScreenshot(a);
                case "ui_layout": return uiLayout();
                // apps
                case "app_list": return appList(a, ctx);
                // clones
                case "clone_list": return cloneList(ctx);
                case "clone_open_config": return cloneOpenConfig(a, ctx);
                case "clone_close_config": return cloneCloseConfig();
                case "clone_set_cfg": return cloneSetCfg(a, ctx);
                case "clone_add": return cloneAdd(a, ctx);
                case "clone_delete": return cloneDelete(a, ctx);
                case "clone_launch": return cloneLaunch(a, ctx);
                // settings
                case "settings_get": return settingsGet(ctx);
                case "prefs_all": return prefsAll(ctx);
                case "prefs_get": return prefsGet(a, ctx);
                case "prefs_set": return prefsSet(a, ctx, false);
                case "setting_set": return prefsSet(a, ctx, true);
                case "prefs_remove": return prefsRemove(a, ctx);
                // mcp
                case "mcp_status": return mcpStatus(ctx);
                case "mcp_start": return mcpStart(a, ctx);
                case "mcp_stop": return okText("{\"ok\":true,\"note\":\"MCP 服务即将停止；可在设置页重新开启，或调用 mcp_start 前先通过设置页开\"}");
                // logs
                case "log_tail": return logTail(a, ctx);
                case "log_clear": return logClear(ctx);
                // memory
                case "mem_processes": return memProcesses(a);
                case "mem_maps": return memMaps(a, mem);
                case "mem_modules": return memModules(a, mem);
                case "mem_read": return memRead(a);
                case "mem_write": return memWrite(a);
                case "mem_read_value": return memReadValue(a);
                case "mem_write_value": return memWriteValue(a);
                case "mem_search": return memSearch(a, mem);
                case "mem_refine": return memRefine(a, mem);
                case "mem_session_close": return memSessionClose(a, mem);
                default:
                    return err("未知工具: " + name + "（调用 tools/list 查看全部 " + TOOL_COUNT + " 个工具）");
            }
        } catch (Throwable t) {
            App.log("McpTools.call " + name + " failed", t);
            return err(t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    // ---------- result helpers ----------
    private static JSONObject okText(String text) {
        try {
            JSONObject o = new JSONObject();
            JSONArray c = new JSONArray();
            JSONObject t = new JSONObject();
            t.put("type", "text");
            t.put("text", text == null ? "" : text);
            c.put(t);
            o.put("content", c);
            o.put("isError", false);
            return o;
        } catch (Throwable e) { return new JSONObject(); }
    }

    private static JSONObject okJson(Object v) {
        return okText(v instanceof String ? (String) v : String.valueOf(v));
    }

    private static JSONObject err(String msg) {
        try {
            JSONObject o = new JSONObject();
            JSONArray c = new JSONArray();
            JSONObject t = new JSONObject();
            t.put("type", "text");
            t.put("text", "错误: " + msg);
            c.put(t);
            o.put("content", c);
            o.put("isError", true);
            return o;
        } catch (Throwable e) { return new JSONObject(); }
    }

    @SuppressWarnings("unchecked")
    private interface UiCall<T> { T run(LauncherActivity a) throws Exception; }

    private static <T> T ui(UiCall<T> call) throws Exception {
        final LauncherActivity a = McpServer.activity();
        if (a == null) throw new IllegalStateException("启动器界面未存活：请先打开「直装分身」主界面（am start -n com.applauncher.dual/.LauncherActivity）");
        final UiCall<T> c = call;
        FutureTask<T> ft = new FutureTask<>(() -> c.run(a));
        a.runOnUiThread(ft);
        return ft.get(12, TimeUnit.SECONDS);
    }

    private static Context ctxOrActivity(Context ctx) {
        return ctx != null ? ctx : McpServer.activity();
    }

    // =====================================================================
    // UI 工具
    // =====================================================================

    private static JSONObject uiState() throws Exception {
        return ui(a -> {
            JSONObject o = new JSONObject();
            o.put("page", a.mcpPageName());
            o.put("configShown", a.mcpConfigShown());
            o.put("selectedCloneId", a.mcpSelectedCloneId());
            o.put("selectedUserId", a.mcpSelectedUserId());
            o.put("selectedPkg", a.mcpSelectedPkg() == null ? JSONObject.NULL : a.mcpSelectedPkg());
            o.put("busy", a.mcpBusyShown());
            o.put("launchOverlay", a.mcpLaunchOverlayShown());
            o.put("cloneCount", CloneStore.list(a).size());
            android.util.DisplayMetrics dm = a.getResources().getDisplayMetrics();
            o.put("screen", dm.widthPixels + "x" + dm.heightPixels);
            JSONObject m = new JSONObject();
            m.put("running", McpServer.get().isRunning());
            m.put("port", McpServer.get().port());
            o.put("mcp", m);
            return o;
        });
    }

    private static JSONObject uiOpenPage(JSONObject a) throws Exception {
        final String page = a.optString("page", "launch").toLowerCase(Locale.ROOT);
        final int idx;
        switch (page) {
            case "libs": case "1": idx = 1; break;
            case "lsp": case "2": idx = 2; break;
            case "settings": case "3": idx = 3; break;
            case "launch": case "launch_page": case "0": idx = 0; break;
            default: return err("未知页面: " + page + "（launch|libs|lsp|settings）");
        }
        ui(x -> { x.mcpShowPage(idx); return true; });
        return okText("{\"ok\":true,\"page\":\"" + page + "\"}");
    }

    private static JSONObject uiPress(JSONObject a) throws Exception {
        final String target = a.optString("target", "");
        int id;
        switch (target) {
            case "tab_launch": id = R.id.tab_launch; break;
            case "tab_libs": id = R.id.tab_libs; break;
            case "tab_lsp": id = R.id.tab_lsp; break;
            case "tab_settings": id = R.id.tab_settings; break;
            case "add_clone": id = R.id.btn_add_clone; break;
            case "cfg_back": id = R.id.btn_cfg_back; break;
            case "launch": case "btn_launch": id = R.id.btn_launch; break;
            case "inject_switch": case "row_inject": id = R.id.row_inject; break;
            case "lsp_switch": case "row_lsp_switch": id = R.id.row_lsp_switch; break;
            case "vloc_switch": case "row_vloc_switch": id = R.id.row_vloc_switch; break;
            case "row_dir_data": id = R.id.row_dir_data; break;
            case "row_dir_media": id = R.id.row_dir_media; break;
            case "row_dir_custom": id = R.id.row_dir_custom; break;
            case "row_delay": id = R.id.row_delay; break;
            case "row_load_mode": id = R.id.row_load_mode; break;
            case "row_stealth": id = R.id.row_stealth; break;
            case "row_about": id = R.id.row_about; break;
            case "row_log": id = R.id.row_log; break;
            case "row_vloc": id = R.id.row_vloc; break;
            case "row_clear_log": id = R.id.row_clear_log; break;
            default: return err("未知按钮: " + target);
        }
        boolean ok = ui(x -> x.mcpPerformClick(id));
        return okText("{\"ok\":" + ok + ",\"target\":\"" + target + "\"}");
    }

    private static JSONObject uiTap(JSONObject a) throws Exception {
        final float x = (float) a.optDouble("x", -1);
        final float y = (float) a.optDouble("y", -1);
        if (x < 0 || y < 0) return err("需要 x、y 像素坐标");
        ui(v -> { v.mcpTouch(x, y); return true; });
        return okText("{\"ok\":true,\"x\":" + x + ",\"y\":" + y + "}");
    }

    private static JSONObject uiScreenshot(JSONObject a) throws Exception {
        final double scale = Math.max(0.05, Math.min(1.0, a.optDouble("scale", 0.4)));
        final boolean save = a.optBoolean("save", true);
        final LauncherActivity act = McpServer.activity();
        if (act == null) return err("启动器界面未存活");
        final String[] b64 = new String[1];
        final String[] info = new String[1];
        ui(v -> {
            View decor = v.getWindow().getDecorView();
            int w = decor.getWidth(), h = decor.getHeight();
            if (w <= 0 || h <= 0) throw new IllegalStateException("界面尺寸为 0");
            Bitmap full = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(full);
            decor.draw(c);
            int sw = Math.max(1, (int) (w * scale)), sh = Math.max(1, (int) (h * scale));
            Bitmap small = Bitmap.createScaledBitmap(full, sw, sh, true);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            small.compress(Bitmap.CompressFormat.PNG, 100, bos);
            byte[] png = bos.toByteArray();
            b64[0] = android.util.Base64.encodeToString(png, android.util.Base64.NO_WRAP);
            info[0] = "{\"width\":" + sw + ",\"height\":" + sh + ",\"bytes\":" + png.length + "}";
            if (save) {
                File f = new File(v.getCacheDir(), "mcp_screenshot.png");
                try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(png); }
            }
            full.recycle();
            if (small != full) small.recycle();
            return true;
        });
        JSONObject o = new JSONObject();
        JSONArray c = new JSONArray();
        JSONObject t = new JSONObject();
        t.put("type", "text");
        t.put("text", "截图 " + info[0] + (save ? "，已保存到 cache/mcp_screenshot.png" : ""));
        c.put(t);
        JSONObject img = new JSONObject();
        img.put("type", "image");
        img.put("data", b64[0]);
        img.put("mimeType", "image/png");
        c.put(img);
        o.put("content", c);
        o.put("isError", false);
        return o;
    }

    private static JSONObject uiLayout() throws Exception {
        return ui(a -> {
            View decor = a.getWindow().getDecorView();
            JSONArray arr = new JSONArray();
            collectClickable(a, decor, arr);
            JSONObject o = new JSONObject();
            o.put("count", arr.length());
            o.put("elements", arr);
            return o;
        });
    }

    private static void collectClickable(android.app.Activity a, View v, JSONArray out) throws Exception {
        if (v == null || v.getVisibility() != View.VISIBLE) return;
        if (v.isClickable() || v instanceof android.widget.Button) {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            JSONObject o = new JSONObject();
            o.put("class", v.getClass().getSimpleName());
            try {
                if (v.getId() != View.NO_ID) o.put("id", a.getResources().getResourceEntryName(v.getId()));
            } catch (Throwable ignored) { }
            String txt = textOf(v);
            if (txt != null && !txt.isEmpty()) o.put("text", txt);
            o.put("x", loc[0]);
            o.put("y", loc[1]);
            o.put("w", v.getWidth());
            o.put("h", v.getHeight());
            o.put("cx", loc[0] + v.getWidth() / 2);
            o.put("cy", loc[1] + v.getHeight() / 2);
            out.put(o);
            return; // 不重复收集子节点
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectClickable(a, g.getChildAt(i), out);
        }
    }

    private static String textOf(View v) {
        if (v instanceof android.widget.TextView) {
            CharSequence cs = ((android.widget.TextView) v).getText();
            return cs == null ? null : cs.toString();
        }
        if (v instanceof android.view.ViewGroup) {
            StringBuilder sb = new StringBuilder();
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount() && i < 4; i++) {
                String t = textOf(g.getChildAt(i));
                if (t != null && !t.trim().isEmpty()) {
                    if (sb.length() > 0) sb.append(" | ");
                    sb.append(t.trim());
                }
            }
            return sb.toString();
        }
        return null;
    }

    // =====================================================================
    // 应用列表 / 分身
    // =====================================================================

    private static JSONObject appList(JSONObject a, Context ctx) throws Exception {
        String filter = a.optString("filter", "").toLowerCase(Locale.ROOT);
        boolean clonesOnly = a.optBoolean("clonesOnly", false);
        int limit = Math.max(1, Math.min(2000, a.optInt("limit", 200)));
        List<InstalledAppScanner.Entry> all = InstalledAppScanner.scan(ctx);
        JSONArray arr = new JSONArray();
        for (InstalledAppScanner.Entry e : all) {
            if (e == null || e.pkg == null) continue;
            int cc = CloneStore.countForPkg(ctx, e.pkg);
            if (clonesOnly && cc == 0) continue;
            if (!filter.isEmpty()) {
                String lb = e.label == null ? "" : e.label.toLowerCase(Locale.ROOT);
                if (!e.pkg.toLowerCase(Locale.ROOT).contains(filter) && !lb.contains(filter)) continue;
            }
            JSONObject o = new JSONObject();
            o.put("pkg", e.pkg);
            o.put("label", e.label == null ? "" : e.label);
            if (e.versionName != null) o.put("versionName", e.versionName);
            o.put("system", e.system);
            o.put("cloneCount", cc);
            arr.put(o);
            if (arr.length() >= limit) break;
        }
        JSONObject res = new JSONObject();
        res.put("total", arr.length());
        res.put("apps", arr);
        return okText(res.toString());
    }

    private static String displayNameOf(List<CloneStore.Clone> all, CloneStore.Clone target) {
        int total = 0;
        for (CloneStore.Clone c : all) if (c.pkg.equals(target.pkg)) total++;
        String base = target.label == null ? target.pkg : target.label;
        if (total <= 1) return base;
        int idx = 1;
        for (CloneStore.Clone c : all) {
            if (c.id == target.id) break;
            if (c.pkg.equals(target.pkg)) idx++;
        }
        return base + "(" + idx + ")";
    }

    private static CloneStore.Clone findClone(Context ctx, JSONObject a) {
        List<CloneStore.Clone> all = CloneStore.list(ctx);
        if (a.has("id") && !a.isNull("id")) {
            int id = a.optInt("id", -1);
            for (CloneStore.Clone c : all) if (c.id == id) return c;
            throw new IllegalArgumentException("没有 id=" + id + " 的分身");
        }
        if (a.has("userId") && !a.isNull("userId")) {
            int uid = a.optInt("userId", -1);
            for (CloneStore.Clone c : all) if (c.userId == uid) return c;
            throw new IllegalArgumentException("没有 userId=" + uid + " 的分身");
        }
        if (a.has("pkg") && !a.isNull("pkg")) {
            String pkg = a.optString("pkg", "");
            for (CloneStore.Clone c : all) if (pkg.equals(c.pkg)) return c;
            throw new IllegalArgumentException("没有 pkg=" + pkg + " 的分身");
        }
        throw new IllegalArgumentException("需要 id / userId / pkg 之一来定位分身");
    }

    private static JSONObject cloneJson(Context ctx, List<CloneStore.Clone> all, CloneStore.Clone c) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", c.id);
        o.put("userId", c.userId);
        o.put("pkg", c.pkg);
        o.put("label", c.label == null ? "" : c.label);
        o.put("name", displayNameOf(all, c));
        o.put("inject", CloneCfg.inject(ctx, c.userId));
        o.put("lsp", CloneCfg.lsp(ctx, c.userId));
        o.put("vloc", CloneCfg.vloc(ctx, c.userId));
        JSONArray pids = new JSONArray();
        for (int pid : MemTools.pidsOfPackage(c.pkg)) pids.put(pid);
        o.put("pids", pids);
        return o;
    }

    private static JSONObject cloneList(Context ctx) throws Exception {
        List<CloneStore.Clone> all = CloneStore.list(ctx);
        JSONArray arr = new JSONArray();
        for (CloneStore.Clone c : all) arr.put(cloneJson(ctx, all, c));
        JSONObject o = new JSONObject();
        o.put("count", arr.length());
        o.put("clones", arr);
        return okText(o.toString());
    }

    private static JSONObject cloneOpenConfig(JSONObject a, final Context ctx) throws Exception {
        final CloneStore.Clone c = findClone(ctx, a);
        ui(v -> { v.mcpOpenConfig(c); return true; });
        List<CloneStore.Clone> all = CloneStore.list(ctx);
        return okText("{\"ok\":true,\"clone\":" + cloneJson(ctx, all, c) + "}");
    }

    private static JSONObject cloneCloseConfig() throws Exception {
        ui(v -> { v.mcpCloseConfig(); return true; });
        return okText("{\"ok\":true}");
    }

    private static JSONObject cloneSetCfg(JSONObject a, final Context ctx) throws Exception {
        final CloneStore.Clone c = findClone(ctx, a);
        final Boolean inject = a.has("inject") ? a.optBoolean("inject") : null;
        final Boolean lsp = a.has("lsp") ? a.optBoolean("lsp") : null;
        final Boolean vloc = a.has("vloc") ? a.optBoolean("vloc") : null;
        if (inject == null && lsp == null && vloc == null) return err("inject/lsp/vloc 至少给一个");
        boolean ok = ui(v -> v.mcpSetCloneCfg(c.userId, inject, lsp, vloc));
        if (!ok) return err("找不到分身 user" + c.userId);
        List<CloneStore.Clone> all = CloneStore.list(ctx);
        return okText("{\"ok\":true,\"clone\":" + cloneJson(ctx, all, c) + "}");
    }

    private static JSONObject cloneAdd(JSONObject a, final Context ctx) throws Exception {
        final String pkg = a.optString("pkg", "");
        if (pkg.isEmpty()) return err("需要 pkg");
        final int count = Math.max(1, Math.min(CloneStore.MAX_PER_PKG, a.optInt("count", 1)));
        final int existing = CloneStore.countForPkg(ctx, pkg);
        if (existing + count > CloneStore.MAX_PER_PKG) {
            return err("超出999上限：该应用已有 " + existing + " 个分身，最多还能再创建 "
                    + Math.max(0, CloneStore.MAX_PER_PKG - existing) + " 个");
        }
        String label = a.optString("label", "");
        if (label.isEmpty()) {
            try {
                CharSequence cs = ctx.getPackageManager().getApplicationLabel(ctx.getPackageManager().getApplicationInfo(pkg, 0));
                label = cs == null ? pkg : cs.toString();
            } catch (Throwable t) { label = pkg; }
        }
        final String flabel = label;
        int before = CloneStore.countForPkg(ctx, pkg);
        ui(v -> { v.mcpCreateClones(pkg, flabel, count); return true; });
        long deadline = System.currentTimeMillis() + 90000;
        while (System.currentTimeMillis() < deadline) {
            if (CloneStore.countForPkg(ctx, pkg) >= before + count) break;
            Thread.sleep(400);
        }
        int after = CloneStore.countForPkg(ctx, pkg);
        ui(v -> { v.mcpRefreshAll(); return true; });
        List<CloneStore.Clone> all = CloneStore.list(ctx);
        JSONArray arr = new JSONArray();
        for (CloneStore.Clone c : all) if (pkg.equals(c.pkg)) arr.put(cloneJson(ctx, all, c));
        JSONObject o = new JSONObject();
        o.put("ok", after - before >= count);
        o.put("requested", count);
        o.put("created", after - before);
        o.put("totalForPkg", after);
        o.put("clones", arr);
        return okText(o.toString());
    }

    private static JSONObject cloneDelete(JSONObject a, final Context ctx) throws Exception {
        final CloneStore.Clone c = findClone(ctx, a);
        boolean ok = CloneStore.removeClone(ctx, c.id);
        ui(v -> { v.mcpRefreshAll(); return true; });
        return okText("{\"ok\":" + ok + ",\"deleted\":{\"id\":" + c.id + ",\"userId\":" + c.userId + ",\"pkg\":\"" + c.pkg + "\"}}");
    }

    private static JSONObject cloneLaunch(JSONObject a, final Context ctx) throws Exception {
        final CloneStore.Clone c = findClone(ctx, a);
        final int waitMs = Math.max(2000, Math.min(60000, a.optInt("waitMs", 12000)));
        ui(v -> { v.mcpOpenConfig(c); return true; });
        // 记录启动前已有 pid，启动后新增且 cmdline 匹配该包的就是这个分身的进程
        Set<Integer> beforePids = new HashSet<>(MemTools.pidsOfPackage(c.pkg));
        long t0 = System.currentTimeMillis();
        ui(v -> { v.mcpLaunch(true); return true; });
        int newPid = -1;
        long deadline = System.currentTimeMillis() + waitMs;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(250);
            for (int pid : MemTools.pidsOfPackage(c.pkg)) {
                if (!beforePids.contains(pid)) { newPid = pid; break; }
            }
            if (newPid > 0) break;
        }
        boolean alive = false;
        if (newPid > 0) {
            Thread.sleep(1200);
            alive = MemTools.isPidAlive(newPid);
        }
        JSONObject o = new JSONObject();
        o.put("ok", newPid > 0 && alive);
        o.put("pid", newPid);
        o.put("alive", alive);
        o.put("elapsedMs", System.currentTimeMillis() - t0);
        try { o.put("logTail", logTailText(ctx, 25, null, "log")); } catch (Throwable ignored) { }
        return okText(o.toString());
    }

    // =====================================================================
    // 设置 / prefs
    // =====================================================================

    private static Object prefToJson(Object v) {
        if (v == null) return JSONObject.NULL;
        if (v instanceof Boolean || v instanceof Integer || v instanceof Long || v instanceof Float
                || v instanceof Double || v instanceof String) return v;
        return String.valueOf(v);
    }

    private static JSONObject prefsMap(Context ctx) throws Exception {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Map<String, ?> all = sp.getAll();
        List<String> keys = new ArrayList<>(all.keySet());
        Collections.sort(keys);
        JSONObject o = new JSONObject();
        for (String k : keys) o.put(k, prefToJson(all.get(k)));
        return o;
    }

    private static JSONObject prefsAll(Context ctx) throws Exception {
        return okText(prefsMap(ctx).toString(2));
    }

    private static JSONObject prefsGet(JSONObject a, Context ctx) throws Exception {
        String key = a.optString("key", "");
        if (key.isEmpty()) return err("需要 key");
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!sp.contains(key)) {
            JSONObject o = new JSONObject();
            o.put("key", key);
            o.put("exists", false);
            return okText(o.toString());
        }
        JSONObject o = new JSONObject();
        o.put("key", key);
        o.put("exists", true);
        o.put("value", prefToJson(sp.getAll().get(key)));
        return okText(o.toString());
    }

    private static String settingDesc(String key) {
        switch (key) {
            case "ext_media_dir": return "数据目录：false=沙盒(files/clones) true=Android/media";
            case "ext_media_custom_path": return "自定义数据根目录路径";
            case "inject_delay_ms": return "启动后延迟多少毫秒注入动态库 (0~30000)";
            case "so_load_mode": return "多库加载顺序：par=同时加载 seq=顺序 chain=成功后再下一个";
            case "tencent_warn": return "启动前腾讯系风险提示开关";
            case "vloc_enabled": return "模拟定位总开关";
            case "vloc_lat_bits": return "模拟定位纬度（double 位模式）";
            case "vloc_lng_bits": return "模拟定位经度（double 位模式）";
            case "vs_enabled": return "四路径虚拟存储隔离开关（data/obb/media/data/data）";
            case "mcp_enabled": return "内置 MCP 服务开关";
            case "mcp_port": return "内置 MCP 服务端口";
            case "inject_enabled": return "老版本全局动态库开关（新分身用 cfg_inject_<uid>）";
            case "lsp_enabled": return "老版本全局 LSP 开关（新分身用 cfg_lsp_<uid>）";
            case "vloc_enabled_old": return "";
            default: return "";
        }
    }

    private static JSONObject settingsGet(Context ctx) throws Exception {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        JSONArray items = new JSONArray();
        String[] keys = {"ext_media_dir", "ext_media_custom_path", "inject_delay_ms", "so_load_mode",
                "tencent_warn", "vloc_enabled", "vs_enabled", "mcp_enabled", "mcp_port",
                "inject_enabled", "lsp_enabled"};
        for (String k : keys) {
            JSONObject it = new JSONObject();
            it.put("key", k);
            it.put("desc", settingDesc(k));
            it.put("exists", sp.contains(k));
            it.put("value", prefToJson(sp.getAll().get(k)));
            items.put(it);
        }
        boolean vlocOn = sp.getBoolean("vloc_enabled", true);
        double lat = Double.longBitsToDouble(sp.getLong("vloc_lat_bits", Double.doubleToLongBits(0)));
        double lng = Double.longBitsToDouble(sp.getLong("vloc_lng_bits", Double.doubleToLongBits(0)));
        JSONObject o = new JSONObject();
        o.put("items", items);
        JSONObject loc = new JSONObject();
        loc.put("enabled", vlocOn);
        loc.put("lat", lat);
        loc.put("lng", lng);
        o.put("location", loc);
        o.put("mcp", mcpStatusJson(ctx));
        o.put("allPrefs", prefsMap(ctx));
        return okText(o.toString(2));
    }

    private static JSONObject prefsSet(JSONObject a, Context ctx, boolean setting) throws Exception {
        String key = a.optString("key", "");
        if (key.isEmpty()) return err("需要 key");
        String raw = a.has("value") ? String.valueOf(a.opt("value")) : null;
        if (raw == null) return err("需要 value");
        if (setting) {
            if ("so_load_mode".equals(key) && !("par".equals(raw) || "seq".equals(raw) || "chain".equals(raw))) {
                return err("so_load_mode 只能是 par/seq/chain");
            }
            if ("inject_delay_ms".equals(key)) {
                int v = Integer.parseInt(raw.trim());
                raw = String.valueOf(Math.max(0, Math.min(30000, v)));
            }
            if ("mcp_port".equals(key)) {
                int v = Integer.parseInt(raw.trim());
                if (v < 1024 || v > 65535) return err("mcp_port 必须在 1024~65535");
                raw = String.valueOf(v);
            }
        }
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = sp.edit();
        String type = a.optString("type", "").toLowerCase(Locale.ROOT);
        Object existing = sp.getAll().get(key);
        if (type.isEmpty()) {
            if (existing instanceof Boolean) type = "boolean";
            else if (existing instanceof Integer) type = "int";
            else if (existing instanceof Long) type = "long";
            else if (existing instanceof Float) type = "float";
            else if (existing instanceof String) type = "string";
            else if ("true".equalsIgnoreCase(raw) || "false".equalsIgnoreCase(raw)) type = "boolean";
            else if (raw.matches("[-+]?\\d+")) type = "int";
            else if (raw.matches("[-+]?\\d*\\.\\d+([eE][-+]?\\d+)?")) type = "float";
            else type = "string";
        }
        Object stored;
        switch (type) {
            case "boolean": case "bool": stored = "true".equalsIgnoreCase(raw) || "1".equals(raw); ed.putBoolean(key, (Boolean) stored); break;
            case "int": case "integer": stored = Integer.parseInt(raw.trim()); ed.putInt(key, (Integer) stored); break;
            case "long": stored = Long.parseLong(raw.trim()); ed.putLong(key, (Long) stored); break;
            case "float": stored = Float.parseFloat(raw.trim()); ed.putFloat(key, (Float) stored); break;
            default: stored = raw; ed.putString(key, raw); break;
        }
        ed.commit();
        App.log("McpTools: prefs_set " + key + "=" + stored + " (" + type + ")");
        // 联动：MCP 开关/端口
        if (McpServer.K_ENABLED.equals(key) || McpServer.K_PORT.equals(key)) {
            if (McpServer.K_ENABLED.equals(key) && Boolean.TRUE.equals(stored) && !sp.contains(McpServer.K_PORT)) {
                sp.edit().putInt(McpServer.K_PORT, McpServer.DEF_PORT).commit();
            }
            McpServer.syncFromPrefs(ctx);
        }
        try { ui(v -> { v.mcpRefreshSettings(); v.mcpRefreshAll(); return true; }); } catch (Throwable ignored) { }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("key", key);
        o.put("value", prefToJson(stored));
        o.put("type", type);
        return okText(o.toString());
    }

    private static JSONObject prefsRemove(JSONObject a, Context ctx) throws Exception {
        String key = a.optString("key", "");
        if (key.isEmpty()) return err("需要 key");
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit().remove(key).commit();
        if (McpServer.K_ENABLED.equals(key) || McpServer.K_PORT.equals(key)) McpServer.syncFromPrefs(ctx);
        return okText("{\"ok\":true,\"removed\":\"" + key + "\"}");
    }

    // =====================================================================
    // MCP 状态 / 日志
    // =====================================================================

    private static JSONObject mcpStatusJson(Context ctx) throws Exception {
        toolList();
        JSONObject m = new JSONObject();
        m.put("running", McpServer.get().isRunning());
        m.put("port", McpServer.get().port());
        m.put("enabledPref", ctx == null ? false : ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(McpServer.K_ENABLED, false));
        m.put("version", McpServer.VERSION);
        m.put("tools", TOOL_COUNT);
        return m;
    }

    private static JSONObject mcpStatus(Context ctx) throws Exception {
        return okText(mcpStatusJson(ctx).toString(2));
    }

    private static JSONObject mcpStart(JSONObject a, Context ctx) throws Exception {
        int port = a.optInt("port", ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(McpServer.K_PORT, McpServer.DEF_PORT));
        if (port < 1024 || port > 65535) return err("端口需在 1024~65535");
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit().putBoolean(McpServer.K_ENABLED, true).putInt(McpServer.K_PORT, port).commit();
        McpServer.syncFromPrefs(ctx);
        McpServer s = McpServer.get();
        if (!s.isRunning()) return err("MCP 启动失败，端口 " + port + " 可能被占用");
        return okText("{\"ok\":true,\"running\":true,\"port\":" + s.port() + "}");
    }

    private static String logTailText(Context ctx, int lines, String filter, String source) throws Exception {
        File f;
        if ("inject".equalsIgnoreCase(source)) {
            f = new File(ctx.getFilesDir(), "inject.log");
        } else {
            f = LogStore.currentLogTxt(ctx);
            if (f == null || !f.exists()) f = new File(LogStore.dir(ctx), "log.txt");
        }
        if (!f.exists()) return "(日志文件不存在: " + f.getAbsolutePath() + ")";
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            long len = raf.length();
            int take = (int) Math.min(len, 768 * 1024L);
            long start = len - take;
            raf.seek(start);
            byte[] buf = new byte[take];
            int off = 0;
            while (off < take) {
                int n = raf.read(buf, off, take - off);
                if (n < 0) break;
                off += n;
            }
            String text = new String(buf, 0, off, "UTF-8");
            if (start > 0) {
                int nl = text.indexOf('\n');
                if (nl >= 0) text = text.substring(nl + 1);
            }
            String[] all = text.split("\r?\n");
            StringBuilder sb = new StringBuilder();
            int cnt = 0;
            for (int i = all.length - 1; i >= 0 && cnt < lines; i--) {
                String l = all[i];
                if (filter != null && !filter.isEmpty() && !l.contains(filter)) continue;
                if (sb.length() > 0) sb.insert(0, "\n");
                sb.insert(0, l);
                cnt++;
            }
            return sb.toString();
        } finally { raf.close(); }
    }

    private static JSONObject logTail(JSONObject a, Context ctx) throws Exception {
        int lines = Math.max(1, Math.min(2000, a.optInt("lines", 120)));
        String filter = a.optString("filter", "");
        String source = a.optString("source", "log");
        return okText(logTailText(ctx, lines, filter, source));
    }

    private static JSONObject logClear(Context ctx) throws Exception {
        int n = 0;
        File dir = LogStore.dir(ctx);
        File[] fs = dir.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile() && f.length() > 0) {
                    try (FileOutputStream fos = new FileOutputStream(f, false)) { fos.write(new byte[0]); n++; }
                }
            }
        }
        File inj = new File(ctx.getFilesDir(), "inject.log");
        if (inj.exists() && inj.length() > 0) {
            try (FileOutputStream fos = new FileOutputStream(inj, false)) { fos.write(new byte[0]); n++; }
        }
        return okText("{\"ok\":true,\"clearedFiles\":" + n + "}");
    }

    // =====================================================================
    // 内存审计工具
    // =====================================================================

    private static int resolvePid(JSONObject a, Context ctx) {
        if (a.has("pid") && !a.isNull("pid")) {
            int pid = a.optInt("pid", -1);
            if (pid <= 0) throw new IllegalArgumentException("pid 无效");
            if (!MemTools.isPidAlive(pid)) throw new IllegalArgumentException("进程 pid=" + pid + " 不存在（可能已退出）");
            return pid;
        }
        if (a.has("pkg") && !a.isNull("pkg")) {
            String pkg = a.optString("pkg", "");
            List<Integer> pids = MemTools.pidsOfPackage(pkg);
            if (pids.isEmpty()) throw new IllegalArgumentException("包 " + pkg + " 当前没有运行中的进程（先 clone_launch 启动它并保持后台运行）");
            for (int pid : pids) {
                String c = MemTools.cmdlineOf(pid);
                if (pkg.equals(c)) return pid;
            }
            return pids.get(0);
        }
        throw new IllegalArgumentException("需要 pid 或 pkg");
    }

    private static JSONObject memProcesses(JSONObject a) throws Exception {
        String filter = a.optString("filter", "").toLowerCase(Locale.ROOT);
        String host = McpServer.activity() != null ? McpServer.activity().getPackageName() : "com.applauncher.dual";
        int self = android.os.Process.myPid();
        JSONArray arr = new JSONArray();
        for (int pid : MemTools.allPids()) {
            String cmd = MemTools.cmdlineOf(pid);
            if (cmd == null || cmd.isEmpty()) continue;
            if (!filter.isEmpty() && !cmd.toLowerCase(Locale.ROOT).contains(filter)) continue;
            JSONObject o = new JSONObject();
            o.put("pid", pid);
            o.put("cmd", cmd.trim());
            o.put("self", pid == self);
            o.put("samePackage", cmd.startsWith(host));
            arr.put(o);
            if (arr.length() >= 300) break;
        }
        JSONObject res = new JSONObject();
        res.put("count", arr.length());
        res.put("processes", arr);
        return okText(res.toString());
    }

    private static JSONObject memMaps(JSONObject a, MemTools mem) throws Exception {
        int pid = resolvePid(a, McpServer.activity());
        String filter = a.optString("filter", "").toLowerCase(Locale.ROOT);
        String perms = a.optString("perms", "");
        int limit = Math.max(1, Math.min(5000, a.optInt("limit", 500)));
        List<MemTools.Region> maps = MemTools.readMaps(pid);
        JSONArray arr = new JSONArray();
        long totalBytes = 0;
        for (MemTools.Region r : maps) {
            if (!perms.isEmpty()) {
                boolean ok = true;
                for (char ch : perms.toCharArray()) if (r.perms.indexOf(ch) < 0) { ok = false; break; }
                if (!ok) continue;
            }
            if (!filter.isEmpty()) {
                String rp = r.path == null ? "" : r.path.toLowerCase(Locale.ROOT);
                if ("anon".equals(filter) || "anonymous".equals(filter)) {
                    if (!(rp.isEmpty() || rp.startsWith("["))) continue;
                } else if (!rp.contains(filter)) continue;
            }
            totalBytes += r.size();
            if (arr.length() < limit) arr.put(MemTools.regionJson(r, true));
        }
        JSONObject o = new JSONObject();
        o.put("pid", pid);
        o.put("cmd", MemTools.cmdlineOf(pid));
        o.put("regionsTotal", maps.size());
        o.put("matched", arr.length());
        o.put("matchedBytes", totalBytes);
        o.put("regions", arr);
        return okText(o.toString());
    }

    private static JSONObject memModules(JSONObject a, MemTools mem) throws Exception {
        int pid = resolvePid(a, McpServer.activity());
        String filter = a.optString("filter", "").toLowerCase(Locale.ROOT);
        List<MemTools.Region> maps = MemTools.readMaps(pid);
        java.util.LinkedHashMap<String, long[]> agg = new java.util.LinkedHashMap<>(); // path -> {base,end,size,exec}
        for (MemTools.Region r : maps) {
            if (r.path == null || r.path.isEmpty() || !r.path.startsWith("/")) continue;
            if (!r.readable()) continue;
            String p = r.path;
            if (!filter.isEmpty() && !p.toLowerCase(Locale.ROOT).contains(filter)) continue;
            String key = p.endsWith(" (deleted)") ? p : p;
            long[] v = agg.get(key);
            boolean exec = r.perms.indexOf('x') >= 0;
            if (v == null) {
                agg.put(key, new long[]{r.start, r.end, r.size(), exec ? 1 : 0});
            } else {
                if (r.start < v[0]) v[0] = r.start;
                if (r.end > v[1]) v[1] = r.end;
                v[2] += r.size();
                if (exec) v[3] = 1;
            }
        }
        List<Map.Entry<String, long[]>> list = new ArrayList<>(agg.entrySet());
        Collections.sort(list, (x, y) -> Long.compare(x.getValue()[0], y.getValue()[0]));
        JSONArray arr = new JSONArray();
        for (Map.Entry<String, long[]> e : list) {
            long[] v = e.getValue();
            JSONObject o = new JSONObject();
            o.put("module", e.getKey());
            o.put("base", MemTools.hex(v[0]));
            o.put("end", MemTools.hex(v[1]));
            o.put("span", v[1] - v[0]);
            o.put("mappedBytes", v[2]);
            o.put("exec", v[3] == 1);
            arr.put(o);
        }
        JSONObject o = new JSONObject();
        o.put("pid", pid);
        o.put("count", arr.length());
        o.put("modules", arr);
        return okText(o.toString());
    }

    private static JSONObject memRead(JSONObject a) throws Exception {
        final Context ctx = McpServer.activity();
        if (ctx == null) return err("启动器界面未存活");
        int pid = resolvePid(a, ctx);
        long addr = MemTools.parseAddr(a.optString("addr", "0"));
        int size = Math.max(1, Math.min(65536, a.optInt("size", 256)));
        long t0 = System.currentTimeMillis();
        byte[] b = MemTools.readBytes(pid, addr, size);
        JSONObject o = new JSONObject();
        o.put("pid", pid);
        o.put("addr", MemTools.hex(addr));
        o.put("requested", size);
        o.put("read", b.length);
        o.put("hex", MemTools.bytesToHex(b));
        o.put("ascii", MemTools.asciiPreview(b));
        o.put("elapsedMs", System.currentTimeMillis() - t0);
        if (b.length == 0) o.put("error", "读不到（地址未映射、不可读，或进程已退出）");
        return okText(o.toString());
    }

    private static JSONObject memWrite(JSONObject a) throws Exception {
        final Context ctx = McpServer.activity();
        if (ctx == null) return err("启动器界面未存活");
        int pid = resolvePid(a, ctx);
        long addr = MemTools.parseAddr(a.optString("addr", "0"));
        byte[] data;
        String type = a.optString("type", "");
        if (!type.isEmpty() && a.has("value")) {
            data = MemTools.encode(type, a.optString("value", ""));
        } else {
            String format = a.optString("format", "hex").toLowerCase(Locale.ROOT);
            String raw = a.optString("data", "");
            if (raw.isEmpty()) return err("需要 data（或 type+value）");
            switch (format) {
                case "base64": data = android.util.Base64.decode(raw, android.util.Base64.DEFAULT); break;
                case "utf8": case "text": data = raw.getBytes(java.nio.charset.StandardCharsets.UTF_8); break;
                case "int32": { byte[] d = new byte[4]; MemTools.putLe(d, 0, MemTools.parseLong(raw), 4); data = d; break; }
                case "int64": { byte[] d = new byte[8]; MemTools.putLe(d, 0, MemTools.parseLong(raw), 8); data = d; break; }
                case "int16": { byte[] d = new byte[2]; MemTools.putLe(d, 0, MemTools.parseLong(raw), 2); data = d; break; }
                case "byte": data = new byte[]{(byte) MemTools.parseLong(raw)}; break;
                case "float": { byte[] d = new byte[4]; MemTools.putLe(d, 0, Float.floatToRawIntBits(Float.parseFloat(raw.trim())), 4); data = d; break; }
                case "double": { byte[] d = new byte[8]; MemTools.putLe(d, 0, Double.doubleToRawLongBits(Double.parseDouble(raw.trim())), 8); data = d; break; }
                default: data = MemTools.hexToBytes(raw); break;
            }
        }
        if (data.length == 0) return err("写入数据为空");
        if (data.length > 65536) return err("单次最多写入 65536 字节");
        int written = MemTools.writeBytes(pid, addr, data);
        byte[] back = MemTools.readBytes(pid, addr, written);
        JSONObject o = new JSONObject();
        o.put("ok", back.length == written && java.util.Arrays.equals(back, data));
        o.put("pid", pid);
        o.put("addr", MemTools.hex(addr));
        o.put("written", written);
        o.put("wroteHex", MemTools.bytesToHex(data));
        o.put("readBackHex", MemTools.bytesToHex(back));
        return okText(o.toString());
    }

    private static JSONObject memReadValue(JSONObject a) throws Exception {
        final Context ctx = McpServer.activity();
        if (ctx == null) return err("启动器界面未存活");
        int pid = resolvePid(a, ctx);
        long addr = MemTools.parseAddr(a.optString("addr", "0"));
        String type = MemTools.normalizeType(a.optString("type", "int32"));
        int len = a.optInt("len", 64);
        Object v;
        if ("hex".equals(type)) {
            byte[] b = MemTools.readBytes(pid, addr, Math.max(1, Math.min(4096, len)));
            v = MemTools.bytesToHex(b);
        } else {
            v = MemTools.readValue(pid, addr, type, len);
        }
        JSONObject o = new JSONObject();
        o.put("pid", pid);
        o.put("addr", MemTools.hex(addr));
        o.put("type", type);
        o.put("value", v);
        return okText(o.toString());
    }

    private static JSONObject memWriteValue(JSONObject a) throws Exception {
        final Context ctx = McpServer.activity();
        if (ctx == null) return err("启动器界面未存活");
        int pid = resolvePid(a, ctx);
        long addr = MemTools.parseAddr(a.optString("addr", "0"));
        String type = MemTools.normalizeType(a.optString("type", "int32"));
        String val = a.optString("value", "");
        byte[] data = MemTools.encode(type, val);
        int n = MemTools.writeBytes(pid, addr, data);
        Object back;
        if ("string".equals(type)) {
            back = MemTools.readValue(pid, addr, "string", Math.max(1, data.length));
        } else if ("hex".equals(type)) {
            back = MemTools.bytesToHex(MemTools.readBytes(pid, addr, data.length));
        } else {
            back = MemTools.readValue(pid, addr, type, 0);
        }
        JSONObject o = new JSONObject();
        o.put("pid", pid);
        o.put("addr", MemTools.hex(addr));
        o.put("type", type);
        o.put("written", n);
        o.put("value", back);
        o.put("ok", n == data.length);
        return okText(o.toString());
    }

    private static JSONObject memSearch(JSONObject a, MemTools mem) throws Exception {
        final Context ctx = McpServer.activity();
        if (ctx == null) return err("启动器界面未存活");
        int pid = resolvePid(a, ctx);
        String type = MemTools.normalizeType(a.optString("type", "int32"));
        String value = a.optString("value", "");
        if (value.isEmpty()) return err("需要 value");
        int alignOverride = a.optInt("align", 0);
        MemTools.Pattern pat = MemTools.makePattern(type, value, alignOverride);
        long rangeStart = 0, rangeEnd = 0;
        String range = a.optString("range", "");
        if (!range.isEmpty()) {
            String[] parts = range.split("-");
            rangeStart = MemTools.parseAddr(parts[0].trim());
            rangeEnd = parts.length > 1 ? MemTools.parseAddr(parts[1].trim()) : 0;
        }
        String pathFilter = a.optString("path", "");
        String perms = a.optString("perms", "");
        long maxMb = Math.max(1, Math.min(4096, a.optLong("maxMb", 256)));
        int limit = Math.max(1, Math.min(5000, a.optInt("limit", 200)));
        MemTools.ScanResult r = mem.scan(pid, pat, rangeStart, rangeEnd, pathFilter, perms, maxMb * 1024L * 1024L, limit);
        MemTools.Session s = new MemTools.Session();
        s.id = mem.newSessionId();
        s.pid = pid;
        s.type = type;
        s.align = pat.align;
        s.createdAt = System.currentTimeMillis();
        JSONArray matches = new JSONArray();
        for (long addr : r.addrs) {
            Object v = MemTools.snapshotValue(pid, addr, type);
            if (v == null) v = MemTools.decode(type, pat.bytes);
            s.values.put(addr, v);
            JSONObject m = new JSONObject();
            m.put("addr", MemTools.hex(addr));
            m.put("value", v);
            matches.put(m);
        }
        mem.putSession(s);
        JSONObject o = new JSONObject();
        o.put("sessionId", s.id);
        o.put("pid", pid);
        o.put("type", type);
        o.put("count", matches.length());
        o.put("truncated", r.truncated);
        o.put("scannedMB", String.format(Locale.US, "%.1f", r.scannedBytes / 1048576.0));
        o.put("regions", r.scannedRegions);
        o.put("elapsedMs", r.elapsedMs);
        o.put("matches", matches);
        return okText(o.toString());
    }

    private static boolean valueEquals(Object a, Object b) {
        if (a == null || b == null) return false;
        if (a instanceof Number && b instanceof Number) {
            return Double.compare(((Number) a).doubleValue(), ((Number) b).doubleValue()) == 0;
        }
        return String.valueOf(a).equalsIgnoreCase(String.valueOf(b));
    }

    private static double valueAsDouble(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        try { return Double.parseDouble(String.valueOf(o).trim()); } catch (Throwable t) { return Double.NaN; }
    }

    private static JSONObject memRefine(JSONObject a, MemTools mem) throws Exception {
        final Context ctx = McpServer.activity();
        if (ctx == null) return err("启动器界面未存活");
        String sid = a.optString("sessionId", "");
        MemTools.Session s = mem.getSession(sid);
        if (s == null) return err("会话不存在或已关闭: " + sid + "（会话最多保留 8 个，重新 mem_search 即可）");
        if (!MemTools.isPidAlive(s.pid)) return err("目标进程 pid=" + s.pid + " 已退出");
        String op = a.optString("op", "").toLowerCase(Locale.ROOT);
        String type = s.type;
        Object target = null;
        if (a.has("value") && !a.isNull("value")) {
            String raw = a.optString("value", "");
            switch (type) {
                case "byte": case "int16": case "int32": case "int64":
                    target = MemTools.parseLong(raw);
                    if ("int32".equals(type) || "int16".equals(type) || "byte".equals(type)) {
                        // 统一成 double 比较数值大小
                        target = ((Number) target).doubleValue();
                    }
                    break;
                case "float": case "double": target = Double.parseDouble(raw.trim()); break;
                case "hex": target = MemTools.bytesToHex(MemTools.hexToBytes(raw)); break;
                default: target = raw; break;
            }
        }
        if (("eq".equals(op) || "ne".equals(op) || "gt".equals(op) || "lt".equals(op)) && target == null) {
            return err("op=" + op + " 需要 value");
        }
        java.util.LinkedHashMap<Long, Object> next = new java.util.LinkedHashMap<>();
        int readFail = 0;
        for (Map.Entry<Long, Object> e : s.values.entrySet()) {
            long addr = e.getKey();
            Object prev = e.getValue();
            Object cur = MemTools.snapshotValue(s.pid, addr, type);
            if (cur == null) { readFail++; continue; }
            boolean keep = false;
            switch (op) {
                case "changed": keep = !valueEquals(cur, prev); break;
                case "unchanged": keep = valueEquals(cur, prev); break;
                case "eq": keep = valueEquals(cur, target); break;
                case "ne": keep = !valueEquals(cur, target); break;
                case "gt": keep = valueAsDouble(cur) > valueAsDouble(target); break;
                case "lt": keep = valueAsDouble(cur) < valueAsDouble(target); break;
                case "increased": keep = valueAsDouble(cur) > valueAsDouble(prev); break;
                case "decreased": keep = valueAsDouble(cur) < valueAsDouble(prev); break;
                default: return err("未知 op: " + op + "（changed|unchanged|eq|ne|gt|lt|increased|decreased）");
            }
            if (keep) next.put(addr, cur);
        }
        s.values = next;
        JSONArray matches = new JSONArray();
        int i = 0;
        for (Map.Entry<Long, Object> e : next.entrySet()) {
            if (i++ >= 500) break;
            JSONObject m = new JSONObject();
            m.put("addr", MemTools.hex(e.getKey()));
            m.put("value", e.getValue());
            matches.put(m);
        }
        JSONObject o = new JSONObject();
        o.put("sessionId", s.id);
        o.put("pid", s.pid);
        o.put("type", type);
        o.put("op", op);
        o.put("count", next.size());
        o.put("readFail", readFail);
        o.put("matches", matches);
        return okText(o.toString());
    }

    private static JSONObject memSessionClose(JSONObject a, MemTools mem) throws Exception {
        String sid = a.optString("sessionId", "");
        mem.closeSession(sid);
        return okText("{\"ok\":true,\"closed\":\"" + sid + "\"}");
    }
}