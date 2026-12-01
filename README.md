# MiPush Separate

MiPush Separate 是一个基于 LibXposed API 102 的现代 LSPosed 模块，用于将由
XMSF 代理发布的 MiPush 通知按真实目标应用分别分组。

它在 system_server 的 AOSP GroupHelper 中创建真正的自动分组 summary 和子通知关系，
并在 SystemUI 中优先保留不同来源 summary 的状态栏图标。模块不修改 MiPushFramework、
系统 APK、通知数据库或其他应用的通知内容。

## 功能

- 同一个目标应用的 MiPush 通知进入同一个可折叠分组。
- 不同目标应用的 MiPush 通知进入不同分组，不会被 XMSF 的公共包级分组混合。
- 每个来源分组拥有独立 summary，优先使用同组最新有效子通知的图标。
- 收起状态栏时，SystemUI 优先展示 MiPushSeparate 来源 summary，尽量保留不同来源的图标。
- 兼容 Android 16 中已经设置应用自定义 Notification.group 的 MiPush 通知，避免重复 forced auto-grouping 破坏静音、震动和 Heads-Up 行为。
- 内置测试发送器，不依赖真实 MiPush 服务端即可验证同时到达和分时到达两种时序。
- 可在 Launcher 中隐藏模块图标；隐藏只影响桌面入口，不会停止 Hook 或通知功能，并保留 LSPosed Manager 的模块设置入口。

## 工作原理

### MiPush 来源识别

模块按以下顺序从通知 extras 读取真实目标包名：

1. target_package
2. miui.targetPkg
3. xmsf_target_package

同时要求通知由 XMSF 代理发布，即 packageName 或 opPkg 为 com.xiaomi.xmsf。
当 delegated notification 的 packageName 已经是目标应用、而 opPkg 是 XMSF 时，模块也会
使用该 packageName 作为来源。

没有目标包名的 XMSF 自身通知、普通应用通知和无法确认真实来源的通知会放行，不参与
MiPushSeparate 分组。模块自己的测试通知带有 mipushseparate.test_notification=true
标记，因此不会把普通模块通知误判为真实 MiPush。

### system_server 分组

模块 Hook：

~~~text
com.android.server.notification.GroupHelper#onNotificationPosted
com.android.server.notification.GroupHelper#onNotificationRemoved
com.android.server.notification.GroupHelper#onNotificationPostedWithDelay
~~~

来源状态按用户、发布包名和真实目标包名隔离。普通的未分组 MiPush 通知使用：

~~~text
groupKey = mipushseparate:<target-package>
~~~

同一来源有至少两条通知时，模块调用 AOSP 的自动分组 callback 创建 summary，再将该来源的所有
通知加入同一分组。仅修改 groupKey 不会创建真正的 summary，因此不是本模块采用的方案。
来源通知全部移除后，对应 summary 状态也会清理；延迟分组路径会阻止 Android 16 后续把
不同来源重新合并到公共 XMSF 分组。

### Android 16 已有应用分组

如果通知在进入本模块前已经由发送方设置了应用自己的 Notification.group，且
StatusBarNotification.isAppGroup() 为真，模块不会再对 child 调用 MiPushSeparate 的
forced addAutoGroup()。它会使用 child 的完整有效 group key 补齐原始 app group 的
summary，然后放行原始 GroupHelper 流程。

该分支：

- 保留发送方的原始 Notification.group；
- 不新增 mipushseparate:<source> override group；
- 不主动清除 FLAG_SILENT；
- 避免重复 forced grouping 造成 ranking adjustment；
- 使用完整有效 group key，而不是只使用 Notification.group 的短字符串。

这样可以保留 Android 16 原有的声音、震动和 Heads-Up 语义，同时让已有 app group 具备
完整的可折叠 summary topology。

### 上游分组与 SystemUI 图标

目标应用身份发布的通知交给上游和系统处理。XMSF 本地发布的显式组先等待系统的延迟分组检查，
已有活动摘要时沿用该摘要。Separate 只尝试为同组、同来源且缺少摘要的 XMSF 通知补摘要，
至少需要两条活动子通知。补建请求等待发布期间跳过该组的原生延迟聚合。等待期限为 3 秒，
超时后由后续符合条件的通知触发重试。
构造期修正和稀疏组保护继续用于 Separate 创建的摘要。

