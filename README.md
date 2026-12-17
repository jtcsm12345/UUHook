# UU加速器 免广告领时长 —— 参考 QQReader 思路的可行性结论与实现

> 目标 App：`uu-11.3.6.apk`（`com.netease.uu`，网易易盾 dexshell 2.2.3.7 + VirtualApp）
> 参考：`C:\Files\QQReader\`（吾爱 52pojie《某Q阅读免广告领取奖励思路》+ 已完成的 `HookEntry.kt` 实现）
> 交付物：`C:\Files\UUJiaSuQi\UUHook\`（可直接编译的 LSPosed 模块）

---

## 1. 结论先说

**已经跑通，实测领到了时长。** 2026-11-06 在 Xiaomi 23127PN0CC（Android 16 / KernelSU / LSPosed 2.2.1）上，
UU 11.3.7 连续三次点击「看广告得加速时长」均在 1~2 秒内完成，时长明细逐条 +24 小时：

```
看广告  2026-11-06 21:09:18   +24小时
看广告  2026-11-06 21:16:37   +24小时
看广告  2026-11-06 21:18:2x   +24小时
```

「我的时长」从 1天10小时 → 2天10小时 → 3天1小时，广告一帧没播。

| 判断项 | 结论 |
|---|---|
| 思路能不能借鉴 | **能**，而且比预想的更顺：QQReader 的核心是「找到广告→领奖之间的客户端回调，绕开广告直接触发它」 |
| 能不能像 QQReader 那样静态分析 | **不能**。UU 业务代码在 5 个加密 dex 里（`assets/92560991f3` 等，44 MB），静态看不到任何业务类 |
| 那怎么做的 | **完全没脱壳**。加固只挡静态分析，不挡"按类名运行时 hook"；UU 的入口类名在明文 manifest 里，广告 SDK 类名是公开的 |
| 易盾反 Xposed 有没有挡住 | **没有**。LSPosed 2.2.1 注入后 UU 正常启动、正常加速，没触发壳的清退 |
| 服务端有没有校验广告 | **这一条链路没有卡客户端**。发奖由 UU 自己服务端按 requestId 发放，客户端回调即可触发（与 QQReader 后期 `giveadreward` 返回 `isValid=false` 的情况不同） |
| 真正的限制 | 每日次数 / 每日时长上限。超过后服务端拒绝，属正常业务限制，不是 hook 失效 |

---

## 2. 从明文资源里已经拿到的关键事实

这些不需要脱壳，全部来自 `apktool_uu`（manifest 与 res 未加密）：

### 2.1 领奖页是原生页面，不是 H5

```xml
<!-- AndroidManifest.xml -->
<activity android:name="com.netease.uu.activity.RewardVideoActivity"/>
<activity android:name="com.netease.uu.activity.RewardVideoDetailsActivity"/>
```

```xml
<!-- res/layout/activity_reward_video.xml -->
<com.netease.uu.widget.RewardVideoProgressView android:id="@+id/rv_reward_progress_view" />
<AppCompatButton android:id="@+id/rv_reward_watch_button" />
```

→ **这一点和 QQReader 分道扬镳**：QQReader 的广告在 WebView 里，所以能注入 JS 改 `videoDuractionCDTime`；UU 是纯原生 `ConstraintLayout` + 自绘进度条，JS 注入这条路直接作废。

### 2.2 "看几条视频"是四档递进奖励

```
res/layout/layout_rv_progress.xml:
  reward_video_progress_desc1 = "1 Video"
  reward_video_progress_desc2 = "3 Videos"
  reward_video_progress_desc3 = "6 Videos"
  reward_video_progress_desc4 = "9 Videos"
