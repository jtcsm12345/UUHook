package com.abu.uuhook;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * 静态接收器：UU 进程冷启动时发一个显式 CONFIG_REQUEST，系统把模块 App 拉起来，
 * 这里把当前开关回推过去。避免依赖 ContentProvider（LSPosed 会对目标 App 隐藏模块 provider，
 * 日志里表现为 "Unknown authority"）。
 */
public class ConfigReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (intent == null || !ConfigProvider.ACTION_REQUEST.equals(intent.getAction())) return;
        SharedPreferences sp = ctx.getSharedPreferences(ConfigProvider.PREFS, Context.MODE_PRIVATE);

        Intent reply = new Intent(ConfigProvider.ACTION_REPLY);
        reply.setPackage(ConfigProvider.TARGET_PKG);
        MainActivity.fill(reply, sp);
        ctx.sendBroadcast(reply);
    }
}
