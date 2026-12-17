package com.abu.uuhook;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.webkit.WebView;

import java.io.File;
import java.io.FileWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * UU加速器「看视频领加速时长」探测 + 实验性免广告模块。
 *
 * 设计目标有两个，先探测再干预：
 *   阶段一（uu_diag=1, uu_skip_ad=0）
 *     把 UU 的领奖链路完整打出来：RewardVideoActivity 生命周期、进度条 View 的数据注入、
 *     广告 SDK 回调（穿山甲 / 快手 / 优量汇 / 百度 / 网易 neadfusion-luckygourd）、
 *     领奖请求与响应 JSON。
 *   阶段二（uu_skip_ad=1）
 *     拿到广告回调 listener 后，跳过真实播放，按反射默认参数主动触发 onRewardVerify /
 *     onRewardArrived / onReward，并关闭广告 Activity。
 *
 * 关键前提：UU 是网易易盾（dexshell 2.2.3.7）+ VirtualApp，业务代码全部在加密 dex 里。
 * 本模块不做脱壳：所有 hook 都基于「运行时已加载的真类」，因此不需要静态看到代码，
 * 只需要类名 —— 类名来自 AndroidManifest（明文）与各广告 SDK 的公开类名。
 *
 * 风险：易盾会在 native 层检测 Xposed/LSPosed。若装上后点「看视频」一条日志都没有，
 * 说明注入被壳清掉或进程被判定异常，先解决存活问题（见 README 第 4 节）。
 */
public class HookEntry implements IXposedHookLoadPackage {

    private static final String TAG = "UUHook";
    private static final String PKG = "com.netease.uu";

    // ---------- UU 侧目标（来自 AndroidManifest.xml，明文） ----------
    private static final String CLS_REWARD_ACTIVITY = "com.netease.uu.activity.RewardVideoActivity";
    private static final String CLS_REWARD_DETAILS_ACTIVITY = "com.netease.uu.activity.RewardVideoDetailsActivity";
    private static final String CLS_PROGRESS_VIEW = "com.netease.uu.widget.RewardVideoProgressView";
    private static final String CLS_PROGRESS_LABEL = "com.netease.uu.widget.RewardVideoProgressLabelView";

    // ---------- 广告 SDK 类名前缀：命中就挂回调 ----------
    private static final String[] AD_SDK_PREFIXES = {
            "com.bytedance.sdk.openadsdk",        // 穿山甲 Pangle
            "com.bykv",                            // 穿山甲底层
            "com.kwad.sdk",                        // 快手联盟
            "com.qq.e.",                           // 优量汇 GDT
            "com.baidu.mobads",                    // 百度联盟
            "com.netease.cloudmusic.neadfusion",   // 网易自研 lkgd(福袋)
            "com.bytedance.msdk",                  // 穿山甲聚合
            "com.pangle"
    };

    /** 广告 Activity 特征（用于自动关闭广告页） */
    private static final String[] AD_ACTIVITY_HINTS = {
            "bytedance.sdk.openadsdk", "kwad.sdk.api.proxy", "qq.e.tg", "qq.e.ads",
            "baidu.mobads", "neadfusion.luckygourd"
    };

    /** 需要观察的广告 SDK 方法名关键字（小写包含匹配） */
    private static final String[] AD_METHOD_HINTS = {
            "show", "load", "request", "reward", "verify", "arrived", "complete",
            "finish", "close", "play", "callback", "cached", "cache"
    };

