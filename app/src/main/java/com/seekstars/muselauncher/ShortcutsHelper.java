package com.seekstars.muselauncher;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.util.Log;

import androidx.core.content.pm.ShortcutInfoCompat;
import androidx.core.content.pm.ShortcutManagerCompat;
import androidx.core.graphics.drawable.IconCompat;

import java.util.Collections;

/** 每账号 pinned shortcut；独立令牌允许 Release 安全打开账号，不开放调试操作。 */
final class ShortcutsHelper {
    static final String EXTRA_ACCOUNT = "shortcut_account";
    static final String EXTRA_POOL = "shortcut_pool";
    static final String EXTRA_TOKEN = "shortcut_token";

    private ShortcutsHelper() {
    }

    static Intent launchIntent(Context c, Account a) {
        return new Intent(c, MainActivity.class)
                .setAction(Intent.ACTION_VIEW)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(EXTRA_ACCOUNT, a.id)
                .putExtra(EXTRA_TOKEN, a.shortcutToken);
    }

    static Account resolve(AccountsStore store, Intent i) {
        if (!isShortcutIntent(i) || store == null) return null;
        Object id = i.getExtras().get(EXTRA_ACCOUNT);
        Object token = i.getExtras().get(EXTRA_TOKEN);
        if (!(id instanceof Long) || !(token instanceof String)) return null;
        Account a = store.findById((Long) id);
        return a != null && a.shortcutToken != null && !a.shortcutToken.isEmpty()
                && a.shortcutToken.equals(token) ? a : null;
    }

    static Intent launchPoolIntent(Context c, MergedPoolStore.MergedAccountPool pool) {
        return new Intent(c, MainActivity.class)
                .setAction(Intent.ACTION_VIEW)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(EXTRA_POOL, pool.id)
                .putExtra(EXTRA_TOKEN, pool.shortcutToken);
    }

    static MergedPoolStore.MergedAccountPool resolvePool(MergedPoolStore poolStore, Intent i) {
        if (!isPoolShortcutIntent(i) || poolStore == null) return null;
        String poolId = i.getStringExtra(EXTRA_POOL);
        String token = i.getStringExtra(EXTRA_TOKEN);
        if (poolId == null || poolId.isEmpty() || token == null || token.isEmpty()) return null;
        MergedPoolStore.MergedAccountPool p = poolStore.getPool(poolId);
        return p != null && p.shortcutToken != null && p.shortcutToken.equals(token) ? p : null;
    }

    static boolean isPoolShortcutIntent(Intent i) {
        return i != null && i.hasExtra(EXTRA_POOL);
    }

    static boolean isShortcutIntent(Intent i) {
        return i != null && (i.hasExtra(EXTRA_ACCOUNT) || i.hasExtra(EXTRA_POOL));
    }

