# MiPush Separate：开发任务书与复现规范

本文是一个脱离具体设备和工作区环境的实现说明，供其他 AI 或 Android 开发者复现
“按真实来源应用分别分组 MiPush 通知”的 LibXposed 模块。文档只描述通用技术要求、
实现依据和验证方法，不包含设备序列号、绝对路径、个人环境信息或特定消息内容。

## 1. 任务目标

开发一个使用 LibXposed API 102 的 LSPosed 模块，满足以下行为：

- 同一个目标应用的 MiPush 通知保持在同一个可折叠分组中；
- 不同目标应用的 MiPush 通知使用不同分组，不能被 XMSF 的包级自动分组折叠到一起；
- 收起状态栏时，尽量保留每个来源分组对应的通知图标；
- 普通应用通知、XMSF 自身服务通知和没有真实目标来源的通知不处理；
- 不修改 MiPushFramework，不修改 SystemUI APK，不写入系统通知数据库；
- 使用 LibXposed API 102，不调用 root 命令；
- 集成本地测试通知发送器，便于在没有真实推送服务时验证分组流程。

## 2. 开始前必须审核任务书和操作系统

不要直接假设其他设备可以复用本任务书中的类名、包名或 Hook 位置。开始编码前，必须
确认目标系统是否与参考实现使用相同或兼容的通知架构。

至少检查以下内容：

1. Android 主版本、API Level、ROM 分支和是否使用 AOSP 通知框架；
2. system_server 中是否存在
   com.android.server.notification.GroupHelper；
3. GroupHelper 是否仍包含 onNotificationPosted、onNotificationRemoved 和延迟
   自动分组相关方法；
4. 自动分组是否通过 mCallback 或等价 callback 创建 summary 和 child 关系；
5. SystemUI 中是否存在以下类，以及实际包名和构造器签名：

   ~~~text
   com.android.systemui.statusbar.notification.icon.ui.viewmodel.NotificationIconsViewData
   com.android.systemui.statusbar.notification.icon.domain.interactor.ActiveNotificationIconModel
   ~~~

6. SystemUI 进程在 LSPosed 中实际显示的作用域名称和分发包名；
7. MiPushFramework 实际发布通知时的 packageName、opPkg、tag、id 和 extras；
8. 当前 LSPosed 是否支持 LibXposed API 102，以及目标 ROM 是否允许对目标类进行运行时
   Hook。

如果上述类、方法、callback、参数顺序或通知流程不同，必须先读取目标 ROM 对应的
framework/SystemUI 源码或反编译结果，再调整实现。不能因为 Android 版本相同就认为
Hook 可以直接复用；ROM 分支、厂商改动和混淆都可能改变实现。

## 3. 原始方案的可行性审核

常见旧任务书会建议只 Hook：

~~~text
com.android.systemui.statusbar.phone.NotificationGroupManager#getGroupKey(StatusBarNotification)
~~~

这个入口不能作为现代 AOSP 的唯一方案，原因是：

- 自动分组通常在 system_server 的 GroupHelper 中完成；
- 只返回不同的 group key，不能自动创建真正的 group summary；
- 为每条通知返回唯一 key 会破坏同一来源应用的多通知分组；
- SystemUI 可能已经在进入旧版分组管理器前完成了自动分组和通知图标去重。

因此实现应以 system_server/GroupHelper 为分组主入口，再根据目标系统的实际图标处理
流程决定是否增加 SystemUI 层的来源图标 Hook。

## 4. 工程基础要求

建议配置：

~~~text
compileSdk = 36
minSdk = 23
targetSdk = 35
io.github.libxposed:api:102.0.0  // compileOnly
sourceCompatibility = Java 8
targetCompatibility = Java 8
~~~

API 102 模块声明：

~~~properties
minApiVersion=102
targetApiVersion=102
staticScope=true
exceptionMode=protective
autoHotReload=false
~~~

入口资源位于：

