package com.seekstars.muselauncher;

import android.content.Context;
import android.util.Log;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * 按账号应用/清除 WebView 代理。
 * ProxyController 是 App 级全局开关，本应用同一时刻只有一个账号在前台，切换时应用对应代理即可。
 * proxy 为空表示清除覆盖，走系统网络。
 *
 * 复杂协议（vmess / vless / trojan / ss / hysteria / tuic / wireguard ...）：
 * WebView 的 ProxyController 只认 http/https/socks4/socks5，所以这里先拉起
 * sing-box 内核把分享链接降维成本机 SOCKS5，再把 WebView 指过去。
 * 一个账号一个内核进程，切号时旧进程必须被杀掉。
 *
 * 隔离纪律：
 * 1. 任何账号的 WebView 被激活 / 加载前，优先通过 applyForAccount() 按该账号重设代理；
 * 2. 每次应用代理记录脱敏日志（账号 id + 协议/主机/端口，绝不含账密）。
 */
public class ProxyHelper {
    private static final String TAG = "MuseProxy";

    private static ProxyController controller;
    private static final Executor EXEC = Runnable::run;

    /** 记录最近一次已下发给 ProxyController 的归一化值，避免 onResume 重复重置网络栈 */
    private static String lastApplied;

    /** 最近一次应用代理的账号 id（-1 表示未指定账号的通用调用） */
    private static long lastAppliedAccountId = -1;

    /** 每个账号当前运行的内核实例；key 是账号 id。 */
    private static final Map<Long, ProxyCoreManager.Instance> cores = new HashMap<>();

    /** 最近一次内核启动失败的原文，供 UI 显示。 */
    private static String lastCoreError = "";

    private ProxyHelper() {
    }

    /**
     * 取全局 Context。applyForAccount 有 8 处调用点，改签名风险大；
     * 这里在类加载时抓一次 application context 供内核启动使用。
     */
    private static Context appContext;

    public static void attachContext(Context context) {
        if (context != null) {
            appContext = context.getApplicationContext();
        }
    }

    private static Context ctx() {
        if (appContext != null) return appContext;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Method cur = at.getMethod("currentApplication");
            Object app = cur.invoke(null);
            if (app instanceof Context) {
                appContext = ((Context) app).getApplicationContext();
            }
        } catch (Exception ignored) {
        }
        return appContext;
    }

    public static boolean supported() {
        return WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE);
    }

    public static void apply(String proxy) {
        applyForAccount(-1L, proxy);
    }

    /**
     * 只负责「把地址下发给 WebView」这一步。复杂协议必须先用 {@link #resolveForAccount}
     * 起好内核，再把内核的 socks 地址传进来。
     */
    public static void applyForAccount(long accountId, String proxy) {
        if (!supported()) return;
        String trimmed = proxy == null ? "" : proxy.trim();

        // 复杂协议（vmess/vless/trojan/ss/...）先拉起内核，换成 127.0.0.1 的 socks 地址。
        // 内核起不来就什么都不下发（宁可断网也不漏流量），错误留给 UI 显示。
        if (!trimmed.isEmpty() && ProxyCoreManager.needsCore(trimmed)) {
            Context c = ctx();
            String resolved = c == null ? null : resolveForAccount(c, accountId, trimmed);
            if (resolved == null || resolved.isEmpty()) {
                Log.w(TAG, "core unavailable, proxy NOT applied for id=" + accountId
                        + " scheme=" + ProxyCoreManager.schemeOf(trimmed));
                return;
            }
            trimmed = resolved;
        } else if (!trimmed.isEmpty()) {
            stopCore(accountId);
        }

        String target = trimmed.isEmpty() ? "" : normalize(trimmed);
        if (target.equals(lastApplied) && accountId == lastAppliedAccountId) return;
        try {
            if (controller == null) controller = ProxyController.getInstance();
            if (target.isEmpty()) {
                controller.clearProxyOverride(EXEC, () -> {
                });
                lastApplied = "";
            } else {
                ProxyConfig config = new ProxyConfig.Builder()
                        .addProxyRule(target)
                        .addDirect()
                        .build();
                controller.setProxyOverride(config, EXEC, () -> {
                });
                lastApplied = target;
            }
            lastAppliedAccountId = accountId;
            Log.i(TAG, "apply id=" + accountId + " proxy=" + sanitizeForLog(target));
        } catch (Exception ignored) {
        }
    }

    /**
     * 把一个账号的代理地址变成 WebView 能用的地址。
     *
     * 原生协议（http/https/socks4/socks5/mixed）原样返回；
     * 复杂协议返回 127.0.0.1 上的 SOCKS5 地址，并在必要时拉起内核。
     *
     * 失败返回 null，并把原因放进 {@link #getLastCoreError()}。绝不静默退回直连。
     */
    public static String resolveForAccount(Context context, long accountId, String proxy) {
        if (proxy == null || proxy.trim().isEmpty()) {
            stopCore(accountId);
            return "";
        }
        String trimmed = proxy.trim();
        if (!ProxyCoreManager.needsCore(trimmed)) {
            stopCore(accountId);
            lastCoreError = "";
            return trimmed;
        }

        // 已经是这个账号正在跑的那个内核，直接复用，不重复起进程。
        ProxyCoreManager.Instance running = cores.get(accountId);
        if (running != null && running.process.isAlive()) {
            return running.socksAddress();
        }
        stopCore(accountId);

        try {
            ProxyCoreManager.Instance inst = ProxyCoreManager.start(context, trimmed);
            cores.put(accountId, inst);
            lastCoreError = "";
            Log.i(TAG, "core started for account " + accountId
                    + " scheme=" + ProxyCoreManager.schemeOf(trimmed));
            return inst.socksAddress();
        } catch (Exception e) {
            lastCoreError = e.getMessage() == null ? e.toString() : e.getMessage();
            Log.w(TAG, "core start failed for account " + accountId
                    + " scheme=" + ProxyCoreManager.schemeOf(trimmed) + " : " + lastCoreError);
            return null;
        }
    }

    /** 停掉某个账号的内核进程。切号、退出、改代理都要调。 */
    public static void stopCore(long accountId) {
        ProxyCoreManager.Instance inst = cores.remove(accountId);
        if (inst != null) {
            try {
                inst.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** 停掉所有内核（进程退出前调用，避免残留）。 */
    public static void stopAllCores() {
        for (Long id : new java.util.ArrayList<>(cores.keySet())) {
            stopCore(id);
        }
    }

    public static String getLastCoreError() {
        return lastCoreError;
    }

    /** 最近一次应用代理的账号 id（测试/日志用）。 */
    public static long getLastAppliedAccountId() {
        return lastAppliedAccountId;
    }

    /** 脱敏：只保留协议 + 主机 + 端口，去掉 user:pass@，空代理显示 (direct)。 */
    public static String sanitizeForLog(String proxy) {
        if (proxy == null || proxy.trim().isEmpty()) return "(direct)";
        String p = proxy.trim();
        int at = p.indexOf('@');
        if (at < 0) return p;
        int scheme = p.indexOf("://");
        String head = scheme >= 0 ? p.substring(0, scheme + 3) : "";
        return head + p.substring(at + 1);
    }

    /** 统一代理地址格式：补全 scheme（默认 http）。复杂协议原样保留。 */
    public static String normalize(String p) {
        String lower = p.toLowerCase();
        if (lower.contains("://")) {
            // 带 scheme 的地址一律原样返回；是否为 WebView 可识别由 ProxyCoreManager 判定。
            return p;
        }
        return "http://" + p;
    }
}