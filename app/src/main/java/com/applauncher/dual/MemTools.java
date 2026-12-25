package com.applauncher.dual;

import com.carlos.common.App;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 同 UID 进程内存安全审计引擎（无 root）。
 *
 * 原理：VA 分身进程和宿主同属一个 Android UID（u0_a377），内核允许同 UID 打开
 * /proc/<pid>/maps 与 /proc/<pid>/mem（rw），直接 seek + read/write 即可读写任意地址，
 * 不需要 ptrace、不需要 root（和 GameGuardian 在同一 UID 空间做审计的路径一致）。
 *
 * 能力：模块/内存段列表、读/写字节、按类型(int8/16/32/64、float、double、string)读写、
 * 精确搜索、模糊（快照 + 变化/增减/等于/大于/小于精炼）搜索。
 */
public final class MemTools {

    public static final class Region {
        public long start, end;
        public String perms = "";
        public long offset;
        public String path = "";
        public long size() { return end - start; }
        public boolean readable() { return perms.length() > 0 && perms.charAt(0) == 'r'; }
        public boolean writable() { return perms.length() > 1 && perms.charAt(1) == 'w'; }
    }

    /** 模糊搜索结果会话 */
    public static final class Session {
        public String id;
        public int pid;
        public String type;
        public int align;
        public LinkedHashMap<Long, Object> values = new LinkedHashMap<>();
        public long createdAt;
    }