~~~text
app/src/main/resources/META-INF/xposed/java_init.list
app/src/main/resources/META-INF/xposed/module.prop
app/src/main/resources/META-INF/xposed/scope.list
~~~

入口类应继承现代 API 的 XposedModule：

~~~java
public final class MainHook extends XposedModule {
    @Override
    public void onModuleLoaded(ModuleLoadedParam param) { }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) { }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) { }
}
~~~

每个进程只安装一次 Hook。对关键方法或构造器先执行 API 102 支持的 deoptimize，再使用
protective exception mode，避免 ART 内联或异常影响系统进程。

## 5. LSPosed 作用域

默认需要勾选：

~~~text
System Framework
System UI
~~~

如果目标 ROM 的 LSPosed 日志显示 SystemUI 以 android 作为特殊分发包名，再补勾选：

~~~text
Android System
~~~

通常不需要勾选：

~~~text
com.xiaomi.xmsf
~~~

System Framework 用于 system_server 分组 Hook，System UI 用于来源 summary 和状态栏
图标处理。实际作用域必须以目标设备的 LSPosed 日志为准，不能只照抄参考系统的推荐标记。

## 6. MiPush 来源识别

参考实现使用以下常量：

~~~java
XMSF_PACKAGE = "com.xiaomi.xmsf";
MODULE_PACKAGE = "com.enyao.mipushseparate";
EXTRA_TARGET_PACKAGE = "target_package";
EXTRA_MIUI_TARGET_PACKAGE = "miui.targetPkg";
EXTRA_XMSF_TARGET_PACKAGE = "xmsf_target_package";
EXTRA_MODULE_TEST_NOTIFICATION = "mipushseparate.test_notification";
SOURCE_GROUP_PREFIX = "mipushseparate:";
~~~

从 Notification.extras 按以下顺序读取目标应用：

~~~java
String target = extras.getString("target_package");
if (TextUtils.isEmpty(target)) target = extras.getString("miui.targetPkg");
if (TextUtils.isEmpty(target)) target = extras.getString("xmsf_target_package");
~~~

真实 MiPush 通知必须满足以下条件之一：

~~~java
"com.xiaomi.xmsf".equals(sbn.getPackageName())
        || "com.xiaomi.xmsf".equals(sbn.getOpPkg())
~~~

只有在能提取到非空目标包名时才处理。若通知的 packageName 已经是目标应用而 opPkg
仍是 XMSF，可以使用该 packageName 作为来源。没有目标包名的 XMSF 自身通知必须放行。

模块内置测试通知使用模块自身发布，但必须带有专用测试标记和目标包名，不能仅因为通知
来自模块自身就把它识别为真实 MiPush。

## 7. system_server 分组实现

### 7.1 Hook 目标

Hook：

~~~text
com.android.server.notification.GroupHelper
~~~

至少处理：

~~~text
onNotificationPosted
onNotificationRemoved
onNotificationPostedWithDelay
~~~

考虑 ROM 重载和参数变化，建议遍历 getDeclaredMethods()，按方法名逐个安装 Hook，
不要只假设一个固定签名。

### 7.2 来源分组状态

每个来源分组的状态键至少应包含用户、发布者和真实来源：

~~~text
sourceGroupId = userId + "|" + publisherPackage + "|" + sourcePackage
groupName     = "mipushseparate:" + sourcePackage
summaryId     = 0x40000000 | (sourcePackage.hashCode() & 0x3fffffff)
~~~

每个状态对象保存：

- userId；
- 发布包名；
- groupName；
- 稳定的 summaryId；
- 按通知 key 排列的 LinkedHashMap；
- 是否已经创建 summary 的标记。

必须把发布者加入状态键，避免不同用户或不同发布包使用相同来源包名时互相污染。

### 7.3 onNotificationPosted 流程

~~~text
找到 NotificationRecord
    ↓
提取 StatusBarNotification 和真实 sourcePackage
    ↓
不是 MiPush：放行原方法
    ↓
创建或取得 sourceGroupId 对应的状态
    ↓
