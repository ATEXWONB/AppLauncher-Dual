package com.applauncher.dual;

import android.content.Context;
import android.content.SharedPreferences;

import com.carlos.common.App;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 内置 MCP (Model Context Protocol) HTTP 服务（Streamable HTTP, JSON-RPC 2.0）。
 *
 * 开关与端口放在 SharedPreferences "launcher_prefs": mcp_enabled(默认 false) / mcp_port(默认 19830)。
 * 端点：POST http://<设备IP>:<port>/mcp  （GET / 返回健康信息文本）
 * 支持方法：initialize / notifications/initialized / ping / tools/list / tools/call
 *
 * 工具由 {@link McpTools} 提供（界面按钮、分身、应用列表、设置、日志、内存审计）。
 */
public final class McpServer {

    public static final String PREFS = "launcher_prefs";
    public static final String K_ENABLED = "mcp_enabled";
    public static final String K_PORT = "mcp_port";
    public static final int DEF_PORT = 19830;
    public static final String SERVER_NAME = "applauncher-dual-mcp";
    public static final String VERSION = "1.6.0";

    private static McpServer inst;

    private Context app;
    private ServerSocket server;
    private volatile boolean running = false;
    private volatile int port = DEF_PORT;
    private ExecutorService pool;
    private Thread acceptThread;
    private volatile WeakReference<LauncherActivity> actRef;
    private final MemTools mem = new MemTools();

    private McpServer() { }

    public static synchronized McpServer get() {
        if (inst == null) inst = new McpServer();
        return inst;
    }

    /** 启动器前台 Activity 挂上来，MCP 的 UI 工具靠它操作界面 */
    public static void attach(LauncherActivity a) {
        get().actRef = new WeakReference<>(a);
    }

    public static LauncherActivity activity() {
        McpServer s = get();
        WeakReference<LauncherActivity> r = s.actRef;
        LauncherActivity a = r == null ? null : r.get();
        if (a != null && (a.isDestroyed() || a.isFinishing())) return null;
        return a;
    }

    public boolean isRunning() { return running; }
    public int port() { return port; }

    /** 按 prefs 里的开关自动启动 / 停止（App 启动、设置里切换开关时调用） */
    public static void syncFromPrefs(Context c) {
        try {
            SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            boolean on = p.getBoolean(K_ENABLED, false);
            int port = p.getInt(K_PORT, DEF_PORT);
            if (port < 1024 || port > 65535) port = DEF_PORT;
            McpServer s = get();
            if (on) s.start(c, port);
            else s.stop();
        } catch (Throwable t) {
            App.log("McpServer.syncFromPrefs failed", t);
        }
    }