    private final Map<String, Session> sessions = new LinkedHashMap<String, Session>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Session> eldest) {
            return size() > 8;
        }
    };
    private int seq = 0;

    // ================== /proc 基础 ==================

    public static boolean isPidAlive(int pid) {
        return pid > 0 && new File("/proc/" + pid + "/cmdline").exists();
    }

    public static String cmdlineOf(int pid) {
        try {
            RandomAccessFile f = new RandomAccessFile("/proc/" + pid + "/cmdline", "r");
            try {
                byte[] b = new byte[512];
                int n = f.read(b);
                if (n <= 0) return "";
                int len = 0;
                while (len < n && b[len] != 0) len++;
                return new String(b, 0, len, StandardCharsets.UTF_8);
            } finally { f.close(); }
        } catch (Throwable t) { return null; }
    }

    public static List<Integer> allPids() {
        List<Integer> out = new ArrayList<>();
        File[] fs = new File("/proc").listFiles();
        if (fs == null) return out;
        for (File f : fs) {
            String n = f.getName();
            if (n.isEmpty() || !Character.isDigit(n.charAt(0))) continue;
            try { out.add(Integer.parseInt(n)); } catch (Throwable ignored) { }
        }
        return out;
    }

    public static List<Integer> pidsOfPackage(String pkg) {
        List<Integer> out = new ArrayList<>();
        for (int pid : allPids()) {
            String c = cmdlineOf(pid);
            if (c == null || c.isEmpty()) continue;
            // 进程名可能是 "pkg" 或 "pkg:子进程"
            if (c.equals(pkg) || c.startsWith(pkg + ":")) out.add(pid);
        }
        return out;
    }

    public static List<Region> readMaps(int pid) throws Exception {
        List<Region> list = new ArrayList<>();
        BufferedReader br = new BufferedReader(new FileReader("/proc/" + pid + "/maps"));
        try {
            String line;
            while ((line = br.readLine()) != null) {
                try {
                    String[] parts = line.split("\\s+", 6);
                    if (parts.length < 5) continue;
                    int dash = parts[0].indexOf('-');
                    if (dash <= 0) continue;
                    Region r = new Region();
                    r.start = Long.parseLong(parts[0].substring(0, dash), 16);
                    r.end = Long.parseLong(parts[0].substring(dash + 1), 16);
                    r.perms = parts[1];
                    r.offset = Long.parseLong(parts[2], 16);
                    r.path = parts.length >= 6 ? parts[5].trim() : "";
                    list.add(r);
                } catch (Throwable ignored) { }
            }
        } finally { br.close(); }
        return list;
    }

    // ================== 读写 ==================

    public static byte[] readBytes(int pid, long addr, int len) throws Exception {
        RandomAccessFile f = new RandomAccessFile("/proc/" + pid + "/mem", "r");
        try {
            f.seek(addr);
            byte[] buf = new byte[len];
            int off = 0;
            while (off < len) {
                int r = f.read(buf, off, len - off);
                if (r < 0) break;
                off += r;
            }
            if (off == len) return buf;
            byte[] out = new byte[off];
            System.arraycopy(buf, 0, out, 0, off);
            return out;
        } finally { f.close(); }
    }

    public static int writeBytes(int pid, long addr, byte[] data) throws Exception {
        RandomAccessFile f = new RandomAccessFile("/proc/" + pid + "/mem", "rw");
        try {
            f.seek(addr);
            f.write(data);
            return data.length;
        } finally { f.close(); }
    }

    // ================== 类型编码 ==================

    public static int typeSize(String type) {
        switch (normalizeType(type)) {
            case "byte": return 1;
            case "int16": return 2;
            case "int32": return 4;
            case "int64": return 8;
            case "float": return 4;
            case "double": return 8;
            default: return 0;
        }
    }

    public static String normalizeType(String t) {
        if (t == null) return "int32";
        String s = t.trim().toLowerCase(Locale.ROOT);
        switch (s) {
            case "byte": case "int8": case "u8": return "byte";
            case "short": case "int16": case "u16": return "int16";
            case "int": case "int32": case "dword": case "u32": return "int32";
            case "long": case "int64": case "qword": case "u64": return "int64";
            case "float": case "f32": return "float";
            case "double": case "f64": return "double";
            case "bytes": case "hex": case "raw": return "hex";
            case "string": case "utf8": case "str": case "ascii": return "string";
            default: return s;
        }
    }

    public static void putLe(byte[] b, int off, long v, int size) {
        for (int i = 0; i < size; i++) b[off + i] = (byte) ((v >>> (8 * i)) & 0xff);
    }

    public static long getLe(byte[] b, int off, int size, boolean signed) {
        long v = 0;
        for (int i = 0; i < size; i++) v |= ((long) (b[off + i] & 0xff)) << (8 * i);
        if (signed && size < 8) {
            long sign = 1L << (size * 8 - 1);
            v = (v ^ sign) - sign;
        }
        return v;
    }

    /** 把用户传入的数值/字符串写成对应类型的字节 */
    public static byte[] encode(String type, String value) {
        String t = normalizeType(type);
        switch (t) {
            case "byte": {
                byte[] b = new byte[1];
                b[0] = (byte) parseLong(value);
                return b;
            }
            case "int16": {
                byte[] b = new byte[2]; putLe(b, 0, parseLong(value), 2); return b;
            }
            case "int32": {
                byte[] b = new byte[4]; putLe(b, 0, parseLong(value), 4); return b;
            }
            case "int64": {
                byte[] b = new byte[8]; putLe(b, 0, parseLong(value), 8); return b;
            }
            case "float": {
                byte[] b = new byte[4];
                int bits = Float.floatToRawIntBits(Float.parseFloat(value.trim()));
                putLe(b, 0, bits, 4);
                return b;
            }
            case "double": {
                byte[] b = new byte[8];
                long bits = Double.doubleToRawLongBits(Double.parseDouble(value.trim()));
                putLe(b, 0, bits, 8);
                return b;
            }
            case "hex": return hexToBytes(value);
            case "string": return value.getBytes(StandardCharsets.UTF_8);
            default: throw new IllegalArgumentException("不支持的类型: " + type);
        }
    }

    /** 从字节解码成可读值对象（JSON 友好） */
    public static Object decode(String type, byte[] b) {
        String t = normalizeType(type);
        switch (t) {
            case "byte": return (long) b[0];
            case "int16": return getLe(b, 0, 2, true);
            case "int32": return getLe(b, 0, 4, true);
            case "int64": return getLe(b, 0, 8, false);
            case "float": return Float.intBitsToFloat((int) getLe(b, 0, 4, false));
            case "double": return Double.longBitsToDouble(getLe(b, 0, 8, false));
            case "hex": return bytesToHex(b);
            case "string": return new String(b, StandardCharsets.UTF_8);
            default: return bytesToHex(b);
        }
    }

    /** 读取单个类型的值（字符串最多读到 256 字节，遇 \0 截断） */
    public static Object readValue(int pid, long addr, String type, int strLen) throws Exception {
        String t = normalizeType(type);
        int sz = typeSize(t);
        if (sz <= 0) {
            if ("string".equals(t)) {
                byte[] b = readBytes(pid, addr, Math.max(1, Math.min(256, strLen <= 0 ? 64 : strLen)));
                int n = 0;
                while (n < b.length && b[n] != 0) n++;
                return new String(b, 0, n, StandardCharsets.UTF_8);
            }
            throw new IllegalArgumentException("不支持的类型: " + type);
        }
        byte[] b = readBytes(pid, addr, sz);
        if (b.length < sz) throw new java.io.EOFException("只读到 " + b.length + "/" + sz + " 字节（地址可能不可读）");
        return decode(t, b);
    }

    public static long parseLong(String s) {
        String t = s.trim();
        boolean neg = t.startsWith("-");
        if (neg) t = t.substring(1);
        if (t.startsWith("0x") || t.startsWith("0X")) {
            long v = Long.parseUnsignedLong(t.substring(2), 16);
            return neg ? -v : v;
        }
        if (neg) return -Long.parseLong(t);
        try {
            return Long.parseLong(t);
        } catch (Throwable e) {
            return Long.parseUnsignedLong(t);
        }
    }

    public static long parseAddr(String s) {
        return parseLong(s);
    }

    public static String hex(long addr) {
        return "0x" + Long.toHexString(addr);
    }

    public static String bytesToHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        return sb.toString();
    }

    public static byte[] hexToBytes(String s) {
        String t = s.trim().replace(" ", "").replace("\n", "").replace("\r", "");
        if (t.startsWith("0x") || t.startsWith("0X")) t = t.substring(2);
        if ((t.length() & 1) == 1) t = "0" + t;
        byte[] out = new byte[t.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(t.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    public static String asciiPreview(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            int c = x & 0xff;
            sb.append(c >= 32 && c < 127 ? (char) c : '.');
        }
        return sb.toString();
    }

    // ================== 搜索 ==================

    /** 要搜索的样式：字节 + 数值（用于模糊精炼比较） */
    public static final class Pattern {
        public String type;      // 规范化类型
        public byte[] bytes;
        public int align;
        public Double num;       // 数值型（byte/int16/int32/float/double）用于比较
        public Long longNum;     // int64
    }

    public static Pattern makePattern(String type, String value, int alignOverride) {
        Pattern p = new Pattern();
        p.type = normalizeType(type);
        p.bytes = encode(p.type, value);
        p.align = alignOverride > 0 ? alignOverride : Math.max(1, p.bytes.length);
        switch (p.type) {
            case "byte": p.num = (double) (byte) (p.bytes[0] & 0xff); break;
            case "int16": p.num = (double) getLe(p.bytes, 0, 2, true); break;
            case "int32": p.num = (double) getLe(p.bytes, 0, 4, true); break;
            case "int64": p.longNum = getLe(p.bytes, 0, 8, false); break;
            case "float": p.num = (double) Float.intBitsToFloat((int) getLe(p.bytes, 0, 4, false)); break;
            case "double": p.num = Double.longBitsToDouble(getLe(p.bytes, 0, 8, false)); break;
            default: break;
        }
        return p;
    }

    private static boolean matchAt(byte[] buf, int off, byte[] pat) {
        for (int i = 0; i < pat.length; i++) if (buf[off + i] != pat[i]) return false;
        return true;
    }

    public static final class ScanResult {
        public List<Long> addrs = new ArrayList<>();
        public boolean truncated;
        public long scannedBytes;
        public int scannedRegions;
        public long elapsedMs;
    }

    /**
     * 在 pid 的可读内存段里搜索 pattern。
     * @param rangeStart/rangeEnd 可选地址范围（0 表示不限制）
     * @param pathFilter 可选：只扫 path 包含该子串的段（"anon"/"anonymous" 匹配无名段）
     */
    public ScanResult scan(int pid, Pattern pat, long rangeStart, long rangeEnd,
                           String pathFilter, String permFilter, long maxBytes, int limit) throws Exception {
        long t0 = System.currentTimeMillis();
        ScanResult res = new ScanResult();
        List<Region> maps = readMaps(pid);
        RandomAccessFile mem;
        try {
            mem = new RandomAccessFile("/proc/" + pid + "/mem", "r");
        } catch (Exception e) {
            throw new IllegalStateException("打不开 /proc/" + pid + "/mem: " + e);
        }
        try {
            int plen = pat.bytes.length;
            final int CHUNK = 1 << 20; // 1MB
            final int PAGE = 4096;
            for (Region r : maps) {
                if (res.addrs.size() >= limit) { res.truncated = true; break; }
                if (!r.readable()) continue;
                if (permFilter != null && !permFilter.isEmpty()) {
                    boolean ok = true;
                    for (char c : permFilter.toCharArray()) if (r.perms.indexOf(c) < 0) { ok = false; break; }
                    if (!ok) continue;
                }
                if (pathFilter != null && !pathFilter.isEmpty()) {
                    String pf = pathFilter.toLowerCase(Locale.ROOT);
                    String rp = r.path == null ? "" : r.path.toLowerCase(Locale.ROOT);
                    if ("anon".equals(pf) || "anonymous".equals(pf)) {
                        if (!(rp.isEmpty() || rp.startsWith("["))) continue;
                    } else if (!rp.contains(pf)) continue;
                }
                if (rangeEnd > 0 && (r.end <= rangeStart || r.start >= rangeEnd)) continue;
                if (r.path != null && (r.path.contains("[vvar]") || r.path.contains("[vsyscall]")
                        || r.path.contains("[vector]") || r.perms.contains("---p"))) continue;
                long start = rangeStart > 0 ? Math.max(r.start, rangeStart) : r.start;
                long end = rangeEnd > 0 ? Math.min(r.end, rangeEnd) : r.end;
                if (end <= start) continue;
                if (res.scannedBytes >= maxBytes) { res.truncated = true; break; }
                res.scannedRegions++;
                int align = Math.max(1, pat.align);
                long pos = start;
                while (pos < end) {
                    if (res.addrs.size() >= limit) { res.truncated = true; break; }
                    if (res.scannedBytes >= maxBytes) { res.truncated = true; break; }
                    int want = (int) Math.min(CHUNK, end - pos);
                    byte[] buf = new byte[want];
                    int got;
                    try {
                        mem.seek(pos);
                        int off = 0;
                        while (off < want) {
                            int n = mem.read(buf, off, want - off);
                            if (n < 0) break;
                            off += n;
                        }
                        got = off;
                    } catch (Exception e) {
                        // 该块里可能有不可读页：跳到下一页重试
                        pos += PAGE;
                        continue;
                    }
                    if (got < plen) { pos += Math.max(got, PAGE); continue; }
                    res.scannedBytes += got;
                    int maxOff = got - plen;
                    int off = 0;
                    if (align > 1) {
                        long mod = (pos - start) % align;
                        int delta = (int) ((align - mod) % align);
                        // 同时对绝对地址求对齐
                        int absDelta = (int) (((align - (pos % align)) % align));
                        off = Math.max(delta, absDelta);
                    }
                    for (; off <= maxOff; off += align) {
                        if (matchAt(buf, off, pat.bytes)) {
                            res.addrs.add(pos + off);
                            if (res.addrs.size() >= limit) { res.truncated = true; break; }
                        }
                    }
                    if (res.truncated) break;
                    // 重叠 plen-1 字节，避免跨块匹配漏掉
                    long step = got - (plen - 1);
                    if (step <= 0) step = got;
                    pos += step;
                }
            }
        } finally {
            try { mem.close(); } catch (Throwable ignored) { }
        }
        res.elapsedMs = System.currentTimeMillis() - t0;
        return res;
    }

    // ================== 模糊搜索会话 ==================

    public synchronized String newSessionId() {
        seq++;
        return "s" + System.currentTimeMillis() + "_" + seq;
    }

    public synchronized void putSession(Session s) { sessions.put(s.id, s); }

    public synchronized Session getSession(String id) {
        if (id == null) return null;
        Session s = sessions.get(id);
        if (s == null) s = sessions.get(id.trim());
        return s;
    }

    public synchronized void closeSession(String id) { sessions.remove(id); }

    /** 读一个地址的现有值（按会话类型）；读不到返回 null */
    public static Object snapshotValue(int pid, long addr, String type) {
        try {
            int sz = typeSize(type);
            if (sz > 0) {
                byte[] b = readBytes(pid, addr, sz);
                if (b.length < sz) return null;
                return decode(type, b);
            }
            if ("string".equals(type)) {
                byte[] b = readBytes(pid, addr, 64);
                int n = 0;
                while (n < b.length && b[n] != 0) n++;
                return new String(b, 0, n, StandardCharsets.UTF_8);
            }
            byte[] b = readBytes(pid, addr, 32);
            return bytesToHex(b);
        } catch (Throwable t) { return null; }
    }

    public static JSONObject regionJson(Region r, boolean withPath) throws Exception {
        JSONObject o = new JSONObject();
        o.put("start", hex(r.start));
        o.put("end", hex(r.end));
        o.put("size", r.size());
        o.put("perms", r.perms);
        o.put("offset", r.offset);
        if (withPath) o.put("path", r.path);
        return o;
    }

    public static String humanBytes(long b) {
        if (b >= 1073741824L) return String.format(Locale.US, "%.2f GB", b / 1073741824.0);
        if (b >= 1048576L) return String.format(Locale.US, "%.2f MB", b / 1048576.0);
        if (b >= 1024L) return String.format(Locale.US, "%.1f KB", b / 1024.0);
        return b + " B";
    }
}