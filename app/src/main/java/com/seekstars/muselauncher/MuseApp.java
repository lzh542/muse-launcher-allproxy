package com.seekstars.muselauncher;

import android.app.Application;

/**
 * 应用入口。只做一件事：把 Application Context 交给 ProxyHelper，
 * 好让复杂协议（vmess/vless/trojan/...）能解出内核二进制并起进程。
 *
 * 放在 Application 而不是 Activity，是因为内核可能在任一账号切换时启动，
 * 不保证有 Activity 处于前台。
 */
public class MuseApp extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        ProxyHelper.attachContext(this);
    }

    @Override
    public void onTerminate() {
        // 只在模拟器上被调用，但保持对称清理，避免调试时的残留进程。
        ProxyHelper.stopAllCores();
        super.onTerminate();
    }
}