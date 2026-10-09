---
name: mipush-separate-maintenance
description: 维护 MiPush Separate 的 LibXposed API 102 通知分组模块，覆盖 system_server GroupHelper、Android 16 app-group 兼容、SystemUI summary 图标和内置测试。
---

# MiPush Separate 维护技能

用于后续 Agent 在本模块中进行通知分组修复、跨 ROM 适配、测试发送器维护、文档更新和构建验证。
模块的当前参考环境是 Android 16/AOSP 风格通知架构与 Lunaris AOSP；所有其他 ROM 都必须
重新审核内部类名、方法签名和通知数据流。

## 开始前

1. 先阅读仓库根目录 README.md 和本目录 NOTES.md。
2. 再阅读 docs/MiPush分组验证总结.md，必要时核对 docs/MiPushSeparate最终实现复现说明.md。
3. 执行 git status --short --branch、git diff --stat 和 git diff，识别已有 staged/unstaged 改动。
4. 确认工作范围是 mipush-notification-grouping，不要跨入相邻 tsyigate 或
   sources/mipush-framework 目录。
5. 保留用户已有改动；不要使用 git reset --hard、git checkout -- 或清理整个工作区。

## 平台兼容性审核

在新增或修改 Hook 前，必须先确认目标环境：

- Android/API Level、ROM 分支和通知框架来源；
- com.android.server.notification.GroupHelper 是否存在；
- onNotificationPosted、onNotificationRemoved、onNotificationPostedWithDelay 的
  实际重载和参数顺序；
- NotificationRecord 获取 StatusBarNotification 的方式；
- StatusBarNotification.isAppGroup() 是否可用，以及缺失时的安全回退；
- SystemUI 是否存在 NotificationIconsViewData 及其实际构造器字段；
- MiPushFramework 真实通知的 package、opPkg、tag、id 和目标包名 extras；
- LSPosed Manager 显示的 framework/SystemUI/Android System 作用域；
- 目标环境是否支持 LibXposed API 102。

如果平台不一致，先读取目标 ROM 的源码或反编译结果，再实现适配。不要因为 Android
主版本相同就复用当前参数索引或把目标 ROM 当成稳定 ABI。

## 分组实现规则

- 真实 MiPush 必须能确认 XMSF 代理身份，并能从 target_package、miui.targetPkg、
  xmsf_target_package 或 delegated packageName 提取目标来源。
- 普通应用、没有目标包名的 XMSF 自身通知和无法确认来源的通知必须放行。
- 来源状态键包含 userId、发布包名和目标来源包名。
- 通过 GroupHelper callback 创建 summary 和 child topology；不要只写 Notification.mGroupKey。
- 同一来源使用 mipushseparate:<sourcePackage>；不同来源不得共用状态或 summary。
- 来源通知全量移除后清理状态和 summary。
- 延迟分组路径不能重新把不同来源合并到公共 XMSF 分组。
- 关键 system_server hook 应按方法名兼容重载，并在 API 102 支持范围内考虑 deoptimize 和
  protective exception mode。

## Android 16 app-group 规则

当 child 已有发送方应用 group，且 StatusBarNotification.isAppGroup() 为真、原始
Notification.group 非空时：

- 不对 child 走 MiPushSeparate 的 forced addAutoGroup()；
- 用 child 的完整有效 group key 补 summary；
- 继续原始 GroupHelper 流程；
- 保留原始 group、flags、声音、震动和 Heads-Up 语义；
- 不新增 source override group，不主动清除 FLAG_SILENT；
- 只过滤能够确认属于本模块的 verified sparse summary，结构不确定时放行原生结果。

不要用任意非空 groupKey 代替 isAppGroup() 判断，也不要把短的 Notification.group
当成 summary callback 的完整有效 group key。

## SystemUI 规则

- 只处理能确认属于 mipushseparate: 或 verified app-group summary 的项目。
- 将本模块来源 summary 优先于普通通知，以提高状态栏容量不足时的可见性。
- 来源图标优先从第一条通知的 smallIcon 获取；不能用图标反推来源身份。
- 后续 child 不重复发布 summary，除非已验证目标 SystemUI 不会出现
  Ranking map does not contain key 时序问题。
- 不要改变普通应用通知的排序或图标。

## 构建与测试

要求 JDK 17+、Android SDK Platform 36、Build Tools 36.0.0 和与 AGP 8.13.0
兼容的 Gradle。仓库没有 Gradle Wrapper，使用外部 Gradle：

~~~bash
gradle --no-daemon :app:assembleDebug
gradle --no-daemon :app:assembleRelease
~~~

完成后检查：

~~~bash
git diff --check
git status --short
~~~

设备测试只在任务明确需要时执行：

1. 安装 APK，LSPosed 选择 System Framework/System UI，必要时选择 Android System；
2. 重启后授予通知权限；
3. 运行同时发送和 2.5 秒分时发送测试；
4. 检查 alpha/beta 各自 summary、子通知数量、groupKey、smallIcon；
5. 检查 FATAL EXCEPTION、Ranking map does not contain key 和 Hook 安装失败；
6. 真实 MiPush 测试时确认目标 extras、XMSF publisher 身份和 app-group 行为。

测试日志必须脱敏，设备序列号使用 <device-serial> 占位符，不提交完整 logcat、账号、
凭据、通知正文、dumpsys 或 APK。

## 文档与交付

- 线上说明维护在根目录 README.md；本机路径只允许留在被忽略的本地资料中。
- 实现结论和交接约束维护在 docs/NOTES.md；可执行 Agent 规则维护在本文件。
- 变更前后都核对已有 staged/unstaged 内容，不要把调查期间的资源目录加入本模块。
- 一个 commit 只完成一个逻辑阶段；如果 repository、remote 或 push 目标不明确，只保留本地变更并向用户确认。
- 最终报告要区分：源码/文档变更、构建是否成功、内置测试是否完成、真实 MiPush 是否完成、跨 ROM 是否验证。