```

配合 `rv_watch_cold_down`（"View again in %ss"）、`rv_watch_subtitle`（"Refresh at 00:00 every day"）、
`rv_page_reach_max_limit`（"剩余时长已达上限 %d 小时"）：

→ 机制是 **每天 9 条视频、4 个档位（1/3/6/9 条）、有冷却、有每日时长上限**。
→ 这里一定有服务端状态（次数、冷却、已领档位），客户端只做展示 —— 这是后面判断"能不能伪造"的关键。

### 2.3 广告是"聚合"的，且夹了网易自研 SDK

manifest 里同时出现 5 套：

| 广告平台 | 特征组件 |
|---|---|
| 穿山甲 Pangle | `TTRewardVideoActivity`、`TTAdNative$RewardVideoAdListener` |
| 快手联盟 KSAd | `KsRewardVideoActivity`、`assets/ksad_common_encrypt_image.png` |
| 优量汇 GDT | `assets/gdt_plugin`、`com.qq.e.*` |
| 百度联盟 | `assets/bdxadsdk.jar`、`MobRewardVideoActivity` |
| **网易 neadfusion / luckygourd(lkgd)** | `LuckyGourdAdRewardVideoActivity`、`LuckyGourdAdWebViewActivity`、`lkgd_ad_tick_rights_gain_click`（"点击广告，免费领取奖励"） |

→ 网易自家 SDK 夹在中间做聚合层，意味着**最上层 hook 点可能是 lkgd 的 reward 回调**，而不是穿山甲。
→ 好消息：lkgd 是网易自己的，奖励口径可能更"松"；坏消息：它的类名没有公开文档，要靠运行时日志摸。

---

## 3. QQReader 套路 → UU 的映射

| QQReader 步骤 | 本质 | UU 上的等价物 | 本模块怎么做 |
|---|---|---|---|
| ① 定位广告页 `WebBrowserForFullScreenContents` | 找入口 | `com.netease.uu.activity.RewardVideoActivity`（manifest 明文） | `hookRewardActivity()` 打全方法 |
| ② chrome://inspect 找 JS 桥 `JSDialog` | 找"广告结束"的通知通道 | 广告 SDK 的 `RewardAdInteractionListener`（native 回调） | `hookClassLoader()` + `hookAdSdkClass()` 把 SDK 回调全打出来 |
| ③ 找到 `ad.e.search(int,String)` 白名单 | 找"是否允许发奖"的判定 | UU 侧未知，靠日志找 | 先观测，`looksRewardUrl()` 抓领奖请求 |
| ④ "一个参数不同" → 大胆假设 | 对比成功/失败路径 | 对比 `onRewardVerify(true/false)` 或响应里的字段 | `FIRE` 用默认参数（true / 1 / ""）伪造 |
| ⑤ 让流程"不管什么都进 onFail" | 强制走补偿分支 | 直接 `fireReward(listener)` | 打开「免广告领时长」后，在 `onShow` 后 800ms 主动触发 |
| ⑥ 写 Hook 验证 | — | — | `adb logcat -s UUHook` |

**结论：第 ① 步更简单（manifest 明文），第 ② 步更粗（原生回调），第 ③ 步靠实测（加密 + 服务端状态），第 ④ 步已经不需要"大胆假设"——回调签名直接 dump 出来了。**

### 3.1 实测到的精确落点（这是 QQReader 里 `JSDialog` 的等价物）

`LuckyGourdAdRewardVideoActivity` 的字段是**明文**（R8 没改字段名），反射直接读：

```
currentRewardAd             : NELuckyGourdRewardAd
currentRewardAdStateListener: NELuckyGourdRewardAdStateListener  [接口]
currentRewardAdVideoListener: NELuckyGourdRewardAdVideoListener  [接口]
hasArrivedRights            : boolean        <- "奖励已到账"标志位
```

两个接口的完整签名：

```java
// com.netease.cloudmusic.neadfusion.luckygourd.reward.NELuckyGourdRewardAdStateListener
onAdLoad(NELuckyGourdRewardAd)
onAdExpose(NELuckyGourdRewardAd)
onAdClick(NELuckyGourdRewardAd)
onAdSkipClick(NELuckyGourdRewardAd)
onAdClose(NELuckyGourdRewardAd)
onAdRequestError(int, String)
onAdRewardArrived(NELuckyGourdRewardAd)     // ★ 发奖 —— 就是 QQReader 的 onPlayToReward