对于 XMSF 以目标包身份代发的系统自动分组，创建或更新摘要时复用同组最新有效子通知的图标。
SystemUI 优先使用已渲染的子通知图标描述，尚未取得时使用子通知的 smallIcon。
在已核对的 Lunaris SystemUI 图标过滤路径中，已确认的 MiPush 通知按用户和来源应用
去重，避免不同来源的等尺寸位图被合并。没有 MiPush 候选时沿用系统过滤流程。
系统的图标槽位限制仍然适用。

模块兼容现代 SystemUI 的 NotificationIconsViewData 数据流，将
mipushseparate: 来源 summary 排在普通通知之前，降低状态栏容量有限时旧来源图标被
新通知长期挤出的概率。对于已存在的 app-group summary，模块只在能够通过 summary
身份和来源关系确认时处理；无法确认时保留系统原始行为。

summary 图标来自同组最新有效子通知。这意味着：

- 不同来源使用不同 smallIcon 时，状态栏可以显示不同来源图标；
- 同一来源后续通知不会二次发布 summary；
- 目标图标不可读取或超过系统图标槽位时，状态栏仍可能无法同时显示所有来源；
- smallIcon 只用于显示，不作为真实来源识别依据。

## 兼容性边界

当前实现以 Android 16/AOSP 风格通知架构和 Lunaris AOSP 参考环境为验证基线。它不是
跨 ROM 的稳定 ABI。复用到其他系统前，必须重新确认：

- Android/API Level、ROM 分支和通知服务是否基于 AOSP；
- GroupHelper 的完整类名、方法重载、参数顺序和 callback；
- NotificationRecord 获取 StatusBarNotification 的方式；
- MiPushFramework 实际通知中的 packageName、opPkg、tag、id 和 extras；
- SystemUI 的图标数据类、构造器签名和去重位置；
- LSPosed 对 System Framework、SystemUI 以及可能的 android 分发包的实际作用域；
- 目标环境是否支持 LibXposed API 102。

Android 版本相同不代表 ROM 的内部实现相同。若上述任一项不同，应先读取目标 ROM
源码或反编译结果，再增加适配层并重新验证。

## 作用域与安装

模块使用 API 102 现代入口，元数据位于：

~~~text
app/src/main/resources/META-INF/xposed/java_init.list
app/src/main/resources/META-INF/xposed/module.prop
app/src/main/resources/META-INF/xposed/scope.list
~~~

推荐作用域：

- System Framework（system）
- System UI（com.android.systemui）

scope.list 同时包含 android，用于兼容部分 ROM 将 SystemUI 首次分发报告为 android
的情况。如果目标设备的 LSPosed 日志确实显示该分发形式，再在 Manager 中补选 Android
System。通常不需要勾选 com.xiaomi.xmsf。

安装步骤：

1. 构建并安装 APK。
2. 在 LSPosed 中启用 MiPush Separate。
3. 勾选 System Framework 和 System UI；必要时补选 Android System。
4. 停用其他通知分组、自动展开或取消分组模块，避免多个 Hook 互相覆盖。
5. 重启设备。修改 system_server/SystemUI 作用域后建议完整重启，不要只重启目标应用。

## 构建

工程使用 compileSdk 36、Android Gradle Plugin 8.13.0、Java 8 源码兼容级别以及
io.github.libxposed:api:102.0.0 的 compileOnly 依赖。构建环境需要：

- JDK 17 或更高版本；
- Android SDK Platform 36；
- Android Build Tools 36.0.0；
- 与 AGP 8.13.0 兼容的 Gradle 发行版，例如 Gradle 8.13。

仓库不包含 Gradle Wrapper。在项目根目录执行：

~~~bash
gradle --no-daemon :app:assembleDebug
gradle --no-daemon :app:assembleRelease
~~~

输出文件：

~~~text
app/build/outputs/apk/debug/app-debug.apk
app/build/outputs/apk/release/app-release.apk
~~~