    /** true 仅代表系统接受请求；是否固定由用户确认，已有 ID 必须显式更新。 */
    static boolean pin(Context c, Account a, Bitmap icon) {
        if (a.shortcutToken == null || a.shortcutToken.isEmpty()) return false;
        try {
            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(c)) return false;
            if (!refresh(c, a, icon)) return false;
            Intent callback = new Intent(c, ShortcutPinnedReceiver.class)
                    .setAction(c.getPackageName() + ".SHORTCUT_PINNED." + a.id)
                    .putExtra(EXTRA_ACCOUNT, a.id);
            PendingIntent pending = PendingIntent.getBroadcast(c, 0, callback,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            return ShortcutManagerCompat.requestPinShortcut(c, info(c, a, icon),
                    pending.getIntentSender());
        } catch (RuntimeException e) {
            Log.w("MuseShortcut", "pin failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    static void disable(Context c, long id) {
        try {
            ShortcutManagerCompat.disableShortcuts(c, Collections.singletonList("acct_" + id),
                    c.getString(R.string.toast_shortcut_invalid));
        } catch (RuntimeException e) {
            Log.w("MuseShortcut", "disable failed: " + e.getClass().getSimpleName());
        }
    }

    /** 未固定过直接跳过；null 图标仅更新名称；失败返回 false，不用再次 pin 假装更新。 */
    static boolean refresh(Context c, Account a, Bitmap icon) {
        try {
            ShortcutManager manager = c.getSystemService(ShortcutManager.class);
            if (manager == null) return true;
            String id = "acct_" + a.id;
            for (ShortcutInfo pinned : manager.getPinnedShortcuts()) {
                if (!id.equals(pinned.getId())) continue;
                if (!pinned.isEnabled())
                    manager.enableShortcuts(Collections.singletonList(id));
                return ShortcutManagerCompat.updateShortcuts(c,
                        Collections.singletonList(info(c, a, icon)));
            }
            return true;
        } catch (RuntimeException e) {
            Log.w("MuseShortcut", "update failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    /** 用户晚确认时，用最新配置刷新；确认期间已删除账号则禁用残留图标。 */
    static void onPinned(Context c, long id) {
        Account a = new AccountsStore(c).findById(id);
        if (a == null || a.shortcutToken == null) disable(c, id);
        else refresh(c, a, AvatarStore.shortcutIcon(c, a));
    }

    static boolean pinPool(Context c, MergedPoolStore.MergedAccountPool pool, Bitmap icon) {
        if (pool == null || pool.shortcutToken == null || pool.shortcutToken.isEmpty()) return false;
        try {
            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(c)) return false;
            if (!refreshPool(c, pool, icon)) return false;
            Intent callback = new Intent(c, ShortcutPinnedReceiver.class)
                    .setAction(c.getPackageName() + ".SHORTCUT_PINNED_POOL." + pool.id)
                    .putExtra(EXTRA_POOL, pool.id);
            PendingIntent pending = PendingIntent.getBroadcast(c, Math.abs(pool.id.hashCode()), callback,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            return ShortcutManagerCompat.requestPinShortcut(c, poolInfo(c, pool, icon),
                    pending.getIntentSender());
        } catch (RuntimeException e) {
            Log.w("MuseShortcut", "pinPool failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    static void disablePool(Context c, String poolId) {
        if (poolId == null || poolId.isEmpty()) return;
        try {
            ShortcutManagerCompat.disableShortcuts(c, Collections.singletonList("pool_" + poolId),
                    c.getString(R.string.toast_shortcut_invalid));
        } catch (RuntimeException e) {
            Log.w("MuseShortcut", "disablePool failed: " + e.getClass().getSimpleName());
        }
    }

    static boolean refreshPool(Context c, MergedPoolStore.MergedAccountPool pool, Bitmap icon) {
        if (pool == null) return false;
        try {
            ShortcutManager manager = c.getSystemService(ShortcutManager.class);
            if (manager == null) return true;
            String id = "pool_" + pool.id;
            for (ShortcutInfo pinned : manager.getPinnedShortcuts()) {
                if (!id.equals(pinned.getId())) continue;
                if (!pinned.isEnabled())
                    manager.enableShortcuts(Collections.singletonList(id));
                return ShortcutManagerCompat.updateShortcuts(c,
                        Collections.singletonList(poolInfo(c, pool, icon)));
            }
            return true;
        } catch (RuntimeException e) {
            Log.w("MuseShortcut", "refreshPool failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    static void onPoolPinned(Context c, String poolId) {
        try {
            MergedPoolStore ps = new MergedPoolStore(new java.io.File(c.getFilesDir(), "merged_pools"));
            MergedPoolStore.MergedAccountPool pool = ps.getPool(poolId);
            if (pool == null || pool.shortcutToken == null || pool.shortcutToken.isEmpty()) {
                disablePool(c, poolId);
            } else {
                AccountsStore accs = new AccountsStore(c);
                Account fb = accs.findById(pool.activeAccountId);
                refreshPool(c, pool, AvatarStore.poolShortcutIcon(c, pool, fb));
            }
        } catch (Exception ignored) {
        }
    }

    private static ShortcutInfoCompat poolInfo(Context c, MergedPoolStore.MergedAccountPool pool, Bitmap icon) {
        ShortcutInfoCompat.Builder builder = new ShortcutInfoCompat.Builder(c, "pool_" + pool.id)
                .setShortLabel(pool.name).setLongLabel(pool.name).setIntent(launchPoolIntent(c, pool));
        if (icon != null) builder.setIcon(IconCompat.createWithBitmap(icon));
        return builder.build();
    }

    private static ShortcutInfoCompat info(Context c, Account a, Bitmap icon) {
        ShortcutInfoCompat.Builder builder = new ShortcutInfoCompat.Builder(c, "acct_" + a.id)
                .setShortLabel(a.name).setLongLabel(a.name).setIntent(launchIntent(c, a));
        if (icon != null) builder.setIcon(IconCompat.createWithBitmap(icon));
        return builder.build();
    }
}