// ...NELuckyGourdRewardAdVideoListener
onAdVideoCached(NELuckyGourdRewardAd)
onAdVideoComplete(NELuckyGourdRewardAd)     // ★ 播完
onAdVideoError(NELuckyGourdRewardAd)
```

实际实现类是 UU 传进 SDK 的适配层：
`com.netease.cloudmusic.neadfusion.cloudmusic.spi.NEAdFusionCloudMusicSPIRewardAdapter$CloudMusicRewardAdStateListener`

还有一条更"靠上游"的桥（快手/百度/穿山甲竞价成功后都走它）：

```java
// com.netease.cloudmusic.neadfusion.core.spi.bridge.NEAdFusionSPIBridge$loadReward$1
onAdLoaded() / onAdShow() / onAdClick() / onAdReward() / onAdClose() / onAdLoadFailed()
```

**`onAdReward()` 就是发奖的开关。** 广告位是 `UU_REWARD`，场景 `boost`，竞价日志能看到
`notifyRewardLoss(isWin=false lossReason=low_price winChannel=KUAISHOU_SDK)` —— 说明是 server-side bidding，
每轮赢家不同（实测遇到过网易 LuckyGourd、百度、快手三种），所以 hook 点必须落在**适配层**，不能钉死某一家 SDK。

### 3.2 模块实际做的事

1. `ClassLoader.loadClass` 观察 → 命中 `NEAdFusionCloudMusicSPIRewardAdapter*` 或广告 SDK 类就挂方法
2. 收到 `onAdShow` / `onAdExpose` → 缓存 `NELuckyGourdRewardAd` 实例
3. 800ms 后主动 `invoke` 奖励回调（`onAdReward()` / `onAdRewardArrived(ad)`）
4. 再等 3s 调 `onAdClose` + `finish()` 关掉广告页

第 4 步的 3 秒不能省：UU 收到奖励回调后会立刻发一个"刷新时长"的请求，广告页关太快会把
in-flight 请求打断，UI 上会弹「发生网络问题获取时长失败」（奖励其实已经到账，只是刷新失败）。

---

## 4. 模块怎么用

### 4.1 目录

```
C:\Files\UUJiaSuQi\UUHook\
├── app\src\main\java\com\abu\uuhook\HookEntry.java   # 全部 hook 逻辑
├── app\src\main\java\com\abu\uuhook\MainActivity.java # 说明页
├── app\src\main\assets\xposed_init                    # com.abu.uuhook.HookEntry
└── app\src\main\res\values\arrays.xml                 # 作用域 com.netease.uu
```

### 4.2 编译

```bash
cd C:\Files\UUJiaSuQi\UUHook
./gradlew assembleDebug --no-daemon
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

（Gradle 9.4.1 + AGP 9.1.0，与 `QQReaderHook` 同环境；`gradle.properties` 已设 `-Xmx1536m`、`daemon=false`）

### 4.3 安装与启用

1. 安装 APK → LSPosed 里启用模块 → 作用域勾 `UU加速器`
2. 强停 UU 再打开（易盾在进程启动时做检测，热重启无效）
3. 日志：

```bash
adb logcat -s UUHook
# 或者（模块同时落盘，防 logcat 被刷掉）
adb shell cat /sdcard/Android/data/com.netease.uu/files/uuhook.log
```

### 4.4 开关（在模块 App 里点，改完即时生效）

打开桌面上的 **UU Hook** 图标，三个开关：

| 开关 | 默认 | 作用 |
|---|---|---|
| 免广告领时长 | 关 | 点「看广告得加速时长」后 1~2 秒直接到账 |
| 详细日志 | **开** | 把链路写进 logcat（tag = `UUHook`） |
| 反检测兜底 | 关 | Java 层遮挡 Xposed 痕迹，易盾主要靠 native 检测，作用有限 |

**实现方式**（2026-11-07 修正）：

