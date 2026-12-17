package com.abu.uuhook;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * 跨进程配置桥。
 *
 * 模块 App（com.abu.uuhook）里用 Switch 改 SharedPreferences；
 * 被注入的 UU 进程（com.netease.uu）通过 ContentResolver.call 读取。
 *
 * 为什么不用 XSharedPreferences：Android 7+ 之后 MODE_WORLD_READABLE 已废弃，
 * LSPosed 在 Android 11+ 也收紧了对其他应用数据目录的访问，
 * ContentProvider 是官方推荐的、唯一稳定的跨进程通路。
 */
public class ConfigProvider extends ContentProvider {

    public static final String AUTHORITY = "com.abu.uuhook.config";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY);
    public static final String PREFS = "uuconf";

    public static final String KEY_SKIP_AD = "uu_skip_ad";
    public static final String KEY_DIAG = "uu_diag";
    public static final String KEY_ANTIDETECT = "uu_antidetect";

    public static final String TARGET_PKG = "com.netease.uu";
    public static final String ACTION_CHANGED = "com.abu.uuhook.CONFIG_CHANGED";
    public static final String ACTION_REPLY = "com.abu.uuhook.CONFIG_REPLY";
    public static final String ACTION_REQUEST = "com.abu.uuhook.CONFIG_REQUEST";

    public static boolean defaultFor(String key) {
        // 探测日志默认开，其余默认关
        return KEY_DIAG.equals(key);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        if (getContext() == null || arg == null) return out;
        SharedPreferences sp = getContext().getSharedPreferences(PREFS, 0);

        if ("get".equals(method)) {
            out.putBoolean("value", sp.getBoolean(arg, defaultFor(arg)));
        } else if ("set".equals(method) && extras != null) {
            boolean v = extras.getBoolean("value", defaultFor(arg));
            sp.edit().putBoolean(arg, v).apply();
            out.putBoolean("value", v);
        }
        return out;
    }

    // ---------------- 以下为 ContentProvider 必需但本场景不使用的部分 ----------------

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
