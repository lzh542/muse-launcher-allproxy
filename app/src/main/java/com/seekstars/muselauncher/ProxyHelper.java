package com.seekstars.muselauncher;

import android.content.Context;
import android.util.Log;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;

/** 按账号应用 WebView 代理；复杂协议先拉起内核降维成本机 SOCKS5。 */
public class ProxyHelper {
    private static final String TAG = "MuseProxy";
    private static ProxyController controller;
    private static final Executor EXEC = Runnable::run;
    private static String lastApplied;
    private static long lastAppliedAccountId = -1;
    private static final Map<Long, ProxyCoreManager.Instance> cores = new HashMap<>();
    private static Context appContext;
    private static String lastCoreError = "";

    private ProxyHelper() {
    }

    public static void init(Context context) {
        if (context != null) appContext = context.getApplicationContext();
    }

    public static boolean supported() {
        return WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE);
    }

    public static void apply(String proxy) {
        applyForAccount(-1L, proxy);
    }

    public static void applyForAccount(long accountId, String proxy) {
        if (!supported()) return;
        String trimmed = proxy == null ? "" : proxy.trim();

        if (!trimmed.isEmpty() && ProxyCoreManager.needsCore(trimmed)) {
            String resolved = resolveForAccount(accountId, trimmed);
            if (resolved == null || resolved.isEmpty()) {
                Log.w(TAG, "core unavailable, proxy NOT applied id=" + accountId);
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
                controller.clearProxyOverride(EXEC, () -> { });
                lastApplied = "";
            } else {
                ProxyConfig config = new ProxyConfig.Builder()
                        .addProxyRule(target)
                        .addDirect()
                        .build();
                controller.setProxyOverride(config, EXEC, () -> { });
                lastApplied = target;
            }
            lastAppliedAccountId = accountId;
            Log.i(TAG, "apply id=" + accountId + " proxy=" + sanitizeForLog(target));
        } catch (Exception ignored) {
        }
    }

    public static String resolveForAccount(long accountId, String proxy) {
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
        ProxyCoreManager.Instance running = cores.get(accountId);
        if (running != null && running.process.isAlive()) return running.socksAddress();
        stopCore(accountId);
        if (appContext == null) {
            lastCoreError = "应用上下文未初始化";
            return null;
        }
        try {
            ProxyCoreManager.Instance inst = ProxyCoreManager.start(appContext, trimmed);
            cores.put(accountId, inst);
            lastCoreError = "";
            Log.i(TAG, "core started id=" + accountId + " scheme=" + ProxyCoreManager.schemeOf(trimmed));
            return inst.socksAddress();
        } catch (Exception e) {
            lastCoreError = e.getMessage() == null ? e.toString() : e.getMessage();
            Log.w(TAG, "core failed id=" + accountId + " : " + lastCoreError);
            return null;
        }
    }

    public static void stopCore(long accountId) {
        ProxyCoreManager.Instance inst = cores.remove(accountId);
        if (inst != null) {
            try { inst.close(); } catch (Exception ignored) { }
        }
    }

    public static void stopAllCores() {
        for (Long id : new java.util.ArrayList<>(cores.keySet())) stopCore(id);
    }

    public static String getLastCoreError() {
        return lastCoreError;
    }

    public static long getLastAppliedAccountId() {
        return lastAppliedAccountId;
    }

    public static String sanitizeForLog(String proxy) {
        if (proxy == null || proxy.trim().isEmpty()) return "(direct)";
        String p = proxy.trim();
        int at = p.indexOf('@');
        if (at < 0) return p;
        int scheme = p.indexOf("://");
        String head = scheme >= 0 ? p.substring(0, scheme + 3) : "";
        return head + p.substring(at + 1);
    }

    public static String normalize(String p) {
        if (p.toLowerCase().contains("://")) return p;
        return "http://" + p;
    }
}