Release 变体使用本地 debug keystore，适合个人设备验证，不是正式发布签名包。依赖
解析失败时可以在依赖已缓存的环境中增加 --offline；不要仅为解决网络或环境问题随意
升级 AGP、compileSdk 或 LibXposed API 版本。

## 内置测试

1. 构建并安装 Debug 或 Release APK。
2. 在 LSPosed 中启用模块，勾选 System Framework 和 System UI 后重启。
3. 打开 MiPush Separate，授予通知权限。
4. 点击“发送 2 个来源各 3 条测试通知”。
5. 下拉通知面板，确认 alpha、beta 分别显示为一个可折叠组。
6. 收起通知面板，确认两个来源 summary 的图标可以同时出现。
7. 点击“分时发送测试（间隔 2.5 秒）”，等待约 15 秒后重复检查。

测试发送器使用两个模拟来源：

~~~text
com.example.mipush.source.alpha
com.example.mipush.source.beta
~~~

每个来源发送 3 条通知，并使用不同的 smallIcon。分时测试顺序为：

~~~text
alpha-1 → beta-1 → alpha-2 → beta-2 → alpha-3 → beta-3
~~~

期望结果：

- alpha 和 beta 各有一个独立 summary；
- 每个 summary 下有对应来源的 3 条子通知；
- 两个来源的 groupKey 不同；
- 同一来源通知不被拆成多个独立卡片；
- 收起状态栏时可以看到两个来源图标；
- 不出现 FATAL EXCEPTION 或 Ranking map does not contain key。

辅助检查命令：

~~~bash
adb logcat -b all -d | grep MiPushSeparate

adb shell dumpsys notification --noredact | grep -E -A12 -B4 \
  'mipushseparate:com.example.mipush.source'
~~~

## 真实 MiPush 验证

内置测试只验证模块自身发布的模拟通知；真实 MiPush 端到端验证还需要实际收到带有
目标包名 extras 和有效 smallIcon 的通知。建议至少分别验证：

- 同一目标应用的连续通知能保持在同一分组；
- 不同目标应用不会合并到同一个 XMSF 分组；
- 已经设置应用 Notification.group 的通知仍保留原始 group、声音、震动和 Heads-Up；
- 分时到达时 summary 和既有子通知不会消失；
- 日志和 dumpsys notification 中没有本模块引起的 ranking map 崩溃。

需要区分“通知被替换”和“summary/icon 显示异常”：

- 旧通知 key 仍存在、只有状态栏图标变化：优先排查 summary 或 SystemUI 图标渲染；
- 旧通知 key 已不存在、只剩新内容：可能是 MiPushFramework 使用相同的
  (package, tag, id, user) 身份更新了原通知，本模块不会改变该通知身份。

## Launcher 图标设置

主界面的“应用显示选项”可以禁用独立的 LauncherAlias。这只隐藏桌面图标，不会
停止模块 Hook，也不影响 LSPosed Manager 的模块设置入口。

隐藏后可以直接启动设置页面：

~~~bash
adb shell am start -n com.enyao.mipushseparate/.MainActivity
~~~

恢复桌面图标：

~~~bash
adb shell pm enable \
  com.enyao.mipushseparate/com.enyao.mipushseparate.LauncherAlias
~~~

## 风险与回滚

这是对 system_server 和 SystemUI 的运行时 Hook。若出现 system_server、SystemUI
或通知异常：

1. 在 LSPosed 中禁用本模块；
2. 重启设备；
3. 如问题只出现在某个 ROM，保留脱敏日志并先重新核对该 ROM 的 GroupHelper、
   有效 group key 和 SystemUI 图标数据流。

模块不修改系统分区、MiPushFramework、系统 APK、通知数据库或其他应用的通知内容。

## 参考

- [AOSP GroupHelper（Android 16 QPR2）](https://android.googlesource.com/platform/frameworks/base/+/android16-qpr2-release/services/core/java/com/android/server/notification/GroupHelper.java)
- [AOSP NotificationManagerService（Android 16）](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android16-release/services/core/java/com/android/server/notification/NotificationManagerService.java)
- [MiPushFramework](https://gitlab.com/magisk3171/MiPushFramework)
