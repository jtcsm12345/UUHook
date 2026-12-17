package com.abu.uuhook;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/**
 * 模块设置页。开关直接写 SharedPreferences，目标进程通过 ConfigProvider 读，改完即时生效。
 */
public class MainActivity extends Activity {

    private SharedPreferences sp;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = getSharedPreferences(ConfigProvider.PREFS, MODE_PRIVATE);

        // 固定浅色，跟随系统深色模式会让顶栏和开关看不清
        getWindow().setStatusBarColor(Color.parseColor("#F5F6F8"));
        getWindow().getDecorView().setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, dp(28), pad, dp(40));
        root.setBackgroundColor(Color.parseColor("#F5F6F8"));

        TextView title = new TextView(this);
        title.setText("UU Hook");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.parseColor("#111318"));
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("UU加速器「看广告得加速时长」免广告领取");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setTextColor(Color.parseColor("#6B7280"));
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(4);
        subLp.bottomMargin = dp(20);
        root.addView(sub, subLp);

        addSwitch(root, ConfigProvider.KEY_SKIP_AD,
                "免广告领时长",
                "开启后点「看广告得加速时长」，1～2 秒内直接到账。\n"
                        + "遇到非网易 lkgd 平台的轮次会秒退，点「重新观看」换一轮即可。");

        addSwitch(root, ConfigProvider.KEY_DIAG,
                "详细日志",
                "把链路写进 logcat（tag = UUHook），排查用。\n"
                        + "adb logcat -s UUHook");

        addSwitch(root, ConfigProvider.KEY_ANTIDETECT,
                "反检测兜底",
                "在 Java 层遮挡 Xposed 痕迹。易盾主要靠 native 检测，"
                        + "这项作用有限，出问题先关掉。");

        TextView tip = new TextView(this);
        tip.setText("使用前提\n"
                + "· LSPosed 里启用本模块，作用域勾选「UU加速器」\n"
                + "· 改完开关后，强制停止 UU 再打开一次\n"
                + "· 加速时长积累上限为 73 小时，按自然日消耗；到顶后点广告只会记进度、不加时长，"
                + "此时提示「发生网络问题获取时长失败」——必须先把时长用掉"
                + "（0 点只刷新进度，不清余额）\n"
                + "· 明细核对：UU → 免费加速时长 → 时长明细");
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tip.setTextColor(Color.parseColor("#6B7280"));
        tip.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams tipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tipLp.topMargin = dp(18);
        root.addView(tip, tipLp);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);

        // 打开设置页时同步一次当前配置给 UU 进程
        sendConfig();
    }

    static void fill(Intent i, SharedPreferences sp) {
        i.putExtra(ConfigProvider.KEY_SKIP_AD,
                sp.getBoolean(ConfigProvider.KEY_SKIP_AD, ConfigProvider.defaultFor(ConfigProvider.KEY_SKIP_AD)));
        i.putExtra(ConfigProvider.KEY_DIAG,
                sp.getBoolean(ConfigProvider.KEY_DIAG, ConfigProvider.defaultFor(ConfigProvider.KEY_DIAG)));
        i.putExtra(ConfigProvider.KEY_ANTIDETECT,
                sp.getBoolean(ConfigProvider.KEY_ANTIDETECT, ConfigProvider.defaultFor(ConfigProvider.KEY_ANTIDETECT)));
    }

    private void sendConfig() {
        Intent i = new Intent(ConfigProvider.ACTION_CHANGED);
        i.setPackage("com.netease.uu");
        fill(i, sp);
        sendBroadcast(i);
    }

    private void addSwitch(LinearLayout parent, final String key, String name, String desc) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        card.setPadding(p, dp(14), p, dp(14));
        card.setBackgroundColor(Color.WHITE);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = dp(12);
        parent.addView(card, cardLp);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView tvName = new TextView(this);
        tvName.setText(name);
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tvName.setTextColor(Color.parseColor("#111318"));
        tvName.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        head.addView(tvName, nameLp);

        final Switch sw = new Switch(this);
        sw.setChecked(sp.getBoolean(key, ConfigProvider.defaultFor(key)));
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                sp.edit().putBoolean(key, isChecked).apply();
                sendConfig();   // 点一下立刻推给 UU 进程
            }
        });
        head.addView(sw);
        card.addView(head);

        TextView tvDesc = new TextView(this);
        tvDesc.setText(desc);
        tvDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tvDesc.setTextColor(Color.parseColor("#6B7280"));
        tvDesc.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        descLp.topMargin = dp(6);
        card.addView(tvDesc, descLp);
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