    private static final Set<String> HOOKED_CLASSES =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Set<String> HOOKED_METHODS =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Set<String> CANDIDATE_LISTENERS =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Set<String> DUMPED =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static volatile ClassLoader sClassLoader;
    private static volatile Context sAppCtx;
    private static volatile Activity sLastAdActivity;
    /** 本轮广告是否来自非网易 lkgd 平台（快手/百度/穿山甲这些带服务端验证，伪造无效） */
    private static volatile boolean sNonLkgdRound = false;
    private static volatile boolean sRewardPageSeen = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG.equals(lp.packageName)) return;

        log("hook entry, process=" + lp.processName + " pid=" + android.os.Process.myPid());
        sClassLoader = lp.classLoader;

        // 壳的 Application 仍是 Application 子类，attach 一定会走
        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Context ctx = (Context) param.args[0];
                    if (ctx != null) sAppCtx = ctx;
                    installAll(lp.classLoader);
                }
            });
        } catch (Throwable t) {
            log("hook Application.attach failed: " + t);
        }

        // 全局 Activity 钩子：加固场景下业务类加载晚，靠 Activity 生命周期触发懒安装最稳
        try {
            XposedBridge.hookAllMethods(Activity.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Activity act = (Activity) param.thisObject;
                    String name = act.getClass().getName();
                    if (!name.startsWith("com.netease.uu") && !isAdActivity(name)) return;

                    if (isAdActivity(name)) {
                        sLastAdActivity = act;
                        dumpInstanceFields(act);
                        hookAllDeclaredMethods(act.getClass());
                        final boolean isLkgd = name.contains("LuckyGourdAd");
                        sNonLkgdRound = !isLkgd;
                        log("ad activity onCreate: " + name + " lkgd=" + isLkgd + " skip_ad=" + flag("uu_skip_ad", true));

                        // 2026-11-10 修正：之前把非 lkgd 平台（穿山甲/快手/百度/优量汇）一律秒退，
                        // 理由是"带 S2S 校验，伪造必被拒"。但 11-08 实证服务端只看客户端 onAdReward，
                        // 11-10 连点 4 次全是第三方平台、全被自己挡掉，一次都没领到。
                        // 现在统一尝试伪造，不再按平台放弃；fireReward / fireClose 走同一套流程。
                        if (!isLkgd) {
                            // 2026-11-10 补：快手（kwad）那轮根本不会回调 loadReward$1.onAdShow，
                            // 只能靠图片加载完成误触发 -> 打给了没有 onAdReward 的对象，白跑。
                            // 这里改成"广告页一创建就直接对缓存的奖励监听器发奖"，各平台通吃。
                            //
                            // 2026-11-10 再修：1.5s 就发太早了 —— 百度那轮（bidPrice=31230）
                            // onCreate 后 0.9s 就 FIRE，广告还没真正曝光、上报没发出去，
                            // 服务端 POST /v3/ad/reward 判为无效，前后端弹"网络问题获取时长失败"。
                            // 而穿山甲成功那轮是先有真实 onAdShow 再发的。
                            // 所以兜底延迟拉到 4s，让 onAdShow 那条路先跑（fireRewardOnce 去重）。
                            final Object target = sRewardListener;
                            log("非 lkgd 广告轮次 -> 4s 后兜底发奖, target="
                                    + (target == null ? "null" : shortName(target.getClass())));
                            if (target != null) {
                                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        fireRewardOnce(target);
                                    }
                                }, 4000L);
                            }
                        }
                        if (name.contains("LuckyGourdAdRewardVideo")) {
                            scheduleSkipAd(act);
                        }
                    }
                    if (name.equals(CLS_REWARD_ACTIVITY) || name.equals(CLS_REWARD_DETAILS_ACTIVITY)) {
                        if (!sRewardPageSeen) {
                            sRewardPageSeen = true;
                            log(">>> reward page opened: " + name);
                        }
                        hookRewardActivity(act.getClass(), act.getClassLoader());
                    }
                    ensureLazyInstall(act.getClassLoader());
                }
            });
        } catch (Throwable t) {
            log("hook Activity.onCreate failed: " + t);
        }
    }

    // ======================================================================
    // 安装
    // ======================================================================

    private static void installAll(ClassLoader cl) {
        if (cl != null) sClassLoader = cl;
        if (!INSTALLED.compareAndSet(false, true)) return;

        log("installAll classLoader=" + cl + " diag=" + flag("uu_diag", true) + " skip_ad=" + flag("uu_skip_ad", true));

        // 业务类可能还没解密加载，先挂类加载观察器
        hookClassLoader(cl);

        // 广告 SDK 日志（SDK 自身有 Log 输出，先借它看链路）
        hookSdkLogs();

        // 网络层
        hookOkHttp(cl);
        hookOkHttpResponse(cl);
        hookUrlConnection();

        // 反检测兜底
        hookAntiDetect();

        installConfigReceiver(sAppCtx);
        diagFileAccess();
    }

    // ======================================================================
    // 配置主通道：显式广播（ContentProvider 会被 LSPosed 对目标 App 隐藏）
    // ======================================================================

    private static volatile Boolean sSkipAd;
    private static volatile Boolean sDiag;
    private static volatile Boolean sAntiDetect;
    private static final AtomicBoolean sConfigReceiverInstalled = new AtomicBoolean(false);

    private static void installConfigReceiver(final Context ctx) {
        if (ctx == null || !sConfigReceiverInstalled.compareAndSet(false, true)) return;

        // 通道都可能不通，先把 UU 自己目录里的缓存读进来（这是最可靠的一层）
        loadCachedConfig(ctx);

        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(ConfigProvider.ACTION_CHANGED);
            filter.addAction(ConfigProvider.ACTION_REPLY);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent i) {
                    applyConfig(c, i);
                }
            };
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(receiver, filter);
            }

            // 冷启动时主动向模块 App 要一次当前配置（显式广播可拉起静态接收器）
            Intent req = new Intent(ConfigProvider.ACTION_REQUEST);
            req.setPackage("com.abu.uuhook");
            // 模块 App 若从未被打开过会处于 stopped 状态，不加这个 flag 静态接收器收不到
            req.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            ctx.sendBroadcast(req);
            log("config receiver installed, CONFIG_REQUEST sent");
        } catch (Throwable t) {
            log("config receiver fail: " + t);
        }
    }

    private static void applyConfig(Context ctx, Intent i) {
        if (i == null) return;
        if (i.hasExtra(ConfigProvider.KEY_SKIP_AD))
            sSkipAd = i.getBooleanExtra(ConfigProvider.KEY_SKIP_AD, false);
        if (i.hasExtra(ConfigProvider.KEY_DIAG))
            sDiag = i.getBooleanExtra(ConfigProvider.KEY_DIAG, true);
        if (i.hasExtra(ConfigProvider.KEY_ANTIDETECT))
            sAntiDetect = i.getBooleanExtra(ConfigProvider.KEY_ANTIDETECT, false);
        FLAG_CACHE.clear();
        log("CONFIG received: skip_ad=" + sSkipAd + " diag=" + sDiag + " anti=" + sAntiDetect);
        saveCachedConfig(ctx);
    }

    /**
     * 配置缓存在 UU 自己的 files 目录里。
     * 只要成功推送过一次，之后 UU 冷启动不依赖任何跨进程通道就能拿到开关。
     */
    private static void loadCachedConfig(Context ctx) {
        try {
            java.io.File f = new java.io.File(ctx.getFilesDir(), "uuhook.conf");
            if (f.exists()) {
                java.util.Properties p = new java.util.Properties();
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                p.load(in);
                in.close();
                sSkipAd = Boolean.parseBoolean(p.getProperty(ConfigProvider.KEY_SKIP_AD, "true"));
                sDiag = Boolean.parseBoolean(p.getProperty(ConfigProvider.KEY_DIAG, "true"));
                sAntiDetect = Boolean.parseBoolean(p.getProperty(ConfigProvider.KEY_ANTIDETECT, "false"));
                log("CONFIG cache loaded: skip_ad=" + sSkipAd + " diag=" + sDiag);
                return;
            }
        } catch (Throwable t) {
            log("CONFIG cache load fail: " + t);
        }
        // 没有任何配置时默认开启免广告（装这个模块就是为了它）
        sSkipAd = Boolean.TRUE;
        sDiag = Boolean.TRUE;
        sAntiDetect = Boolean.FALSE;
        log("CONFIG cache missing -> default skip_ad=ON");
    }

    private static void saveCachedConfig(Context ctx) {
        if (ctx == null) return;
        try {
            java.util.Properties p = new java.util.Properties();
            p.setProperty(ConfigProvider.KEY_SKIP_AD, String.valueOf(Boolean.TRUE.equals(sSkipAd)));
            p.setProperty(ConfigProvider.KEY_DIAG, String.valueOf(!Boolean.FALSE.equals(sDiag)));
            p.setProperty(ConfigProvider.KEY_ANTIDETECT, String.valueOf(Boolean.TRUE.equals(sAntiDetect)));
            java.io.FileOutputStream out = ctx.openFileOutput("uuhook.conf", Context.MODE_PRIVATE);
            p.store(out, null);
            out.close();
            log("CONFIG cache saved");
        } catch (Throwable t) {
            log("CONFIG cache save fail: " + t);
        }
    }

    private static Boolean memoryFlag(String key) {
        if (ConfigProvider.KEY_SKIP_AD.equals(key)) return sSkipAd;
        if (ConfigProvider.KEY_DIAG.equals(key)) return sDiag;
        if (ConfigProvider.KEY_ANTIDETECT.equals(key)) return sAntiDetect;
        return null;
    }

    /** 诊断：在 UU 进程里能不能直接读到模块 App 的 SharedPreferences */
    private static void diagFileAccess() {
        String[] paths = {
                "/data/data/com.abu.uuhook/shared_prefs/uuconf.xml",
                "/data/user/0/com.abu.uuhook/shared_prefs/uuconf.xml"
        };
        for (String p : paths) {
            try {
                java.io.File f = new java.io.File(p);
                log("FILE " + p + " exists=" + f.exists() + " canRead=" + f.canRead());
                if (f.canRead()) {
                    byte[] b = new byte[(int) f.length()];
                    java.io.FileInputStream in = new java.io.FileInputStream(f);
                    int n = in.read(b);
                    in.close();
                    log("FILE content=" + new String(b, 0, Math.max(n, 0), "UTF-8"));
                }
            } catch (Throwable t) {
                log("FILE " + p + " FAIL " + t);
            }
        }
        try {
            java.io.File f = new java.io.File("/data/local/tmp/uuhook_probe");
            boolean ok = f.createNewFile();
            log("TMP writable=" + ok + " path=" + f.getAbsolutePath());
            if (ok) f.delete();
        } catch (Throwable t) {
            log("TMP FAIL " + t);
        }
    }

    /** Activity 出现后补挂业务类 hook（此时 dex 一定已解密） */
    private static void ensureLazyInstall(ClassLoader cl) {
        enableWebViewDebug();
        hookRewardProgressView(cl);
        hookKnownAdSdkClasses(cl);
    }

    private static void enableWebViewDebug() {
        try {
            WebView.setWebContentsDebuggingEnabled(true);
            log("WebView debugging enabled");
        } catch (Throwable t) {
            log("enable webview debug failed: " + t);
        }
    }

    /** 借广告 SDK 自己的 Log 输出看链路（SDK 一般会把 reward/verify/complete 打出来） */
    private static void hookSdkLogs() {
        for (final String level : new String[]{"d", "i", "w", "e"}) {
            if (!HOOKED_METHODS.add("Log." + level)) continue;
            try {
                XposedHelpers.findAndHookMethod(Log.class, level, String.class, String.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!flag("uu_diag", true)) return;
                        String tag = String.valueOf(param.args[0]);
                        String msg = String.valueOf(param.args[1]);
                        String t = tag.toLowerCase();
                        boolean tagHit = t.contains("pangle") || t.contains("csj") || t.contains("ttad")
                                || t.contains("kwad") || t.contains("ksad") || t.contains("lkgd")
                                || t.contains("neadfusion") || t.contains("reward") || t.contains("uu_ad");
                        if (!tagHit) return;
                        String m = msg.toLowerCase();
                        boolean msgHit = m.contains("reward") || m.contains("verify") || m.contains("hasrewarded")
                                || m.contains("complete") || m.contains("show") || m.contains("error")
                                || m.contains("arrived");
                        if (!msgHit) return;
                        log("SDKLOG." + level + "/" + tag + " " + (msg.length() > 220 ? msg.substring(0, 220) : msg));
                    }
                });
            } catch (Throwable ignored) {
            }
        }
        log("sdk log hooks installed");
    }

    // ======================================================================
    // 1. ClassLoader 观察：所有广告 SDK 类一加载就挂回调
    // ======================================================================

    private static void hookClassLoader(ClassLoader cl) {
        try {
            XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object result = param.getResult();
                    if (!(result instanceof Class)) return;
                    Class<?> c = (Class<?>) result;
                    String name = c.getName();
                    if (!isAdSdkClass(name) && !isInterestingOwnClass(name)) return;
                    if (!HOOKED_CLASSES.add(name)) return;
                    dumpClassShape(c);
                    if (isAdSdkClass(name)) hookAdSdkClass(c);
                    if (name.contains("NEAdFusionCloudMusicSPIRewardAdapter")) hookCloudMusicRewardAdapter(c);
                }
            });
            log("ClassLoader.loadClass hooked");
        } catch (Throwable t) {
            log("hook ClassLoader failed: " + t);
        }
    }

    /** UU 自己的业务类和 neadfusion 广告 SDK 的类形状（类名 + 实现的接口）最有用 */
    private static boolean isInterestingOwnClass(String name) {
        if (name.startsWith("com.netease.cloudmusic.neadfusion")) return true;
        if (!name.startsWith("com.netease.uu.")) return false;
        String lower = name.toLowerCase();
        return lower.contains("reward") || lower.contains("incentive") || lower.contains("ad")
                || lower.contains("video") || lower.contains("boost");
    }

    private static void dumpClassShape(Class<?> c) {
        if (!flag("uu_diag", true)) return;
        if (DUMPED.size() > 1200) return;
        if (!DUMPED.add(c.getName())) return;
        StringBuilder sb = new StringBuilder("CLASS ").append(c.getName());
        Class<?> sup = c.getSuperclass();
        if (sup != null && sup != Object.class) sb.append(" extends ").append(sup.getName());
        Class<?>[] ifs = c.getInterfaces();
        if (ifs.length > 0) {
            sb.append(" impl[");
            for (int i = 0; i < ifs.length; i++) {
                if (i > 0) sb.append(", ");
                sb.append(shortName(ifs[i]));
            }
            sb.append(']');
        }
        log(sb.toString());
    }

    private static void hookKnownAdSdkClasses(ClassLoader cl) {
        // 常见的聚合入口，提前挂上，避免 loadClass 观察漏掉早期加载
        String[] known = {
                "com.bytedance.sdk.openadsdk.TTRewardVideoAd",
                "com.bytedance.sdk.openadsdk.TTAdNative",
                "com.bytedance.sdk.openadsdk.TTAdNative$RewardVideoAdListener",
                "com.bytedance.sdk.openadsdk.TTRewardVideoAd$RewardAdInteractionListener",
                "com.kwad.sdk.api.KsRewardVideoAd",
                "com.kwad.sdk.api.KsAdSDK",
                "com.qq.e.ads.rewardvideo.RewardVideoAD",
                "com.qq.e.ads.rewardvideo.RewardVideoADListener",
                "com.baidu.mobads.sdk.api.RewardVideoAd",
                "com.netease.cloudmusic.neadfusion.luckygourd.ui.LuckyGourdAdActivity",
                "com.netease.cloudmusic.neadfusion.luckygourd.ui.LuckyGourdAdRewardVideoActivity",
                "com.netease.cloudmusic.neadfusion.cloudmusic.spi.NEAdFusionCloudMusicSPIRewardAdapter"
        };
        for (String n : known) {
            Class<?> c = findClass(n, cl);
            if (c != null && HOOKED_CLASSES.add(n)) {
                log("known sdk class found: " + n);
                if (n.contains("NEAdFusionCloudMusicSPIRewardAdapter")) hookCloudMusicRewardAdapter(c);
                else hookAdSdkClass(c);
            }
        }
    }

    /**
     * 挂一个广告 SDK 类：只 hook 方法名命中 AD_METHOD_HINTS 的方法，
     * 并在参数里发现 listener 时转交 considerListener()。
     */
    private static void hookAdSdkClass(final Class<?> clazz) {
        // Provider / Activity / Service 里的方法不是广告回调，hook 它们只有噪音和风险
        String simple = clazz.getSimpleName();
        if (simple.endsWith("Provider") || simple.endsWith("Activity")
                || simple.endsWith("Service") || simple.endsWith("Receiver")
                || simple.endsWith("FileProvider")) {
            return;
        }
        final StringBuilder hooked = new StringBuilder();
        int count = 0;
        for (final Method m : clazz.getDeclaredMethods()) {
            if (count >= 60) break;
            if (Modifier.isAbstract(m.getModifiers())) continue;
            if (m.isSynthetic() || m.isBridge()) continue;
            String lower = m.getName().toLowerCase();
            // getter 噪音太大（getDownloadUrl 命中 load、getRequestId 命中 request），只留奖励相关的
            if (lower.startsWith("get") || lower.startsWith("set") || lower.startsWith("is") || lower.startsWith("has")) {
                boolean keep = lower.contains("reward") || lower.contains("incentive")
                        || lower.contains("verify") || lower.contains("arrived");
                if (!keep) continue;
            }
            boolean hit = false;
            for (String h : AD_METHOD_HINTS) {
                if (lower.contains(h)) { hit = true; break; }
            }
            if (!hit) continue;

            String key = clazz.getName() + "#" + m.getName() + Arrays.toString(m.getParameterTypes());
            if (!HOOKED_METHODS.add(key)) continue;
            count++;
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!flag("uu_diag", true)) return;
                        log("SDK " + shortName(clazz) + "." + m.getName() + summarize(param.args));
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        for (Object arg : param.args) {
                            considerListener(arg, clazz.getName() + "." + m.getName());
                        }
                        if (sLastAdActivity == null && param.thisObject instanceof Activity) {
                            sLastAdActivity = (Activity) param.thisObject;
                        }
                    }
                });
                hooked.append(m.getName()).append(' ');
            } catch (Throwable ignored) {
            }
        }
        if (hooked.length() > 0) log("hooked sdk " + clazz.getName() + " -> " + hooked.toString().trim());
    }

    /** 发现 listener/callback 实例，就把它的全部方法打出来（并注册自动发奖钩子） */
    private static void considerListener(Object obj, String from) {
        if (obj == null) return;
        // Application/Context 实现了 ComponentCallbacks，会被误判成广告回调，且方法调用量巨大
        if (obj instanceof android.app.Application || obj instanceof android.content.Context) return;
        Class<?> c = obj.getClass();
        String name = c.getName();
        if (name.startsWith("java.") || name.startsWith("android.")) return;
        if (name.contains("dexshell") || name.contains("ProxyApplication")) return;

        boolean looksListener = name.toLowerCase().contains("reward")
                || name.toLowerCase().contains("listener")
                || name.toLowerCase().contains("callback")
                || name.toLowerCase().contains("incentive")
                || implementsInteresting(c);
        if (!looksListener) return;
        if (!CANDIDATE_LISTENERS.add(name + "@" + System.identityHashCode(obj))) return;

        log(">>> listener candidate: " + name + " from=" + from);

        final Object listener = obj;
        List<String> hooked = new ArrayList<>();
        for (final Method m : c.getMethods()) {
            if (Modifier.isAbstract(m.getModifiers())) continue;
            List<Object> typeList = new ArrayList<>();
            for (Class<?> t : m.getParameterTypes()) typeList.add(t);
            typeList.add(new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    String mn = m.getName().toLowerCase();
                    // 竞价阶段各平台各回一条 Response，价高者中标。
                    // 只在 onAdLoaded 上抓，且按 price 取最大值，等价于 UU 的"中标"判定。
                    if (mn.equals("onadloaded") && param.args.length >= 1) {
                        rememberBidResponse(param.args[0]);
                    }
                    if (!flag("uu_diag", true) && !isRewardOrClose(mn)) return;
                    log("CB " + shortName(m.getDeclaringClass()) + "." + m.getName() + summarize(param.args));
                    if (flag("uu_skip_ad", true)) {
                        onAdCallback(listener, m.getName());
                    }
                }
            });
            try {
                XposedHelpers.findAndHookMethod(c, m.getName(), typeList.toArray());
                hooked.add(m.getName());
            } catch (Throwable ignored) {
            }
        }
        if (!hooked.isEmpty()) log("hooked listener " + name + " methods=" + hooked);
        // 记住 UU 侧真正吃 onAdReward 的监听器，广告页一创建就靠它发奖
        if (name.contains("loadReward")) {
            sRewardListener = obj;
            log("记住奖励监听器: " + shortName(c));
        }
    }

    /** 本轮是否已经发过奖 —— 三条触发路径（onAdShow / 广告页创建 / 图片回调）共用 */
    private static void fireRewardOnce(Object listener) {
        if (listener == null) return;
        if (sFiredThisRound) {
            log("本轮已发过奖，跳过");
            return;
        }
        sFiredThisRound = true;
        fireReward(listener);
    }

    /** 这个对象到底是不是"吃奖励的监听器"：有没有 onAdReward / onAdRewardArrived 这类方法 */
    private static boolean hasRewardMethod(Object listener) {
        if (listener == null) return false;
        try {
            for (Method m : listener.getClass().getMethods()) {
                String n = m.getName().toLowerCase();
                if (m.getReturnType() == void.class && n.contains("reward")) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 记住竞价中标的那条 Response：同一次 loadRewardAd 会收到多条 onAdLoaded，
     * UU 只播最高价那条，所以这里按 price 取最大。
     */
    private static void rememberBidResponse(Object resp) {
        if (resp == null) return;
        String cn = resp.getClass().getName();
        if (!cn.contains("RewardResponse")) return;
        int price = readIntSmart(resp, "price");
        if (price < 0) price = 0;
        int cur = sLastRewardPrice;
        if (sLastRewardResponse == null || price >= cur) {
            sLastRewardResponse = resp;
            sLastRewardPrice = price;
            log("竞价记录: price=" + price + " resp=" + brief(resp));
        }
    }

    private static int readIntSmart(Object o, String name) {
        if (o == null) return -1;
        Object v = readField(o.getClass(), o, name);
        if (v instanceof Number) return ((Number) v).intValue();
        try {
            String cap = Character.toUpperCase(name.charAt(0)) + name.substring(1);
            Method m = o.getClass().getMethod("get" + cap);
            Object r = m.invoke(o);
            if (r instanceof Number) return ((Number) r).intValue();
        } catch (Throwable ignored) {
        }
        return -1;
    }

    // ======================================================================
    // 2. UU 领奖页：RewardVideoActivity / 进度条 View
    // ======================================================================

    private static void hookRewardActivity(Class<?> actClass, ClassLoader cl) {
        String key = "ACT:" + actClass.getName();
        if (!HOOKED_CLASSES.add(key)) return;

        for (final Method m : actClass.getDeclaredMethods()) {
            if (m.isSynthetic() || m.isBridge()) continue;
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!flag("uu_diag", true)) return;
                        log("ACT." + m.getName() + summarize(param.args));
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!flag("uu_diag", true)) return;
                        if (param.getResult() == null) return;
                        log("ACT." + m.getName() + " -> " + brief(param.getResult()));
                    }
                });
            } catch (Throwable ignored) {
            }
        }
        log("hooked reward activity methods: " + actClass.getName());

        // 进度条 View：UU 用它渲染"看几条视频"的阶段进度，数据一定从这里进来
        hookRewardProgressView(cl);
    }

    private static void hookRewardProgressView(ClassLoader cl) {
        for (String n : new String[]{CLS_PROGRESS_VIEW, CLS_PROGRESS_LABEL}) {
            Class<?> c = findClass(n, cl);
            if (c == null) continue;
            if (!HOOKED_CLASSES.add("VIEW:" + n)) continue;
            final Class<?> viewClass = c;
            for (final Method m : c.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge()) continue;
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!flag("uu_diag", true)) return;
                            log("VIEW." + shortName(viewClass) + "." + m.getName() + summarize(param.args));
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
            log("hooked progress view: " + n);
        }
    }

    /** 打印广告 Activity 实例的字段：里面一定躺着 listener（类型名就是我们要找的回调接口） */
    private static void dumpInstanceFields(Object obj) {
        if (!flag("uu_diag", true)) return;
        StringBuilder sb = new StringBuilder("FIELDS ").append(shortName(obj.getClass())).append(": ");
        int n = 0;
        for (java.lang.reflect.Field f : obj.getClass().getDeclaredFields()) {
            if (n >= 25) break;
            sb.append(f.getName()).append(':').append(shortName(f.getType())).append(' ');
            if (f.getType().isInterface()) {
                sb.append("[IFACE] ");
                dumpInterfaceMethods(f.getType());
                // 试试能不能读到实现类，能读到就是 UU 传进来的真 listener
                try {
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v != null) log("LISTENER " + f.getName() + " = " + v.getClass().getName());
                } catch (Throwable ignored) {
                }
            }
            n++;
        }
        log(sb.toString());
    }

    private static final Set<String> INTERFACE_DUMPED =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /** 接口的全部方法签名 —— 决定"奖励回调"到底该调哪个方法 */
    private static void dumpInterfaceMethods(Class<?> itf) {
        if (!INTERFACE_DUMPED.add(itf.getName())) return;
        StringBuilder sb = new StringBuilder("IFACE ").append(itf.getName()).append(" -> ");
        for (Method m : itf.getMethods()) {
            sb.append(m.getName()).append('(');
            Class<?>[] ps = m.getParameterTypes();
            for (int i = 0; i < ps.length; i++) {
                if (i > 0) sb.append(',');
                sb.append(shortName(ps[i]));
            }
            sb.append(')');
            if (m.getReturnType() != void.class) sb.append(':').append(shortName(m.getReturnType()));
            sb.append(' ');
        }
        log(sb.toString());
    }

    /** hook 一个类的全部方法（广告 Activity 用，看生命周期与发奖动作的先后） */
    private static void hookAllDeclaredMethods(final Class<?> c) {
        String key = "ALL:" + c.getName();
        if (!HOOKED_CLASSES.add(key)) return;
        int count = 0;
        for (final Method m : c.getDeclaredMethods()) {
            if (m.isSynthetic() || m.isBridge()) continue;
            if (count >= 80) break;
            count++;
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String n = m.getName();
                        // rightsGainMethod=4 的广告是"点击后停留 N 秒领奖励"（LuckyGourdAdIncentiveInfo.clickStayTime）。
                        // 不点广告直接伪造 onAdReward 会被这一层挡住 -> UU 弹"发生网络问题获取时长失败"。
                        // 这里把"停留时长是否达标"的判定恒置为 true，并跳过失败弹窗。
                        if (flag("uu_skip_ad", true)
                                && (n.contains("validClickStayTime") || n.contains("validShowClickStayFail")
                                    || n.contains("validStayTime"))) {
                            if (m.getReturnType() == boolean.class) param.setResult(Boolean.TRUE);
                            else param.setResult(null);
                            log("BYPASS " + n + " -> " + (m.getReturnType() == boolean.class ? "true" : "skip"));
                            return;
                        }
                        if (!flag("uu_diag", true)) return;
                        log("ADACT." + n + summarize(param.args));
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!flag("uu_diag", true)) return;
                        Object r = param.getResult();
                        if (r instanceof Boolean || r instanceof Number) {
                            log("ADACT." + m.getName() + " -> " + r);
                        }
                    }
                });
            } catch (Throwable ignored) {
            }
        }
        log("hooked ad activity methods: " + c.getName() + " count=" + count);
    }

    // ======================================================================
    // 3. 免广告：伪造奖励回调
    // ======================================================================

    /**
     * QQReader 思路的精确等价物。
     *
     * LuckyGourdAdRewardVideoActivity 里躺着两个 listener（字段名是明文，反射即可拿到）：
     *   currentRewardAdVideoListener (NELuckyGourdRewardAdVideoListener)
     *       onAdVideoCached / onAdVideoComplete / onAdVideoError
     *   currentRewardAdStateListener (NELuckyGourdRewardAdStateListener)
     *       onAdLoad / onAdExpose / onAdClick / onAdSkipClick / onAdClose / onAdRequestError
     *       ★ onAdRewardArrived   <- 这就是 QQReader 里 onPlayToReward 的对应物
     *
     * 实际实现类是 NEAdFusionCloudMusicSPIRewardAdapter$CloudMusicRewardAdStateListener，
     * 也就是 UU 传进 SDK 的适配层。直接按 完整播放 -> 奖励到达 -> 关闭 的顺序回调，
     * 等同于"看完了这条广告"。
     */
    private static void scheduleSkipAd(final Activity act) {
        if (!flag("uu_skip_ad", true)) return;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                skipAdByCallback(act);
            }
        }, 1500L);
    }

    private static final Set<Integer> SKIPPED =
            Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());

    private static void skipAdByCallback(Activity act) {
        int id = System.identityHashCode(act);
        if (!SKIPPED.add(id)) return;

        Class<?> c = act.getClass();
        Object ad = readField(c, act, "currentRewardAd");
        Object state = readField(c, act, "currentRewardAdStateListener");
        Object video = readField(c, act, "currentRewardAdVideoListener");
        Object arrived = readField(c, act, "hasArrivedRights");

        log("skipAd: ad=" + brief(ad) + " state=" + brief(state) + " video=" + brief(video) + " arrived=" + arrived);

        // 无条件置位：SDK 的 handleValidRightArrived() 靠这两个标志判定"权益已到达"，
        // 进而决定是否向服务端上报一次有效观看（进度计数的来源）。
        // 不能放在 ad/state 判空之后 —— 本轮 listener 字段常为 null，但状态位仍必须置上。
        writeField(c, act, "hasArrivedRights", Boolean.TRUE);
        writeField(c, act, "hasMatchClickStayTimeRights", Boolean.TRUE);

        if (ad == null || state == null) {
            log("skipAd: ad/state 为空，状态位已置，跳过 listener 回调");
            return;
        }

        // 按 SDK 正常播放顺序回调：视频播完 -> 奖励到达 -> 关闭
        callQuietly(video, "onAdVideoComplete", ad);
        callQuietly(state, "onAdRewardArrived", ad);
        callQuietly(state, "onAdClose", ad);

        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!act.isFinishing()) act.finish();
                    log("skipAd: finished ad activity");
                } catch (Throwable t) {
                    log("skipAd finish fail: " + t);
                }
            }
        }, 2500L);
    }

    /**
     * 读 LuckyGourd 广告素材的"发奖方式"：1/2 = 看视频 / 自动倒计时，4 = 点击后停留 N 秒。
     * 结构藏在 NELuckyGourdRewardAd -> LuckyGourdAdInfo.incentiveInfo.rightsGainMethod，
     * 所以这里做一层有限深度的字段搜索。
     */
    private static int readRightsGainMethod(Object ad) {
        Object info = deepFindField(ad, "incentiveInfo", 3);
        if (info == null) return -1;
        Object v = readField(info.getClass(), info, "rightsGainMethod");
        return v instanceof Integer ? (Integer) v : -1;
    }

    private static Object deepFindField(Object obj, String name, int depth) {
        if (obj == null) return null;
        Class<?> cur = obj.getClass();
        while (cur != null && cur != Object.class) {
            try {
                java.lang.reflect.Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException e) {
                cur = cur.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        if (depth <= 0) return null;
        for (java.lang.reflect.Field f : obj.getClass().getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
            try {
                f.setAccessible(true);
                Object v = f.get(obj);
                if (v == null) continue;
                String cn = v.getClass().getName();
                if (cn.startsWith("java.") || cn.startsWith("android.")) continue;
                Object r = deepFindField(v, name, depth - 1);
                if (r != null) return r;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Object readField(Class<?> c, Object obj, String name) {
        Class<?> cur = c;
        while (cur != null && cur != Object.class) {
            try {
                java.lang.reflect.Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException e) {
                cur = cur.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static void writeField(Class<?> c, Object obj, String name, Object value) {
        Class<?> cur = c;
        while (cur != null && cur != Object.class) {
            try {
                java.lang.reflect.Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                f.set(obj, value);
                return;
            } catch (NoSuchFieldException e) {
                cur = cur.getSuperclass();
            } catch (Throwable t) {
                return;
            }
        }
    }

    // ======================================================================
    // 3b. 统一发奖落点：NEAdFusionCloudMusicSPIRewardAdapter（UU 侧适配层）
    // ======================================================================

    /**
     * 底层广告平台会竞价切换（这轮是网易 LuckyGourd，下一轮可能是百度 / 快手 / 穿山甲），
     * 但最终都收敛到 UU 自己的适配器：
     *   com.netease.cloudmusic.neadfusion.cloudmusic.spi.NEAdFusionCloudMusicSPIRewardAdapter
     *     ├─ $CloudMusicRewardAdStateListener  （onAdLoad/onAdExpose/onAdRewardArrived/onAdClose...）
     *     └─ $CloudMusicRewardAdVideoListener  （onAdVideoCached/onAdVideoComplete...）
     *
     * 抓 onAdExpose 时缓存 NELuckyGourdRewardAd 实例，随后主动回调
     * onAdRewardArrived + onAdClose —— 不依赖任何具体广告平台，通杀。
     */
    private static volatile Object sLastRewardAd;
    private static final Set<Integer> FAKED =
            Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());

    /**
     * 2026-11-10：S2S 竞价场景的必需品。
     *
     * 第三方平台（穿山甲/优量汇/快手/百度）不是"直接给个奖励对象"，而是先各自回一条
     * {@code NEAdFusionSPIRewardResponse}（带 price）参与竞价，最高价中标后 UU 才去播放。
     * 发奖回调 onAdReward 的入参就是这个 Response —— 传 null 时 UU 判定"没有合法广告结果"，
     * 直接弹"发生网络问题获取时长失败"（11-10 13:11 那一轮实测）。
     *
     * 所以这里按 price 记住中标的那条 Response，fireReward 时原样传回去。
     */
    private static volatile Object sLastRewardResponse;
    private static volatile int sLastRewardPrice = -1;

    /** UU 侧真正吃 onAdReward 的那个监听器（NEAdFusionSPIBridge$loadReward$1 实例） */
    private static volatile Object sRewardListener;
    /** 每轮竞价只发一次奖，避免 onAdShow / 广告页创建 / 图片回调 三条路重复触发 */
    private static volatile boolean sFiredThisRound;

    private static void hookCloudMusicRewardAdapter(final Class<?> c) {
        int count = 0;
        for (final Method m : c.getDeclaredMethods()) {
            if (m.isSynthetic() || m.isBridge()) continue;
            if (count++ > 30) break;
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String mn = m.getName();
                        // 每轮重新竞价都要重置平台标记，否则上一轮的"非 lkgd"会一直卡住后面的轮次
                        if ("loadRewardAd".equals(mn)) {
                            sNonLkgdRound = false;
                            sLastRewardResponse = null;
                            sLastRewardPrice = -1;
                            sFiredThisRound = false;
                        }
                        if (param.args.length >= 1 && param.args[0] != null) {
                            sLastRewardAd = param.args[0];
                        }
                        log("ADAPTER." + shortName(c) + "." + mn + summarize(param.args));

                        if (!flag("uu_skip_ad", true)) return;
                        if (!mn.equals("onAdExpose") && !mn.equals("onAdLoad")) return;

                        final Object listener = param.thisObject;
                        final Object ad = sLastRewardAd;
                        int id = System.identityHashCode(listener);
                        if (!FAKED.add(id)) return;

                        log("ADAPTER: armed fake reward after " + mn + ", ad=" + brief(ad));
                        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                fakeReward(listener, ad);
                            }
                        }, 1200L);
                    }
                });
            } catch (Throwable ignored) {
            }
        }
        log("hooked cloudmusic reward adapter: " + c.getName());
    }

    private static void fakeReward(Object listener, Object ad) {
        if (ad == null) {
            log("fakeReward: ad 为空，放弃");
            return;
        }
        log("fakeReward -> onAdRewardArrived ad=" + brief(ad));
        callQuietly(listener, "onAdRewardArrived", ad);
        // 留 3s 给 UU 走完自己的"刷新时长"请求再关广告页
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                log("fakeReward -> onAdClose");
                callQuietly(listener, "onAdClose", ad);
                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        finishAdActivity();
                    }
                }, 2500L);
            }
        }, 3000L);
    }

    private static void callQuietly(Object target, String method, Object arg) {
        if (target == null) {
            log("skipAd: " + method + " skipped (target null)");
            return;
        }
        try {
            Method m = null;
            for (Method cand : target.getClass().getMethods()) {
                if (cand.getName().equals(method) && cand.getParameterTypes().length == 1) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                log("skipAd: " + method + " not found on " + target.getClass().getName());
                return;
            }
            m.setAccessible(true);
            m.invoke(target, arg);
            log("skipAd: " + method + "() called ok");
        } catch (Throwable t) {
            log("skipAd: " + method + " failed: " + t);
        }
    }

    private static final Set<String> FIRED =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private static boolean isRewardOrClose(String lowerName) {
        return lowerName.contains("reward") || lowerName.contains("verify")
                || lowerName.contains("arrived") || lowerName.contains("close")
                || lowerName.contains("complete");
    }

    /**
     * 广告回调触发时的处理：
     *   onShow / onAdShow / onVideoStart  -> 延迟后主动补发 reward + close（跳过整段播放）
     *   其它（onVideoComplete 等）        -> 只记录
     */
    private static void onAdCallback(final Object listener, String methodName) {
        String lower = methodName.toLowerCase();
        // 图片加载完成 != 视频播放完成：快手 KSImageLoader / kwad offline 都会走 onLoadingComplete，
        // 11-10 实测这三个回调把发奖名额吃光了，真正该发的 onAdShow 反而没轮上
        if (lower.contains("loadingcomplete")) return;
        boolean isShow = lower.contains("show") && !lower.contains("close");
        boolean isComplete = lower.contains("complete") || lower.contains("finish");
        if (!isShow && !isComplete) return;
        // 只对真正带 onAdReward / onAdRewardArrived 的监听器发奖
        if (!hasRewardMethod(listener)) return;

        final String key = System.identityHashCode(listener) + ":" + listener.getClass().getName();
        if (!FIRED.add(key)) return;

        long delay = isShow ? 800L : 0L;
        log("skip-ad armed on " + listener.getClass().getName() + "." + methodName + " delay=" + delay);
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                fireRewardOnce(listener);
                // UU 收到 onAdReward 后会发"刷新时长"请求；先等它回来，再走关闭
                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        fireClose(listener);
                        // onAdClose 之后 UU 还会再发一次刷新请求，
                        // 这里必须留出间隔，否则 finish 会把 in-flight 请求打断
                        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                finishAdActivity();
                            }
                        }, 2500L);
                    }
                }, 3000L);
            }
        }, delay);
    }

    private static void fireReward(Object listener) {
        // 2026-11-10：去掉按平台/素材类型的放弃判断。
        // 11-08 实证服务端只看客户端 onAdReward，点击停留型素材也照样发奖；
        // 11-06 那批失败其实是 73h 余额上限，不是平台或素材类型。
        if (sLastRewardAd == null && sLastAdActivity != null) {
            Object ad = readField(sLastAdActivity.getClass(), sLastAdActivity, "currentRewardAd");
            if (ad != null) sLastRewardAd = ad;
        }
        log("fireReward: platform=" + (sNonLkgdRound ? "third-party" : "lkgd")
                + " rightsGainMethod=" + readRightsGainMethod(sLastRewardAd)
                + " bidPrice=" + sLastRewardPrice
                + " resp=" + (sLastRewardResponse == null ? "null" : shortName(sLastRewardResponse.getClass())));
        for (Method m : listener.getClass().getMethods()) {
            if (Modifier.isAbstract(m.getModifiers())) continue;
            if (m.getReturnType() != void.class) continue;
            String n = m.getName().toLowerCase();
            if (!(n.contains("reward") || n.contains("verify") || n.contains("arrived"))) continue;
            Object[] args = buildArgs(m.getParameterTypes());
            try {
                m.setAccessible(true);
                m.invoke(listener, args);
                log("FIRE " + m.getName() + Arrays.toString(m.getParameterTypes()) + " " + summarize(args));
            } catch (Throwable t) {
                log("FIRE fail " + m.getName() + " " + t);
            }
        }
    }

    private static void fireClose(Object listener) {
        for (Method m : listener.getClass().getMethods()) {
            if (Modifier.isAbstract(m.getModifiers())) continue;
            if (m.getReturnType() != void.class) continue;
            String n = m.getName().toLowerCase();
            if (!n.contains("close") && !n.contains("dismiss")) continue;
            Object[] args = buildArgs(m.getParameterTypes());
            try {
                m.setAccessible(true);
                m.invoke(listener, args);
                log("FIRE_CLOSE " + m.getName() + summarize(args));
            } catch (Throwable t) {
                log("FIRE_CLOSE fail " + m.getName() + " " + t);
            }
        }
    }

    /**
     * 造回调参数：能用真实中标 Response 的地方就传真实的，
     * 其余标量给"成功"值。11-10 之前一律用 defaultArgs → 对象参数恒为 null，
     * 导致 UU 的 onAdReward 收不到广告结果，弹"发生网络问题获取时长失败"。
     *
     * 实测结论（11-10 穿山甲/百度、11-23 优量汇共 4 笔）：onAdReward 的入参类型是
     * java.util.Map，传 null UU 照样发奖、照样发 /v3/ad/reward 上报，
     * 说明它不校验这个 Map 的内容。所以这里不做多余的 Map 构造。
     */
    private static Object[] buildArgs(Class<?>[] types) {
        Object[] out = defaultArgs(types);
        if (sLastRewardResponse == null) return out;
        for (int i = 0; i < types.length; i++) {
            if (out[i] != null) continue;
            if (types[i].isInstance(sLastRewardResponse)) {
                out[i] = sLastRewardResponse;
            }
        }
        return out;
    }

    /** 给回调方法造"奖励成功"的默认参数：true / 1 / "" / Bundle */
    private static Object[] defaultArgs(Class<?>[] types) {
        Object[] out = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            Class<?> t = types[i];
            if (t == boolean.class || t == Boolean.class) out[i] = Boolean.TRUE;
            else if (t == int.class || t == Integer.class) out[i] = 1;
            else if (t == long.class || t == Long.class) out[i] = 0L;
            else if (t == float.class || t == Float.class) out[i] = 0f;
            else if (t == double.class || t == Double.class) out[i] = 0d;
            else if (t == String.class || t == CharSequence.class) out[i] = "";
            else if (t == Bundle.class) out[i] = new Bundle();
            else out[i] = null;
        }
        return out;
    }

    private static void finishAdActivity() {
        Activity act = sLastAdActivity;
        if (act == null) {
            log("finishAd: no ad activity recorded");
            return;
        }
        try {
            act.finish();
            log("finishAd: finished " + act.getClass().getName());
        } catch (Throwable t) {
            log("finishAd fail: " + t);
        } finally {
            sLastAdActivity = null;
        }
    }

    // ======================================================================
    // 4. 网络层：定位"发奖依据是客户端回调还是服务端校验"
    // ======================================================================

    private static void hookOkHttp(ClassLoader cl) {
        final Class<?> reqBuilder = findClass("okhttp3.Request$Builder", cl);
        final Class<?> request = findClass("okhttp3.Request", cl);
        if (reqBuilder == null || request == null) {
            log("okhttp not found, skip");
            return;
        }
        try {
            XposedBridge.hookAllMethods(reqBuilder, "build", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    String url = readUrl(param.getResult());
                    if (url == null) return;
                    if (looksRewardUrl(url)) log("NET request: " + url);
                }
            });
            log("okhttp Request$Builder.build hooked");
        } catch (Throwable t) {
            log("hook okhttp fail: " + t);
        }
    }

    /** 打印领奖相关请求的响应码与响应体开头 —— 判断"网络问题"到底是服务端拒绝还是请求被打断 */
    private static void hookOkHttpResponse(ClassLoader cl) {
        Class<?> chain = findClass("okhttp3.internal.http.RealInterceptorChain", cl);
        if (chain != null) {
            try {
                XposedBridge.hookAllMethods(chain, "proceed", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        logRewardResp(param.getResult());
                    }
                });
                log("okhttp RealInterceptorChain.proceed hooked");
                return;
            } catch (Throwable t) {
                log("hook okhttp response fail: " + t);
            }
        }
        // 2026-11-10：UU 里找不到 RealInterceptorChain（用了别的 okhttp 版本/混淆），
        // 换成 okhttp3.RealCall 兜底，拿到的同样是最终 Response
        Class<?> realCall = findClass("okhttp3.RealCall", cl);
        if (realCall == null) {
            log("RealCall not found either, skip response hook");
            return;
        }
        try {
            XposedBridge.hookAllMethods(realCall, "getResponseWithInterceptorChain", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    logRewardResp(param.getResult());
                }
            });
            log("okhttp RealCall.getResponseWithInterceptorChain hooked");
        } catch (Throwable t) {
            log("hook RealCall fail: " + t);
        }
    }

    private static void logRewardResp(Object resp) {
        if (resp == null) return;
        try {
            Object req = resp.getClass().getMethod("request").invoke(resp);
            Object urlObj = req.getClass().getMethod("url").invoke(req);
            String url = String.valueOf(urlObj);
            if (url == null || !url.contains("163.com")) return;
            int code = (Integer) resp.getClass().getMethod("code").invoke(resp);
            String body = "";
            // 只有领奖接口才打印响应体，其余只记状态码，避免日志被刷爆
            if (url.contains("/v3/ad/")) {
                try {
                    Object peek = resp.getClass().getMethod("peekBody", long.class).invoke(resp, 4096L);
                    body = String.valueOf(peek.getClass().getMethod("string").invoke(peek));
                } catch (Throwable ignored) {
                }
                if (body.length() > 500) body = body.substring(0, 500) + "...";
            }
            log("NET resp " + code + " " + url + (body.isEmpty() ? "" : " <- " + body));
        } catch (Throwable ignored) {
        }
    }

    private static void hookUrlConnection() {
        try {
            XposedBridge.hookAllMethods(java.net.URL.class, "openConnection", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    String url = String.valueOf(param.thisObject);
                    if (looksRewardUrl(url)) log("NET url: " + url);
                }
            });
            log("URL.openConnection hooked");
        } catch (Throwable t) {
            log("hook URL fail: " + t);
        }
    }

    private static boolean looksRewardUrl(String url) {
        String u = url.toLowerCase();
        // UU 自己的接口全在 163.com 域下，先全量抓下来再人工定位"领时长"那一条
        if (u.contains("163.com")) return true;
        return u.contains("reward") || u.contains("boost_time") || u.contains("boosttime")
                || u.contains("freetime") || u.contains("free_time") || u.contains("ad/")
                || u.contains("video") && u.contains("time") || u.contains("task");
    }

    private static String readUrl(Object req) {
        if (req == null) return null;
        try {
            Method m = req.getClass().getMethod("url");
            Object u = m.invoke(req);
            return u == null ? null : u.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    // ======================================================================
    // 5. 反检测兜底（易盾主要是 native 检测，这里只挡 Java 层常用探针）
    // ======================================================================

    private static void hookAntiDetect() {
        if (!flag("uu_antidetect", false)) return;

        // 注意：绝对不要 hook Class.forName(String) 单参版本。
        // 它是 caller-sensitive 方法，走 Xposed 代理后 getCallerClass() 会拿到 Xposed 的
        // ClassLoader，导致壳里的类（如 okhttp3.internal.platform.PlatformInitializer）
        // 全部 ClassNotFoundException，UU 直接崩在 InitializationProvider 里。
        // 三参版本不依赖 caller，安全。
        try {
            XposedHelpers.findAndHookMethod(Class.class, "forName",
                    String.class, boolean.class, ClassLoader.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            String n = String.valueOf(param.args[0]);
                            if (n.contains("de.robv.android.xposed") || n.contains("XposedBridge")) {
                                log("anti-detect: forName3(" + n + ") -> CNFE");
                                param.setThrowable(new ClassNotFoundException(n));
                            }
                        }
                    });
        } catch (Throwable t) {
            log("anti-detect forName3 fail: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(File.class, "exists", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    String p = String.valueOf(param.thisObject);
                    if (p.contains("XposedBridge.jar") || p.endsWith("/su") || p.contains("magisk")
                            || p.contains("edxp") || p.contains("lspd")) {
                        if (Boolean.TRUE.equals(param.getResult())) {
                            param.setResult(Boolean.FALSE);
                            log("anti-detect: exists(" + p + ") -> false");
                        }
                    }
                }
            });
        } catch (Throwable t) {
            log("anti-detect File.exists fail: " + t);
        }
    }

    // ======================================================================
    // 工具
    // ======================================================================

    private static boolean isAdSdkClass(String name) {
        for (String p : AD_SDK_PREFIXES) {
            if (name.startsWith(p)) return true;
        }
        return false;
    }

    /** 对象是否实现了"像广告回调"的接口（neadfusion / kwad / pangle 的激励接口名各不相同） */
    private static boolean implementsInteresting(Class<?> c) {
        for (Class<?> i : c.getInterfaces()) {
            String n = i.getName().toLowerCase();
            if (n.contains("componentcallback")) continue;   // Application 的通用接口，不是广告回调
            if (n.contains("incentive") || n.contains("reward") || n.contains("listener")
                    || n.contains("callback")) return true;
        }
        Class<?> sup = c.getSuperclass();
        return sup != null && sup != Object.class && implementsInteresting(sup);
    }

    private static boolean isAdActivity(String name) {
        for (String h : AD_ACTIVITY_HINTS) {
            if (name.contains(h)) return true;
        }
        return false;
    }

    private static Class<?> findClass(String name, ClassLoader cl) {
        try {
            return XposedHelpers.findClassIfExists(name, cl);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String shortName(Class<?> c) {
        String n = c.getName();
        int i = n.lastIndexOf('.');
        return i >= 0 ? n.substring(i + 1) : n;
    }

    private static String summarize(Object[] args) {
        if (args == null || args.length == 0) return "()";
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(brief(args[i]));
        }
        return sb.append(')').toString();
    }

    private static String brief(Object v) {
        if (v == null) return "null";
        if (v instanceof String) {
            String s = (String) v;
            return "\"" + (s.length() > 120 ? s.substring(0, 120) + "..." : s) + "\"";
        }
        if (v instanceof Number || v instanceof Boolean || v instanceof Character) return v.toString();
        if (v instanceof Bundle) return "Bundle" + ((Bundle) v).keySet();
        if (v instanceof java.util.Collection) return v.getClass().getSimpleName() + "(size=" + ((java.util.Collection<?>) v).size() + ")";
        if (v instanceof java.util.Map) return "Map" + ((java.util.Map<?, ?>) v).keySet();
        return objFields(v);
    }

    /** 打印对象的前几个字段值：奖励信息对象（如 com.netease.uu.activity.i）靠这个看清结构 */
    private static String objFields(Object v) {
        StringBuilder sb = new StringBuilder(v.getClass().getSimpleName()).append('{');
        int n = 0;
        try {
            for (java.lang.reflect.Field f : v.getClass().getDeclaredFields()) {
                if (n >= 5) break;
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                Object val = f.get(v);
                sb.append(f.getName()).append('=');
                if (val == null) sb.append("null");
                else if (val instanceof String || val instanceof Number || val instanceof Boolean) sb.append(val);
                else sb.append(val.getClass().getSimpleName());
                sb.append(' ');
                n++;
            }
        } catch (Throwable ignored) {
        }
        return sb.append('}').toString();
    }

    /**
     * 读开关：优先走模块 App 的 ConfigProvider（界面里点开关即可改），
     * 拿不到再回退到 Settings.Global（方便 adb 调试）。
     * 结果缓存 800ms，避免每个回调都走一次跨进程调用。
     */
    private static final java.util.Map<String, Boolean> FLAG_CACHE =
            new ConcurrentHashMap<String, Boolean>();
    private static volatile long sFlagCacheAt = 0L;
    private static volatile boolean sFlagDiagDone = false;

    private static boolean flag(String key, boolean def) {
        // 1) 主通道：App 通过广播推过来的值，优先级最高
        Boolean mem = memoryFlag(key);
        if (mem != null) return mem;

        // 2) 兜底：ContentProvider（部分设备上可用，LSPosed 隐藏模块时这里会失败）
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - sFlagCacheAt > 800L) {
            FLAG_CACHE.clear();
            sFlagCacheAt = now;
        }
        Boolean cached = FLAG_CACHE.get(key);
        if (cached != null) return cached;

        boolean value = def;
        Context ctx = sAppCtx;
        if (ctx != null) {
            try {
                Bundle b = ctx.getContentResolver().call(ConfigProvider.URI, "get", key, null);
                if (b != null && b.containsKey("value")) {
                    value = b.getBoolean("value");
                    diagFlagOnce("provider OK, " + key + "=" + value);
                }
            } catch (Throwable t) {
                diagFlagOnce("provider FAIL: " + t + " | moduleVisible=" + moduleVisible(ctx));
            }
        }
        FLAG_CACHE.put(key, value);
        return value;
    }

    private static void diagFlagOnce(String msg) {
        if (sFlagDiagDone) return;
        sFlagDiagDone = true;
        log("FLAG " + msg);
    }

    private static String moduleVisible(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo("com.abu.uuhook", 0);
            return "yes";
        } catch (Throwable t) {
            return "no/" + t.getClass().getSimpleName();
        }
    }

    private static void log(String msg) {
        String line = "[UUHook] " + msg;
        Log.e(TAG, line);
        XposedBridge.log(line);
        writeFile(line);
    }

    private static void writeFile(String line) {
        Context ctx = sAppCtx;
        if (ctx == null) return;
        try {
            File dir = ctx.getExternalFilesDir(null);
            if (dir == null) return;
            File f = new File(dir, "uuhook.log");
            if (f.length() > 2 * 1024 * 1024) {
                // 简单截断，避免无限增长
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            FileWriter w = new FileWriter(f, true);
            w.write(System.currentTimeMillis() + " " + line + "\n");
            w.close();
        } catch (Throwable ignored) {
        }
    }
}