- 模块 App（`com.abu.uuhook`）用 `SharedPreferences` 存开关
- **主通道 = 显式广播**（不依赖 provider、文件权限、`Settings.Global`）：
  - App 点开关 / 打开设置页 → `com.abu.uuhook.CONFIG_CHANGED`，`setPackage("com.netease.uu")`
  - UU 冷启动 → hook 注册动态 receiver 并发 `CONFIG_REQUEST`（带
    `FLAG_INCLUDE_STOPPED_PACKAGES`）→ 模块 App 的静态 `ConfigReceiver` 回 `CONFIG_REPLY`
  - 收到后写进 UU 进程内存，`flag()` 优先读它，改完即时生效
- `ContentProvider` 降级为兜底通道

> 为什么不能只用 ContentProvider：LSPosed 会对目标 App 隐藏模块组件，
> UU 进程里 `ContentResolver.call` 抛
> `IllegalArgumentException: Unknown authority com.abu.uuhook.config | moduleVisible=yes`
> （11-07 实测）。直读模块 `/data/data/.../shared_prefs` 也被 SELinux 挡
> （`exists=false`、`/data/local/tmp` 写 `Permission denied`）。
> 显式广播是这里唯一稳定的跨进程通路。

> 极端场景：模块 App 被 `force-stop` 且从未打开过时，静态接收器拉不起来，
> 此时打开一次 UU Hook 设置页就会立即推送配置。正常使用（打开 App 点过开关）不受影响。

**2026-11-08 补强：本地缓存兜底（解决"配置没同步导致广告没跳过"）**

实测发现两条跨进程通道都可能同时断掉：provider 被 LSPosed 隐藏（Unknown authority），
`CONFIG_REQUEST` 发出去但没有 `CONFIG_REPLY`（模块 App 处于 stopped 状态）。
此时 `flag()` 拿不到任何值，回退默认 `skip_ad=false` → 广告照常播放，日志里完全没有跳过动作。

因此加了一层**不依赖跨进程的缓存**：

- UU 进程收到配置后写自己的 `files/uuhook.conf`（`Properties`，UU 私有目录，可读写）
- UU 冷启动时 `loadCachedConfig()` 先读它 → 广播还没到就已经生效
- 缓存不存在（首次安装）或三条通道全断 → **默认 `skip_ad=true`**
  （装这个模块就是为了免广告；`flag("uu_skip_ad", true)` 共 7 处默认值已统一）

验证日志：

```
installAll ... diag=true skip_ad=true
CONFIG cache missing -> default skip_ad=ON
CONFIG received: skip_ad=true ... / CONFIG cache saved
（重启 UU）CONFIG cache loaded: skip_ad=true diag=true
```

adb 查当前值（可选）：

```bash
adb -s <device> shell content call --uri content://com.abu.uuhook.config --method get --arg uu_skip_ad
```

---

## 5. 实测记录与已知限制

### 5.1 已确认可用的环境

| 项 | 值 |
|---|---|
| 设备 | Xiaomi 23127PN0CC，Android 16 (SDK 36)，arm64-v8a |
| Root | KernelSU（`u:r:ksu:s0`） |
| 框架 | LSPosed v2.2.1 (7912)，Zygisk 模式，API 102 |
| 目标 | UU加速器 11.3.7（`versionCode=1705`） |
| 模块 | `com.abu.uuhook` 1.0，作用域 `com.netease.uu` |

### 5.2 定论：**hook 一直有效，「网络问题」是余额上限的误导提示**

时长明细页（`RewardVideoDetailsActivity`）是最终的裁判。今天全部记录：

```
看广告  2026-11-06 21:37:36   +24小时   ← 我以为是失败，其实成功
看广告  2026-11-06 21:34:50   +24小时   ← 同上
看广告  2026-11-06 21:23:44   +24小时   ← 同上
看广告  2026-11-06 21:16:37   +24小时
看广告  2026-11-06 21:09:18   +24小时
看广告  2026-11-06 13:54:44   +24小时   （用户自己看的）
看广告  2026-11-06 13:45:20   +1小时
```

**每一次点击（包括弹「网络问题」的那几次）都成功记了一笔 +24 小时。**

