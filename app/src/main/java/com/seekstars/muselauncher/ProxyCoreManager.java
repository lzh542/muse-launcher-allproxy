package com.seekstars.muselauncher;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 按账号启动一个 sing-box 子进程，把它变成一个本机 SOCKS5 端口。
 *
 * 为什么要内核：WebView 的 ProxyController 只认 http/https/socks4/socks5。
 * vmess / vless / trojan / ss / hysteria / tuic / wireguard 这些协议
 * 必须由真正的代理内核去说，所以这里把它们统一降维成本机 SOCKS5，
 * WebView 那侧完全不用改。
 *
 * 隔离纪律：
 * 1. 一个账号一个进程，切换账号时旧进程必须杀干净（AccountSession 负责）；
 * 2. 配置文件里含凭据，写完立即在进程启动后删除，只留在私有目录；
 * 3. 日志绝不打印配置内容。
 */
public final class ProxyCoreManager {

    private static final String TAG = "MuseCore";

    /** WebView 能直接说、不需要内核的协议。 */
    public static boolean isNativeScheme(String proxy) {
        if (proxy == null) return true;
        String p = proxy.trim().toLowerCase();
        if (p.isEmpty()) return true;
        return p.startsWith("http://") || p.startsWith("https://")
                || p.startsWith("socks5://") || p.startsWith("socks5h://")
                || p.startsWith("socks://") || p.startsWith("socks4://")
                || p.startsWith("socks4a://") || p.startsWith("mixed://");
    }

    /** 判断这个地址是否需要起内核。 */
    public static boolean needsCore(String proxy) {
        return !isNativeScheme(proxy);
    }

    /** 协议名，用于 UI 展示与日志。 */
    public static String schemeOf(String proxy) {
        if (proxy == null) return "";
        String p = proxy.trim();
        int i = p.indexOf("://");
        return i < 0 ? "http" : p.substring(0, i).toLowerCase();
    }

    /** 一个正在运行的实例。 */
    public static final class Instance implements AutoCloseable {
        public final int port;
        public final Process process;
        private final File workDir;

        Instance(int port, Process process, File workDir) {
            this.port = port;
            this.process = process;
            this.workDir = workDir;
        }

        public String socksAddress() {
            return "socks5://127.0.0.1:" + port;
        }

        @Override
        public void close() {
            try {
                if (process != null && process.isAlive()) {
                    process.destroyForcibly();
                }
            } catch (Exception ignored) {
            }
            deleteTree(workDir);
        }
    }

    private ProxyCoreManager() {
    }