记录当前 notification key
    ↓
首次出现该来源时调用 addAutoGroupSummary
    ↓
对该来源所有已知通知调用 addAutoGroup(key, groupName, true)
    ↓
根据原方法返回类型返回同步分组结果或默认值
~~~

必须调用 GroupHelper 的自动分组 callback。仅修改 Notification 的 group key，通常
不会创建真正的 summary。

summary 的属性应从该来源第一条通知构造，至少考虑：

~~~text
flags
notification.getSmallIcon()
notification.color
notification.visibility
Notification.GROUP_ALERT_CHILDREN
channelId
~~~

在已验证会发生 ranking 时序问题的系统上，summary 创建后不要对每个后续通知重复发布
summary；后续通知只加入已有分组。

### 已有应用分组的 Android 16 兼容规则

如果通知已经由发送方设置了应用自己的 group（`isAppGroup()` 且
`Notification.group != null`），跳过 MiPushSeparate 对 child 的 `addAutoGroup()`，但可以
使用发送方的原始 group 调用一次 `addAutoGroupSummary()`，并放行原始 GroupHelper 流程。
不得把所有带有
`StatusBarNotification` group key 的通知都当成应用分组，因为 override group 也可能存在。
判断目标是发送方原始的应用 group；旧框架没有 `isAppGroup()` 时才回退到非空原始 group
语义。

该分支的 summary 必须与 child 使用完全相同的原始 group；不得清除或替换原始
`Notification.group`，也不得通过 NMS/SystemUI 事后清除 `FLAG_SILENT`。它修复的是 double
grouping，同时补齐 app group 的 summary，而不是针对某个应用的 workaround。对于原始
`Notification.group == null` 的 MiPush 通知，仍使用每个来源独立的
`mipushseparate:<source>` summary 和 `addAutoGroup()`。
实现时 summary 的 `groupName` 应取 child 的完整 `StatusBarNotification.getGroupKey()`；
仅使用 `Notification.group` 原始短字符串会造成 summary/child group key 不一致。

### 7.4 onNotificationRemoved 流程

~~~text
从来源状态中移除 notification key
    ↓
仍有 child：保留 summary
    ↓
没有 child：调用 removeAutoGroupSummary
    ↓
删除来源状态
~~~

### 7.5 延迟自动分组

某些 Android 版本会对没有 summary 的通知执行延迟强制分组，并按发布包名聚合。已创建
来源分组后，对已经识别的 MiPush 通知跳过该延迟路径，普通通知继续执行原方法，避免
不同目标应用稍后再次被合并。

## 8. SystemUI 来源图标处理

这一层必须根据目标 ROM 实际代码决定是否启用。若目标系统不存在对应类或已经采用不同
的图标去重方式，不应强行安装以下 Hook。

### 8.1 NotificationIconsViewData

参考类：

~~~text
com.android.systemui.statusbar.notification.icon.ui.viewmodel.NotificationIconsViewData
~~~

对实际存在的构造器安装 Hook，只调整第一个参数中的通知图标对象列表：

1. 识别 groupKey 以 mipushseparate: 开头的来源 summary；
2. 将来源 summary 排到列表前面，减少它们被普通通知挤出可见列表的机会；
3. 其他构造参数保持原样；
4. 非来源通知不修改。

### 8.2 ActiveNotificationIconModel

参考构造器：

~~~text
ActiveNotificationIconModel(
    String key,
    String groupKey,
    Icon shelfIcon,
    Icon statusBarIcon,
    Icon aodIcon,
    boolean isAmbient
)
~~~

当前参考实现中 groupKey 是 args[1]，三个图标字段是 args[2]、args[3] 和 args[4]。
实际系统若签名不同，必须以反编译或源码为准。

来源图标处理策略：

~~~text
来源图标的 Icon.toString() 尚未被其他来源占用
    -> 保留 MiPush 通知自身的 smallIcon