但「我的时长」从 21:16 之后就锁死在 **3 天 1 小时 = 73 小时**，再也没涨。
推算余额：1h → 25h → 49h → **73h（到顶）** → 之后只进明细、不进余额。

→ **日累计上限就是 73 小时**（`rv_my_time_hint` 里的 `%d`）。
→ 到顶后再点广告：服务端照样记一笔、发奖接口返回"加成 0"，
   UU 的客户端把"加时长失败"统一映射成了 `rv_dialog_request_fail`
   → **「发生网络问题获取时长失败，请重试」是假报错**，跟网络和 hook 都无关。

**处理方式：把时长用掉（加速游戏消耗）或等 0 点重置，再点就能继续加。**

**11-08 二次确认（这条推翻了中间一次误判）**：11-08 19:49 余额 `1天22小时=46h`，
之后明细连记 `+1h ×2`、`+24h ×3` 共 74h，理论上应到 120h，
但 22:01 截图余额仍是 **`3天1小时=73h`**，与 11-06 完全同一个数字。
→ 上限确认为 **73 小时**。明细进账 ≠ 余额进账，当时看到「三笔 +24h 到账」
就判断「没有上限、功能全通」是错的：链路是通的，但余额被上限截断，
再点只会记明细、推进度，不会加时长。「免费加速至」只是余额到期时间，不是可领上限。

**22:10 官方文案实证**：点「我的时长」旁的 `?`，弹出

> **加速时长积累上限为 73 小时，按自然日消耗**

截图 `out/resnap_1794147003.png`：余额 `3天1小时`（正好 73h 顶格）、
进度 7/9（前 3 档 +1h/+24h/+24h 已点亮，9 个视频档还差 2 次）、
页面另写「每天 0 点刷新进度」。

→ **0 点刷新的是进度，不是余额**。余额按自然日消耗，
所以「等 0 点重置就能继续加」的说法不准确：想继续加时长必须先把余额用掉（加速游戏）。

### 5.2.4 11-10 第三方平台实测：**S2S 竞价全程打通，传 null 也能发奖**

之前一直以为「只有网易 LuckyGourd 能伪造、第三方（穿山甲/快手/百度/优量汇）会被服务端拒」，
11-10 把这条判断彻底推翻了。

**链路真相（server-side bidding）**

`NEAdFusionCloudMusicSPIRewardAdapter.loadRewardAd` 一次会拿到 5 个平台各自的
`NEAdFusionSPIRewardResponse`，按 `price` 竞价、最高价中标后才去播放：

```
云音乐 5985 / 优量汇 15564 / 穿山甲 26577（中标）/ 快手 15728 / 百度 6
```

所以「该伪造哪条」可以用 **最高 price** 直接判定，代码里 `rememberBidResponse()` 就是干这个的。

**发奖回调的真实签名**

```
FIRE onAdReward[interface java.util.Map] (null)
```

`NEAdFusionSPIBridge$loadReward$1.onAdReward` 的入参是 **`java.util.Map`**，
我们从头到尾传的都是 `null` —— **UU 照样发奖**。
→ 结论：UU 不校验这个 Map 的内容，只看回调有没有被调用。
（曾经怀疑要传真实 Response，实测证明不需要。）

**11-10 三笔实测（全部到账）**

| 时间 | 中标平台 | 明细 | 余额 |
|---|---|---|---|
| 13:11:55 | 穿山甲 | +1 小时 | 2天7小时 不变（界面未刷新） |
| 13:25:26 | 穿山甲 bidPrice=28177 | **+1 小时** | 2天7小时 → 2天9小时 |
| 13:32:10 | 百度 bidPrice=31230 | **+24 小时** | 跳到 3天1小时 = **73h 顶格** |

13:32 那笔同样弹了「发生网络问题获取时长失败」，但明细稳稳记了 +24 小时
→ 再次印证 5.2：**这个弹窗就是撞上限的兜底文案**。

**为了让各平台都能触发，踩过的两个坑**