    public synchronized void start(Context c, int wantedPort) {
        if (running && port == wantedPort && server != null && !server.isClosed()) return;
        stopInternal();
        app = c.getApplicationContext();
        int p = wantedPort;
        ServerSocket ss = null;
        Exception last = null;
        for (int i = 0; i < 10; i++) {
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), p), 8);
                break;
            } catch (Exception e) {
                last = e;
                try { if (ss != null) ss.close(); } catch (Throwable ignored) { }
                ss = null;
                p++;
            }
        }
        if (ss == null) {
            App.log("McpServer: 启动失败，端口 " + wantedPort + " 起被占用: " + last);
            return;
        }
        server = ss;
        port = p;
        running = true;
        pool = Executors.newCachedThreadPool();
        acceptThread = new Thread(this::acceptLoop, "mcp-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        App.log("McpServer: 已启动 http://0.0.0.0:" + port + "/mcp");
        McpTools.onServerStarted();
    }

    public synchronized void stop() {
        if (!running && server == null) return;
        App.log("McpServer: 正在停止");
        stopInternal();
    }

    private void stopInternal() {
        running = false;
        try { if (server != null) server.close(); } catch (Throwable ignored) { }
        server = null;
        try { if (pool != null) pool.shutdownNow(); } catch (Throwable ignored) { }
        pool = null;
        acceptThread = null;
    }

    private void acceptLoop() {
        // 先给 accept 线程绑定一个超时，避免 stop 后残留
        while (running && server != null) {
            try {
                final Socket s = server.accept();
                s.setSoTimeout(15000);
                ExecutorService ex = pool;
                if (ex == null) { try { s.close(); } catch (Throwable ignored) { } break; }
                ex.execute(() -> handleSocket(s));
            } catch (Exception e) {
                if (!running) break;
                App.log("McpServer accept error: " + e);
                try { Thread.sleep(200); } catch (InterruptedException ie) { break; }
            }
        }
    }

    // ================= HTTP + JSON-RPC =================

    private void handleSocket(Socket s) {
        try {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            String head = readHead(in);
            if (head == null || head.isEmpty()) return;
            String[] lines = head.split("\r\n");
            String reqLine = lines.length > 0 ? lines[0] : "";
            String[] rp = reqLine.split(" ");
            String method = rp.length > 0 ? rp[0] : "";
            String path = rp.length > 1 ? rp[1] : "/";
            int contentLength = 0;
            for (String l : lines) {
                int c = l.indexOf(':');
                if (c > 0 && l.substring(0, c).trim().equalsIgnoreCase("Content-Length")) {
                    try { contentLength = Integer.parseInt(l.substring(c + 1).trim()); } catch (Throwable ignored) { }
                }
            }
            if (("OPTIONS".equalsIgnoreCase(method))) {
                writeHttp(out, 204, "application/json", new byte[0]);
                return;
            }
            if ("GET".equalsIgnoreCase(method)) {
                byte[] b = healthJson().toString(2).getBytes(StandardCharsets.UTF_8);
                writeHttp(out, 200, "application/json; charset=utf-8", b);
                return;
            }
            if (contentLength < 0 || contentLength > 16 * 1024 * 1024) contentLength = 0;
            byte[] body = readN(in, contentLength);
            String bodyText = new String(body, StandardCharsets.UTF_8);
            if (bodyText.trim().isEmpty()) {
                writeHttp(out, 400, "application/json", "{\"error\":\"empty body\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String respText = handleRpcText(bodyText);
            if (respText == null) {
                // 通知（无 id）→ 202 空响应
                writeHttp(out, 202, "application/json", new byte[0]);
            } else {
                writeHttp(out, 200, "application/json; charset=utf-8", respText.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            App.log("McpServer handleSocket error: " + t);
        } finally {
            try { s.close(); } catch (Throwable ignored) { }
        }
    }

    private JSONObject healthJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("server", SERVER_NAME);
            o.put("version", VERSION);
            o.put("protocol", "mcp-streamable-http");
            o.put("running", running);
            o.put("port", port);
            o.put("endpoint", "/mcp");
            McpTools.toolList();
            o.put("tools", McpTools.TOOL_COUNT);
        } catch (Throwable ignored) { }
        return o;
    }

    /** 处理一条或多条 JSON-RPC 消息文本；返回 null 表示无需响应（纯通知） */
    private String handleRpcText(String text) {
        try {
            String t = text.trim();
            if (t.startsWith("[")) {
                JSONArray arr = new JSONArray(t);
                JSONArray out = new JSONArray();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = handleRpc(arr.optJSONObject(i));
                    if (r != null) out.put(r);
                }
                return out.length() == 0 ? null : out.toString();
            }
            JSONObject req = new JSONObject(t);
            JSONObject resp = handleRpc(req);
            return resp == null ? null : resp.toString();
        } catch (Throwable e) {
            try {
                JSONObject err = new JSONObject();
                err.put("jsonrpc", "2.0");
                err.put("id", JSONObject.NULL);
                JSONObject eo = new JSONObject();
                eo.put("code", -32700);
                eo.put("message", "Parse error: " + e);
                err.put("error", eo);
                return err.toString();
            } catch (Throwable ignored) { return "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"parse error\"}}"; }
        }
    }

    private JSONObject handleRpc(JSONObject req) {
        if (req == null) return null;
        Object id = req.opt("id");
        boolean notify = !req.has("id") || id == null || id == JSONObject.NULL;
        String method = req.optString("method", "");
        JSONObject params = req.optJSONObject("params");
        try {
            if ("initialize".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("protocolVersion", params != null && params.has("protocolVersion")
                        ? params.optString("protocolVersion", "2025-03-26") : "2025-03-26");
                JSONObject caps = new JSONObject();
                JSONObject tools = new JSONObject();
                tools.put("listChanged", false);
                caps.put("tools", tools);
                result.put("capabilities", caps);
                JSONObject si = new JSONObject();
                si.put("name", SERVER_NAME);
                si.put("version", VERSION);
                result.put("serverInfo", si);
                result.put("instructions", "直装分身(双开启动器)内置 MCP。工具分四类：ui_*（页面/按钮/截图）、clone_*（分身列表/配置/启动/增删）、app_list / prefs_* / log_*（应用列表/设置/日志）、mem_*（同 UID 进程内存安全审计：模块、读写、精确与模糊搜索）。目标 App 必须已经通过启动器启动到后台，再调 mem_*。");
                return rpcResult(id, result);
            }
            if ("notifications/initialized".equals(method) || "notifications/cancelled".equals(method) || method.startsWith("notifications/")) {
                return notify ? null : rpcResult(id, new JSONObject());
            }
            if ("ping".equals(method)) {
                return rpcResult(id, new JSONObject());
            }
            if ("tools/list".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("tools", McpTools.toolList());
                return rpcResult(id, result);
            }
            if ("resources/list".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("resources", new JSONArray());
                return rpcResult(id, result);
            }
            if ("prompts/list".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("prompts", new JSONArray());
                return rpcResult(id, result);
            }
            if ("tools/call".equals(method)) {
                String name = params == null ? "" : params.optString("name", "");
                JSONObject args = params == null ? null : params.optJSONObject("arguments");
                if (args == null) args = new JSONObject();
                JSONObject result = McpTools.call(name, args, mem, app);
                if ("mcp_stop".equals(name)) {
                    // 先回包再停止
                    new Thread(() -> { try { Thread.sleep(300); } catch (Throwable ignored) { } stop(); }, "mcp-stop").start();
                }
                return rpcResult(id, result);
            }
            if (notify) return null;
            return rpcError(id, -32601, "Method not found: " + method);
        } catch (Throwable t) {
            App.log("McpServer rpc " + method + " failed", t);
            if (notify) return null;
            return rpcError(id, -32603, "Internal error: " + t);
        }
    }

    private static JSONObject rpcResult(Object id, JSONObject result) {
        try {
            JSONObject o = new JSONObject();
            o.put("jsonrpc", "2.0");
            o.put("id", id);
            o.put("result", result);
            return o;
        } catch (Throwable t) { return new JSONObject(); }
    }

    private static JSONObject rpcError(Object id, int code, String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("jsonrpc", "2.0");
            o.put("id", id);
            JSONObject e = new JSONObject();
            e.put("code", code);
            e.put("message", msg);
            o.put("error", e);
            return o;
        } catch (Throwable t) { return new JSONObject(); }
    }

    // ================= 原始 HTTP 读写 =================

    private static String readHead(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int c, state = 0;
        while ((c = in.read()) != -1) {
            bos.write(c);
            if ((state == 0 || state == 2) && c == '\r') state++;
            else if ((state == 1 || state == 3) && c == '\n') state++;
            else if (c == '\r') state = 1;
            else state = 0;
            if (state == 4) break;
            if (bos.size() > 65536) break;
        }
        return new String(bos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] readN(InputStream in, int n) throws Exception {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) break;
            off += r;
        }
        if (off == n) return buf;
        byte[] out = new byte[off];
        System.arraycopy(buf, 0, out, 0, off);
        return out;
    }

    private static void writeHttp(OutputStream out, int code, String contentType, byte[] body) throws Exception {
        String reason = code == 200 ? "OK" : (code == 202 ? "Accepted" : (code == 204 ? "No Content" : (code == 400 ? "Bad Request" : "Error")));
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Access-Control-Allow-Headers: Content-Type, Mcp-Session-Id, Accept\r\n");
        sb.append("Access-Control-Allow-Methods: POST, GET, OPTIONS\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body != null && body.length > 0) out.write(body);
        out.flush();
    }
}