相同 Icon.toString() 已被其他来源占用
    -> 查询 sourcePackage 的 ApplicationInfo.icon
    -> 用 Icon.createWithResource(sourcePackage, applicationInfo.icon) 区分来源
    -> 同时替换 shelf/status-bar/AOD 图标字段
~~~

不要无条件替换所有 MiPush 图标。优先保留推送自身的 smallIcon，只在不同来源共享同一
图标身份并会被 SystemUI 去重时使用来源应用图标作为后备标识。来源应用没有可读取的
launcher 图标时，应保留原图标并记录受控日志。

## 9. 内置测试发送器

测试发送器放在模块设置页中，不需要真实 MiPush 服务端，也不修改 MiPushFramework。
它发布的是模块自身通知，但沿用最终分组流程所需的目标字段：

~~~text
target_package = <测试来源 A 或测试来源 B>
miui.targetPkg = <测试来源 A 或测试来源 B>
mipushseparate.test_notification = true
~~~

建议提供两个按钮：

- 同时发送两个来源各多条通知，用于验证来源分组和 summary；
- 按交替顺序分时发送，用于验证通知分时到达时旧 summary 不会异常消失。

测试通知应使用不同的测试 smallIcon，通知 ID 应按来源稳定生成，避免两个来源因为固定
ID 被系统视为同一条通知。测试发送器不应伪造 XMSF UID。

真实 MiPush 测试由用户在 MiPush Manager 的日志页面选择两个不同来源的消息并手动 Replay；
测试过程中可以同时监听日志，但不要让模块擅自修改 MiPushFramework 或自动重放用户消息。

## 10. Launcher 隐藏与设置入口

不要直接禁用唯一的设置 Activity。建议让 MainActivity 提供 LSPosed Manager 专用入口，
再用独立的 LauncherAlias 提供桌面图标：

~~~xml
<activity
    android:name=".MainActivity"
    android:exported="true">
    <intent-filter>
        <action android:name="android.intent.action.MAIN" />
        <category android:name="de.robv.android.xposed.category.MODULE_SETTINGS" />
    </intent-filter>
</activity>

<activity-alias
    android:name=".LauncherAlias"
    android:targetActivity=".MainActivity"
    android:enabled="true"
    android:exported="true">
    <intent-filter>
        <action android:name="android.intent.action.MAIN" />
        <category android:name="android.intent.category.LAUNCHER" />
    </intent-filter>
</activity-alias>
~~~

隐藏开关只切换 LauncherAlias：

~~~java
getPackageManager().setComponentEnabledSetting(
        new ComponentName(this, "<module.package>.LauncherAlias"),
        hidden
                ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                : PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        PackageManager.DONT_KILL_APP);
~~~

这样隐藏桌面图标不会停止 Hook，并且 LSPosed Manager 可以通过
de.robv.android.xposed.category.MODULE_SETTINGS 继续打开设置页。若 Manager 或 ROM 不支持
该类别，必须保留普通 Activity 的可访问恢复路径。

## 11. 测试与验收标准

### 11.1 启动和作用域

1. 构建并安装模块；
2. 在 LSPosed 启用模块；
3. 勾选目标系统实际需要的 framework/SystemUI 作用域；
4. 完整重启设备；
5. 确认日志中出现 system_server 和 SystemUI 的模块加载记录。

### 11.2 本地测试

1. 允许模块发送通知；
2. 发送两个来源的多条测试通知；
3. 确认两个来源各自有独立 summary；
4. 确认来源 A 和来源 B 的 group name 不同；
5. 清除或分时到达通知，确认另一来源的 summary 不会被错误删除；
6. 收起状态栏，检查不同来源的图标是否仍能同时保留。

### 11.3 真实 MiPush Replay

1. 在 Manager 的日志页面选择来源应用 A 的消息并手动 Replay；
2. 再选择来源应用 B 的消息并手动 Replay；
3. 记录 Replay 前后的通知 key、group name、packageName 和 opPkg；
4. 确认同一来源的多条通知进入同一个分组；
5. 确认不同来源的通知没有进入共同的 XMSF 分组；
6. 确认普通应用通知不受影响。