1. **快手轮根本不回调 `loadReward$1.onAdShow`**
   第一次只靠 `onAdShow` 当锚点，快手那轮一次都没触发。
   → 改成：广告页 `Activity.onCreate` 时也发一份（4 秒兜底），`fireRewardOnce()` 去重。

2. **`onLoadingComplete` 被当成「视频播放完成」**
   `isComplete` 用 `contains("complete")` 匹配，把
   `KSImageLoader$InnerImageLoadingListener.onLoadingComplete` 和
   `com.kwad.components.core.offline.b.a.h$2.onLoadingComplete`（都是**图片**加载完成）
   当成了视频播完，一口气把发奖名额吃光，真正该发的 `onAdShow` 反而轮不上。
   → 改：`onAdCallback` 里排除 `loadingcomplete`，并且用 `hasRewardMethod()`
   要求目标对象真的带 `onAdReward` 类方法。

**兜底延迟为什么是 4 秒**

百度那轮 `MobRewardVideoActivity` onCreate 后 0.9 秒就 FIRE，广告还没真正曝光、
上报没发出去，服务端判无效。而穿山甲成功那轮是先有真实 `onAdShow`（约 1.3s）再发的。
→ 4 秒兜底 + `onAdShow` 优先，两条路谁先到算谁。



**① 广告素材分两种发奖方式（`LuckyGourdAdIncentiveInfo.rightsGainMethod`）**

```
rightsGainMethod=4, clickStayTime=11/15,
prompt=点击后停留%s秒，免费领取奖励
```
这种是「点击 + 原地停留 N 秒」型，服务端要真实点击事件（有 clickMonitor 上报），
纯客户端伪造回调过不了。

**② 竞价赢家每轮不同，只有网易自家 SDK 是纯客户端判定**

```
notifyRewardLoss(isWin=false lossReason=low_price winChannel=KUAISHOU_SDK)
```
- 网易 lkgd（`CLOUDMUSIC_SDK`）：客户端回调即可，实测成功
- 百度 / 快手 / 穿山甲：带 server-side verification，伪造必被拒

模块现在的处理：非 lkgd 轮次秒退，UU 提示「广告未完整播放，请重新观看」——
**点「重新观看」就是重新竞价**，刷到 lkgd 轮次才有机会。

### 5.2.3 为什么「时长到账了，但进度条不涨」（11-08 19:52 分析）

本轮实证：明细里 `2026-11-08 19:49:22 +1小时` 到账，但 4 个档位全灰。

```
VIEW.RewardVideoProgressView.setWatchVideoCount(0)     ← 重进页面 5 次全是 0
```

不是 UI 缓存，是服务端返回的「今日观看视频数」就是 0。原因是**两条链路独立**：

| 链路 | 触发方式 | 本轮结果 |
|---|---|---|
| 加时长 | 客户端 `onAdReward` 回调 → UU 服务端记一笔 | ✅ 伪造成功，+1h |
| 进度计数 | 广告 SDK 上报「有效观看完成」→ 服务端累加 | ❌ 秒退广告，SDK 没产生有效观看事件 |

本轮广告要求「点击后停留 15 秒」，模块 6.4 秒就 `finish()` 了，
`hasArrivedRights=false` 全程未变，SDK 的 `handleValidRightArrived()` 轮询 20 次也没达标。
网络日志里只有 `/v3/ad/reward/history`（明细查询），上报接口走易盾 native SSL 层，Java 层抓不到。

**具体 bug（已修）**：`skipAdByCallback()` 里
`writeField(hasArrivedRights, true)` / `hasMatchClickStayTimeRights` 原本写在
`if (ad == null || state == null) return;` **之后**；而本轮 `ad=null state=null`，
提前 return 导致这两个状态位从来没被置上。已把置位移到判空之前，
让 SDK 有机会认为「权益已到达」并走上报。待真机验证进度是否 +1。

> 影响面：进度只影响 3/6/9 档的里程碑奖励与 UI 展示，每次点击的时长照拿。
> 若状态位修复后进度仍不涨，说明上报在 native 层或必须真实观看，
> 只能改「半自动」模式（广告真播完、模块自动关页）。