    /**
     * 启动内核并返回本机 SOCKS5 端口。失败抛 IOException，调用方必须把错误显示给用户，
     * 不允许悄悄退回直连（那样会漏流量）。
     */
    public static Instance start(Context context, String proxyUri) throws Exception {
        File binary = extractBinary(context);
        if (binary == null) {
            throw new IOException("这个设备架构（" + Build.SUPPORTED_ABIS[0] + "）没有可用的代理内核。");
        }

        int port = reserveLoopbackPort();
        File workDir = new File(context.getCacheDir(), "core-" + System.nanoTime());
        if (!workDir.mkdirs()) throw new IOException("无法创建内核工作目录。");
        File configFile = new File(workDir, "config.json");

        String json = buildConfig(proxyUri, port);
        try (OutputStream out = new FileOutputStream(configFile)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(binary.getAbsolutePath());
        cmd.add("run");
        cmd.add("-c");
        cmd.add(configFile.getAbsolutePath());

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workDir);
        pb.redirectErrorStream(true);
        pb.redirectOutput(new File(workDir, "core.log"));
        Process process = pb.start();

        // 等端口起来；内核起不来就把真实的 stderr 读出来给用户看。
        long deadline = System.currentTimeMillis() + 12000;
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive()) {
                String detail = readTail(new File(workDir, "core.log"));
                deleteTree(workDir);
                throw new IOException("代理内核启动失败：" + detail);
            }
            if (canConnect(port)) {
                // 配置里含凭据，进程已经读进内存，落盘副本可以删了。
                //noinspection ResultOfMethodCallIgnored
                configFile.delete();
                Log.i(TAG, "core up: " + schemeOf(proxyUri) + " -> 127.0.0.1:" + port);
                return new Instance(port, process, workDir);
            }
            Thread.sleep(120);
        }

        String detail = readTail(new File(workDir, "core.log"));
        try {
            process.destroyForcibly();
        } catch (Exception ignored) {
        }
        deleteTree(workDir);
        throw new IOException("代理内核没能在 12 秒内就绪。" + (detail.isEmpty() ? "" : " " + detail));
    }

    // ------------------------------------------------------------ 配置生成

    /**
     * 生成 sing-box 配置：一个本机 SOCKS 入站 + 一个由分享链接解析出来的出站。
     * 只导出必要的字段，不做「猜」，解析不了就抛异常让用户看到原始 URI 有问题。
     */
    static String buildConfig(String uri, int port) throws Exception {
        JSONObject root = new JSONObject();
        root.put("log", new JSONObject().put("level", "warn").put("timestamp", true));

        JSONArray inbounds = new JSONArray();
        inbounds.put(new JSONObject()
                .put("type", "socks")
                .put("tag", "local")
                .put("listen", "127.0.0.1")
                .put("listen_port", port));
        root.put("inbounds", inbounds);

        JSONArray outbounds = new JSONArray();
        outbounds.put(buildOutbound(uri));
        root.put("outbounds", outbounds);
        return root.toString(2);
    }

    private static JSONObject buildOutbound(String raw) throws Exception {
        String uri = raw.trim();
        String scheme = schemeOf(uri);
        String body = uri.substring(uri.indexOf("://") + 3);

        // 先拆 fragment，再拆 query
        int hash = body.indexOf('#');
        if (hash >= 0) body = body.substring(0, hash);
        String query = "";
        int qm = body.indexOf('?');
        if (qm >= 0) {
            query = body.substring(qm + 1);
            body = body.substring(0, qm);
        }
        JSONObject q = parseQuery(query);

        switch (scheme) {
            case "vmess":
                return vmessOutbound(body);
            case "vless":
                return vlessOutbound(body, q);
            case "trojan":
                return trojanOutbound(body, q);
            case "ss":
            case "shadowsocks":
                return ssOutbound(body, q);
            case "hysteria2":
            case "hy2":
                return hysteria2Outbound(body, q);
            case "hysteria":
            case "hy":
                return hysteriaOutbound(body, q);
            case "tuic":
                return tuicOutbound(body, q);
            case "wireguard":
            case "wg":
                return wireguardOutbound(body, q);
            case "anytls":
                return anytlsOutbound(body, q);
            case "ssh":
                return sshOutbound(body, q);
            default:
                throw new IOException("内核不认识这个协议：" + scheme);
        }
    }

    private static JSONObject base(String type, String host, int port) throws Exception {
        if (host == null || host.isEmpty()) throw new IOException("地址里没有主机名。");
        return new JSONObject()
                .put("type", type)
                .put("tag", "proxy")
                .put("server", host)
                .put("server_port", port);
    }

    /** 把 user:pass@host:port 拆开。 */
    private static final class Parts {
        String user = "";
        String pass = "";
        String host = "";
        int port;
    }

    private static Parts split(String body, int defaultPort) throws Exception {
        Parts p = new Parts();
        String rest = body;
        int at = rest.lastIndexOf('@');
        if (at >= 0) {
            String userInfo = rest.substring(0, at);
            rest = rest.substring(at + 1);
            int colon = userInfo.indexOf(':');
            if (colon >= 0) {
                p.user = decode(userInfo.substring(0, colon));
                p.pass = decode(userInfo.substring(colon + 1));
            } else {
                p.user = decode(userInfo);
            }
        }
        if (rest.startsWith("[")) {
            int end = rest.indexOf(']');
            if (end < 0) throw new IOException("IPv6 地址格式错误。");
            p.host = rest.substring(1, end);
            int colon = rest.indexOf(':', end);
            p.port = colon >= 0 ? parseInt(rest.substring(colon + 1), defaultPort) : defaultPort;
        } else {
            int colon = rest.lastIndexOf(':');
            if (colon < 0) {
                p.host = rest;
                p.port = defaultPort;
            } else {
                p.host = rest.substring(0, colon);
                p.port = parseInt(rest.substring(colon + 1), defaultPort);
            }
        }
        if (p.host.isEmpty()) throw new IOException("地址里没有主机名。");
        return p;
    }

    private static JSONObject vlessOutbound(String body, JSONObject q) throws Exception {
        Parts p = split(body, 443);
        JSONObject ob = base("vless", p.host, p.port).put("uuid", p.user);
        String flow = q.optString("flow", "");
        if (!flow.isEmpty()) ob.put("flow", flow);
        applyTls(ob, q);
        applyTransport(ob, q);
        return ob;
    }

    private static JSONObject vmessOutbound(String body) throws Exception {
        // vmess://<base64 json>
        String json = new String(android.util.Base64.decode(body, android.util.Base64.DEFAULT | android.util.Base64.NO_WRAP),
                StandardCharsets.UTF_8);
        JSONObject v = new JSONObject(json);
        int port = v.optInt("port", 443);
        if (port <= 0) port = 443;
        JSONObject ob = base("vmess", v.optString("add", ""), port)
                .put("uuid", v.optString("id", ""))
                .put("alter_id", v.optInt("aid", 0))
                .put("security", orDefault(v.optString("scy", ""), "auto"));

        String net = orDefault(v.optString("net", ""), "tcp");
        String tls = v.optString("tls", "");
        String sni = orDefault(v.optString("sni", ""), v.optString("host", ""));
        if ("tls".equals(tls) || "reality".equals(tls)) {
            JSONObject t = new JSONObject().put("enabled", true);
            if (!sni.isEmpty()) t.put("server_name", sni);
            ob.put("tls", t);
        }
        if ("ws".equals(net)) {
            ob.put("transport", new JSONObject()
                    .put("type", "ws")
                    .put("path", orDefault(v.optString("path", ""), "/"))
                    .put("headers", new JSONObject().put("Host", orDefault(v.optString("host", ""), p(ob)))));
        } else if ("grpc".equals(net)) {
            ob.put("transport", new JSONObject()
                    .put("type", "grpc")
                    .put("service_name", v.optString("path", "")));
        }
        return ob;
    }

    private static String p(JSONObject ob) {
        return ob.optString("server", "");
    }

    private static JSONObject trojanOutbound(String body, JSONObject q) throws Exception {
        Parts p = split(body, 443);
        JSONObject ob = base("trojan", p.host, p.port).put("password", p.user);
        JSONObject t = new JSONObject().put("enabled", true);
        String sni = q.optString("sni", "");
        if (!sni.isEmpty()) t.put("server_name", sni);
        if ("1".equals(q.optString("allowInsecure", "")) || "1".equals(q.optString("insecure", ""))) {
            t.put("insecure", true);
        }
        ob.put("tls", t);
        applyTransport(ob, q);
        return ob;
    }

    private static JSONObject ssOutbound(String body, JSONObject q) throws Exception {
        // ss://base64(method:password)@host:port  或  ss://method:password@host:port
        String work = body;
        int at = work.lastIndexOf('@');
        String method;
        String password;
        if (at >= 0) {
            String userInfo = work.substring(0, at);
            String decoded = tryB64(userInfo);
            String creds = decoded != null ? decoded : decode(userInfo);
            int colon = creds.indexOf(':');
            if (colon < 0) throw new IOException("ss 链接缺少 method:password。");
            method = creds.substring(0, colon);
            password = creds.substring(colon + 1);
            work = work.substring(at + 1);
        } else {
            String decoded = tryB64(work);
            if (decoded == null) throw new IOException("ss 链接格式无法识别。");
            int colon = decoded.indexOf(':');
            int at2 = decoded.lastIndexOf('@');
            if (colon < 0 || at2 < 0) throw new IOException("ss 链接格式无法识别。");
            method = decoded.substring(0, colon);
            password = decoded.substring(colon + 1, at2);
            work = decoded.substring(at2 + 1);
        }
        int colon = work.lastIndexOf(':');
        String host = colon < 0 ? work : work.substring(0, colon);
        int port = colon < 0 ? 8388 : parseInt(work.substring(colon + 1), 8388);

        JSONObject ob = base("shadowsocks", host, port)
                .put("method", method)
                .put("password", password);
        String plugin = q.optString("plugin", "");
        if (!plugin.isEmpty()) ob.put("plugin", plugin);
        String pluginOpts = q.optString("plugin-opts", "");
        if (!pluginOpts.isEmpty()) ob.put("plugin_opts", pluginOpts);
        return ob;
    }

    private static JSONObject hysteria2Outbound(String body, JSONObject q) throws Exception {
        Parts p = split(body, 443);
        JSONObject ob = base("hysteria2", p.host, p.port)
                .put("password", p.user.isEmpty() ? p.pass : p.user);
        JSONObject t = new JSONObject().put("enabled", true);
        String sni = q.optString("sni", "");
        if (!sni.isEmpty()) t.put("server_name", sni);
        if ("1".equals(q.optString("insecure", "")) || "1".equals(q.optString("allowInsecure", ""))) {
            t.put("insecure", true);
        }
        ob.put("tls", t);
        String obfs = q.optString("obfs", "");
        if (!obfs.isEmpty()) {
            ob.put("obfs", new JSONObject()
                    .put("type", obfs)
                    .put("password", q.optString("obfs-password", "")));
        }
        return ob;
    }

    private static JSONObject hysteriaOutbound(String body, JSONObject q) throws Exception {
        Parts p = split(body, 36712);
        JSONObject ob = base("hysteria", p.host, p.port);
        String auth = q.optString("auth", q.optString("auth_str", p.user));
        if (!auth.isEmpty()) ob.put("auth_str", auth);
        JSONObject t = new JSONObject().put("enabled", true);
        String peer = q.optString("peer", q.optString("sni", ""));
        if (!peer.isEmpty()) t.put("server_name", peer);
        if ("1".equals(q.optString("insecure", "")) || "1".equals(q.optString("allowInsecure", ""))) {
            t.put("insecure", true);
        }
        ob.put("tls", t);
        String obfs = q.optString("obfs", "");
        if (!obfs.isEmpty()) ob.put("obfs", new JSONObject().put("type", obfs));
        ob.put("up_mbps", parseInt(q.optString("upmbps", "50"), 50));
        ob.put("down_mbps", parseInt(q.optString("downmbps", "50"), 50));
        return ob;
    }

    private static JSONObject tuicOutbound(String body, JSONObject q) throws Exception {
        Parts p = split(body, 443);
        JSONObject ob = base("tuic", p.host, p.port)
                .put("uuid", p.user)
                .put("password", p.pass);
        JSONObject t = new JSONObject().put("enabled", true);
        String sni = q.optString("sni", "");
        if (!sni.isEmpty()) t.put("server_name", sni);
        String alpn = q.optString("alpn", "");
        if (!alpn.isEmpty()) {
            JSONArray arr = new JSONArray();
            for (String a : alpn.split(",")) {
                if (!a.trim().isEmpty()) arr.put(a.trim());
            }
            t.put("alpn", arr);
        }
        ob.put("tls", t);
        return ob;
    }

    private static JSONObject wireguardOutbound(String body, JSONObject q) throws Exception {
        Parts p = split(body, 51820);
        JSONObject ob = base("wireguard", p.host, p.port);
        String priv = q.optString("private_key", p.user);
        String pub = q.optString("public_key", p.pass);
        if (!priv.isEmpty()) ob.put("private_key", priv);
        if (!pub.isEmpty()) ob.put("peer_public_key", pub);
        String psk = q.optString("pre_shared_key", "");
        if (!psk.isEmpty()) ob.put("pre_shared_key", psk);
        ob.put("local_address", new JSONArray().put(q.optString("local_address", "10.0.0.2/32")));
        String reserved = q.optString("reserved", "");
        if (!reserved.isEmpty()) {
            JSONArray arr = new JSONArray();
            for (String x : reserved.split(",")) {
                if (!x.trim().isEmpty()) arr.put(parseInt(x.trim(), 0));
            }
            ob.put("reserved", arr);
        }
        String mtu = q.optString("mtu", "");
        if (!mtu.isEmpty()) ob.put("mtu", parseInt(mtu, 1420));
        return ob;
    }

    private static JSONObject anytlsOutbound(String body, JSONObject q) throws Exception {
        Parts p = split(body, 443);
        JSONObject ob = base("anytls", p.host, p.port).put("password", p.user);
        JSONObject t = new JSONObject().put("enabled", true);
        String sni = q.optString("sni", "");
        if (!sni.isEmpty()) t.put("server_name", sni);
        ob.put("tls", t);
        return ob;
    }

    private static JSONObject sshOutbound(String body, JSONObject q) throws Exception {
        Parts p = split(body, 22);
        JSONObject ob = base("ssh", p.host, p.port)
                .put("user", p.user)
                .put("password", p.pass);
        return ob;
    }

    private static void applyTls(JSONObject ob, JSONObject q) throws Exception {
        String security = q.optString("security", "none");
        if (!"tls".equals(security) && !"reality".equals(security)) return;

        JSONObject t = new JSONObject().put("enabled", true);
        String sni = q.optString("sni", "");
        if (!sni.isEmpty()) t.put("server_name", sni);
        String alpn = q.optString("alpn", "");
        if (!alpn.isEmpty()) {
            JSONArray arr = new JSONArray();
            for (String a : alpn.split(",")) {
                if (!a.trim().isEmpty()) arr.put(a.trim());
            }
            t.put("alpn", arr);
        }
        String fp = q.optString("fp", "");
        if (!fp.isEmpty()) {
            t.put("utls", new JSONObject().put("enabled", true).put("fingerprint", fp));
        }
        if ("1".equals(q.optString("allowInsecure", "")) || "1".equals(q.optString("insecure", ""))) {
            t.put("insecure", true);
        }
        if ("reality".equals(security)) {
            JSONObject r = new JSONObject().put("enabled", true);
            String pbk = q.optString("pbk", "");
            if (!pbk.isEmpty()) r.put("public_key", pbk);
            String sid = q.optString("sid", "");
            if (!sid.isEmpty()) r.put("short_id", sid);
            t.put("reality", r);
        }
        ob.put("tls", t);
    }

    private static void applyTransport(JSONObject ob, JSONObject q) throws Exception {
        String type = q.optString("type", "");
        if (type.isEmpty() || "tcp".equals(type)) return;
        JSONObject tr;
        switch (type) {
            case "ws":
                tr = new JSONObject()
                        .put("type", "ws")
                        .put("path", orDefault(q.optString("path", ""), "/"))
                        .put("headers", new JSONObject().put("Host", q.optString("host", "")));
                break;
            case "grpc":
                tr = new JSONObject()
                        .put("type", "grpc")
                        .put("service_name", orDefault(q.optString("serviceName", ""), q.optString("path", "")));
                break;
            case "httpupgrade":
                tr = new JSONObject()
                        .put("type", "httpupgrade")
                        .put("path", orDefault(q.optString("path", ""), "/"))
                        .put("host", q.optString("host", ""));
                break;
            case "http":
                tr = new JSONObject().put("type", "http");
                break;
            default:
                return;
        }
        ob.put("transport", tr);
    }

    // ------------------------------------------------------------ 工具

    private static JSONObject parseQuery(String query) {
        JSONObject o = new JSONObject();
        if (query == null || query.isEmpty()) return o;
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            try {
                if (eq < 0) o.put(decode(pair), "");
                else o.put(decode(pair.substring(0, eq)), decode(pair.substring(eq + 1)));
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    private static String decode(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String tryB64(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            String normalized = s.replace('-', '+').replace('_', '/');
            int m = normalized.length() % 4;
            if (m != 0) {
                StringBuilder sb = new StringBuilder(normalized);
                for (int i = m; i < 4; i++) sb.append('=');
                normalized = sb.toString();
            }
            byte[] raw = android.util.Base64.decode(normalized, android.util.Base64.DEFAULT);
            String text = new String(raw, StandardCharsets.UTF_8);
            return text.contains(":") ? text : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String orDefault(String v, String def) {
        return v == null || v.isEmpty() ? def : v;
    }

    private static int reserveLoopbackPort() throws IOException {
        try (java.net.ServerSocket ss = new java.net.ServerSocket(0, 1,
                java.net.InetAddress.getByName("127.0.0.1"))) {
            return ss.getLocalPort();
        }
    }

    private static boolean canConnect(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String readTail(File f) {
        try {
            if (!f.exists()) return "";
            byte[] all = new byte[(int) Math.min(f.length(), 4096)];
            try (InputStream in = new java.io.FileInputStream(f)) {
                int read = in.read(all);
                if (read <= 0) return "";
                String s = new String(all, 0, read, StandardCharsets.UTF_8).trim();
                return s.length() > 500 ? s.substring(s.length() - 500) : s;
            }
        } catch (Exception e) {
            return "";
        }
    }

    private static void deleteTree(File f) {
        if (f == null) return;
        try {
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) for (File k : kids) deleteTree(k);
            }
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        } catch (Exception ignored) {
        }
    }

    /**
     * 从 APK 的 assets 里解出对应 ABI 的内核到私有目录。
     * assets 里的文件不是可执行位，必须落到 filesDir 再 chmod 700。
     */
    private static File extractBinary(Context context) throws IOException {
        String abi = pickAbi();
        if (abi == null) return null;
        String assetName = "core/sing-box-" + abi;
        File out = new File(context.getFilesDir(), "core-" + abi);
        if (out.exists() && out.length() > 1024 * 1024) {
            return out;   // 已解过
        }
        try (InputStream in = context.getAssets().open(assetName);
             OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
        //noinspection ResultOfMethodCallIgnored
        out.setExecutable(true, true);
        // 有些 ROM 忽略 setExecutable，补一刀 chmod
        try {
            Runtime.getRuntime().exec(new String[]{"chmod", "700", out.getAbsolutePath()}).waitFor();
        } catch (Exception ignored) {
        }
        return out;
    }

    private static String pickAbi() {
        for (String abi : Build.SUPPORTED_ABIS) {
            if ("arm64-v8a".equals(abi) || "armeabi-v7a".equals(abi) || "x86_64".equals(abi)) {
                return abi;
            }
        }
        return null;
    }
}