### 11.4 日志和 dumpsys

日志示例：

~~~bash
adb logcat -b all -d | grep -E \
  'MiPushSeparate|LSPosedFramework|source group|source icon|FATAL EXCEPTION'
~~~

可用 dumpsys notification 检查：

~~~bash
adb shell dumpsys notification --noredact
~~~

正常日志可能包含：

~~~text
loaded API=102 process=system systemServer=true
installed system_server hooks
hooked SystemUI ActiveNotificationIconModel#...
created source summary source=<target-package>
applied source group source=<target-package> count=<number>
~~~

重点确认没有：

~~~text
FATAL EXCEPTION
Ranking map does not contain key
source grouping failed
SystemUI hook installation failed
~~~

## 12. 兼容性检查清单

其他 AI 在复现或移植前，必须逐项填写以下结果：

~~~text
[ ] Android/API Level：
[ ] ROM/系统分支：
[ ] GroupHelper 实际完整类名：
[ ] GroupHelper 自动分组方法名和参数：
[ ] callback 字段或等价调用方式：
[ ] NotificationRecord 获取 StatusBarNotification 的方式：
[ ] MiPush packageName/opPkg 行为：
[ ] MiPush 目标包名 extras 实际字段：
[ ] SystemUI 图标数据类实际完整类名：
[ ] ActiveNotificationIconModel 实际构造器签名：
[ ] 图标去重发生在哪个方法或数据流：
[ ] LSPosed 对 SystemUI 的实际分发包名：
[ ] API 102 是否可用：
[ ] 本地测试、同时到达和分时到达是否分别通过：
~~~

任何一项与参考实现不一致，都应先修改 Hook 适配层并重新验证，不能直接把参考实现的
反射字段、参数索引或作用域列表复制到目标设备。

## 13. 安全与回滚要求

- Hook system_server 和 SystemUI 具有导致系统界面或通知服务异常的风险；
- 开发时使用 protective exception mode，并保留详细但不包含消息隐私的调试日志；
- 如果出现系统进程崩溃、通知异常或循环重启，应在 LSPosed 中禁用模块并重启；
- 不执行 su、killall 或其他 root 命令；
- 不修改 MiPushFramework，除非用户另行明确要求；
- 不在日志中输出通知正文、账号、设备序列号或其他敏感信息。

## 14. 参考工程文件结构

~~~text
app/src/main/java/<module-package>/MainHook.java
    API 102 入口、system_server 分组 Hook、SystemUI 来源图标 Hook

app/src/main/java/<module-package>/MainActivity.java
    本地测试通知、Launcher 隐藏、模块设置页

app/src/main/AndroidManifest.xml
    通知权限、MainActivity、LauncherAlias

app/src/main/res/drawable/
    本地测试使用的不同 smallIcon

app/src/main/resources/META-INF/xposed/
    java_init.list、module.prop、scope.list
~~~

本任务书描述的是参考 Android 16/AOSP 通知架构下的实现路径，不是跨 ROM 的稳定 ABI。
移植到其他操作系统、Android 大版本、厂商 SystemUI 或不同 MiPushFramework fork 时，必须
先完成第 2 节和第 12 节的兼容性审核，再决定哪些 Hook 可以复用。

## 15. REAL 回归通过记录

参考环境的最终 REAL 回归已通过：同一来源的 child 能加入其 app-group summary，Heads-Up
保持正常，不同 MiPush 来源的状态栏图标不再互相覆盖。日志中可观察到 summary child count
从 3 增加到 4，delayed forced grouping 被跳过，通知清除后 summary 正常移除。

本轮未发现 source grouping failure、summary creation failure、ranking map 错误、SystemUI/
system_server hook 安装失败或进程崩溃。该记录只代表参考 Android 16/Lunaris AOSP 环境；
其他系统仍必须重新审核实际的 `StatusBarNotification.getGroupKey()` 格式和 SystemUI 图标
数据流。