### 5.2.2 抓包能力边界（实测）

- UU 的接口全部走 `mg.uu.163.com` / `mg.uu.tx163.com` / `mc.uu.163.com`
- `okhttp3.Request$Builder` 能 hook 到**请求 URL**（已实现，日志里能看到 `/v3/boost_tip`、`/v3/account/info` 等）
- 但 `okhttp3.internal.http.RealInterceptorChain` **不存在** → UU 是自研网络层 + 易盾 native SSL
  （`libnetease_ssl.so`），**响应内容在 Java 层抓不到**
- 想看响应只能 tcpdump/PCAPdroid 抓 TLS 外的元数据，或直接看 UI 行为（本次就是靠进度条变化定位的）

### 5.3 如果哪天失效了，按这个判读

第一次排查请把「详细日志」打开、「免广告领时长」关掉，只观察：

### 结局 A：`RewardVideoActivity` 有日志，但没有任何 `CB`（广告回调）

说明领奖链走的是 **UU 自己的 H5/接口**，不是标准激励视频 SDK。这时应该：
- 看 `NET request:` 那几行，找 `reward` / `boost_time` 的接口
- 真正的判定在响应里，回到 QQReader 的老路：改响应（比改回调更靠谱）

### 结局 B：`CB` 有 `onRewardVerify(false, ...)` 或 `onRewardArrived(false, ...)`

说明**广告看了但没认证通过**（穿山甲 S2S / 快手服务端验证）。这种最难受：
- 客户端改成 `true` 只是骗自己，服务端不认
- QQReader 就是死在这一步（`giveadreward` 返回 `isValid=false`）
- 唯一出路是伪造"广告平台 → UU 服务端"的回调（基本等于攻击广告平台，不建议）

### 结局 C：`CB` 出现 `onRewardVerify(true, ...)` / `onRewardArrived(true, ...)`

说明**发奖看客户端回调**，这时打开「免广告领时长」开关就有戏：
- 模块会在 `onShow` 后 800ms 主动调 reward、再 600ms 掉 close、`finish()` 广告页
- 验证点：时长真的 +N 分钟，且下次进页面次数/进度变了

### 结局 D：一条日志都没有

不是 hook 写错了，是**注入没活下来**（易盾 native 检测）。先解决这个，再谈功能：
- 查 `adb logcat | grep -i "dexshell\|secsdk\|netease_hook"` 有没有异常退出
- LSPosed 换 "注入到应用" 模式、或换更低版本的 UU 试
- 实在不行，只能上 frida + 反反调试（`frida-server` + `libsecsdk` 检测点 patch），成本比模块路线高一个量级

---

## 6. 与已有结论的衔接

`out\HookVip_biubiu_原理与UU可行性报告.md` 里判断"UU 需要先脱壳"——**这条判断可以放宽**：

- 脱壳的目的是"看到 UU 自己的混淆类名"，用来找 hook 点
- 但本方案绕开了这个需求：入口类名来自明文 manifest，广告回调来自公开的 SDK 类名，UU 自己的内部判定先用"网络层 + 行为观察"逼近，再针对性补 hook
- 脱壳仍然有用（能一次性看清 `RewardVideoActivity` 到底调了什么），但它从"必要前置"降级为"加速手段"

---

## 7. 风险

| 风险 | 说明 |
|---|---|
| 违反服务条款 | 伪造"看完广告"骗奖励，本质是刷量。网易对这类行为有风控，账号可能被限权/封禁 |
| 广告主/平台侧 | 穿山甲、快手都有服务端验证，硬伪造可能触发广告平台的异常上报 |
| 维护成本 | UU 一更新就换壳/换类名，本模块的"已知类名清单"要跟着改（biubiu 那边 HookVip 返工了 4 次） |
| 只做研究 | 这套代码的价值在"看懂链路"，不是"稳定白嫖" |

*本文档与代码仅用于安全研究与技术学习。*
