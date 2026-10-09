# MiPush Separate 接手说明

本文档面向后续维护者和 AI Agent，记录本模块经过验证的实现结论、边界和排查方法。
它不包含设备序列号、个人路径、账号、凭据、通知正文或完整原始日志。

## 模块边界

- 本目录是 MiPush Separate 的独立模块目录；源码、构建和文档修改限定在本目录内。
- 上级 mipush/tsyigate/ 和 sources/mipush-framework/ 是相邻主题或上游材料，不是本模块的运行时输入；不要跨目录复制调查日志、APK 或反编译产物。
- README_local.md 是本地工作区说明，不应发布到线上；公开介绍以根目录 README.md 为准。
- docs/本机Android开发环境参考.md 含本机路径，只能作为本机资料，不能复制到公开 README 或通用复现文档。
- docs/MiPush分组验证总结.md 和 docs/MiPushSeparate最终实现复现说明.md 是实现依据和验证记录；引用结论时要保留它们的 Android 16/AOSP 兼容性边界。
- 构建产物、设备导出数据、APK、原始 logcat、keystore 和账号信息不属于源码提交内容。

## 代码地图

- app/src/main/java/com/enyao/mipushseparate/MainHook.java
  - API 102 的 XposedModule 入口。
  - 在 system_server 中 Hook GroupHelper 的通知发布、移除和延迟分组路径。
  - 在 SystemUI 中 Hook 现代 NotificationIconsViewData 构造/数据路径，优先处理本模块来源 summary。
  - 维护来源分组状态、summary 生命周期、app-group 兼容和来源图标判断。
- app/src/main/java/com/enyao/mipushseparate/MainActivity.java
  - 本地测试通知发送器。
  - 提供同时发送、2.5 秒间隔分时发送、清除测试通知和 Launcher 图标隐藏设置。
- app/src/main/resources/META-INF/xposed/
  - API 102 入口、模块属性和推荐作用域。
- app/src/main/res/drawable/ic_test_alpha.xml、ic_test_beta.xml
  - 内置测试来源使用的不同图标。
- app/build.gradle
  - compileSdk 36、targetSdk 35、version 2.0.3-api102、LibXposed API 102 compileOnly 依赖和 debug-keystore release 配置。

## 已验证的行为

- 同一来源的 MiPush 通知进入同一个可折叠分组。
- 不同来源的 MiPush 通知拥有不同的 source group 和独立 summary。
- summary 使用该来源第一条通知的 smallIcon。
- 同时到达和分时到达测试均应保持 summary、子通知和来源图标。
- 后续 child 不重复调用 summary 更新，避免部分 Android 16/SystemUI 时序下的
  Ranking map does not contain key 崩溃。
- 通知全部移除后，来源 summary 会被清理。
- Android 16 app-group 分支跳过 child 的 forced addAutoGroup()，保留发送方原始 group，
  只补齐 summary 并继续原生 GroupHelper 流程。
- 该分支不由本模块主动清除 FLAG_SILENT，不新增 source override group。
- 未发现本模块引起的 FATAL EXCEPTION、SystemUI hook 安装失败或 system_server hook 安装失败。

## 来源识别不变量

真实 MiPush 通知必须同时满足“能确认代理身份”和“能确认目标来源”：

- 代理身份：StatusBarNotification.getPackageName() 或 getOpPkg() 为 com.xiaomi.xmsf；
- 来源字段优先级：target_package → miui.targetPkg → xmsf_target_package；
- 如果 delegated notification 的 packageName 已经是目标包名且 opPkg 是 XMSF，可以使用该 packageName；
- 没有真实目标的 XMSF 自身通知必须放行；
- 模块自己的测试通知必须通过 mipushseparate.test_notification 标记进入测试分支，不能因为发布者是模块自身就当作真实 MiPush。

不要用图标、标题、通知正文或单一 groupKey 反推来源包名。

## 分组状态与 callback

普通未分组通知使用 mipushseparate:<sourcePackage>。内部状态键至少包含：

~~~text
userId | publisherPackage | sourcePackage
~~~

首次来源通知到达时：

1. 创建或取得来源状态；
2. 从 child 构造 summary 属性；
3. 通过 GroupHelper callback 请求自动 summary；
4. 把该来源已知通知加入 source group；
5. 让原生流程继续处理未被模块接管的部分。

来源通知全部移除后清理 summary 状态。onNotificationPostedWithDelay 不能让不同来源
重新回到公共 XMSF 延迟分组。不要只改 Notification.mGroupKey，因为这不会建立真正的
summary/child topology。

## Android 16 app-group 规则

当 StatusBarNotification.isAppGroup() 为真且原始 Notification.group 非空时：

- 跳过 MiPushSeparate 对 child 的 forced addAutoGroup()；
- 使用 child 的完整有效 StatusBarNotification.getGroupKey() 创建或补齐 summary；
- 保留原始 Notification.group 和原生 GroupHelper 流程；
- 不新增 mipushseparate:<source> override；
- 不主动清除 FLAG_SILENT；
- 只在能够确认 summary、child、来源和 group 全部匹配时，过滤本模块的 verified sparse-summary 条目；否则放行原生结果。

不能把所有带 groupKey 的通知都当成 app group，因为 override group 也可能存在。
不能只把 Notification.group 短字符串传给 summary callback，否则 summary 和 child 的有效
group key 可能不一致。

## SystemUI 图标规则

- 当前 SystemUI 图标路径基于现代 NotificationIconsViewData 数据流，具体构造器签名和
  字段必须按目标 ROM 重新核对。
- 本模块来源 summary 应优先于普通通知；无法确认来源身份时保持原始列表。
- 来源图标优先来自第一条通知的 smallIcon；真实 MiPush 如果发送同一 XMSF 图标，
  不要承诺能生成不同来源图标。
- 后续通知不应重复发布 summary，除非目标 ROM 已证明不会触发 ranking map 时序竞态。
- smallIcon 只负责展示，不能替代 extras 和 publisher 身份识别。

## 兼容性审核

在任何 ROM 或 Android 版本上复用前，先检查：

1. Android/API Level、ROM 分支和 AOSP 通知架构；
2. GroupHelper 完整类名、方法重载、callback 字段和 NotificationRecord 访问方式；
3. 实际 MiPush 通知的 package、opPkg、tag、id 和目标包名 extras；
4. SystemUI 图标数据类和去重/排序位置；
5. LSPosed 对 framework、SystemUI 和 android 特殊分发的实际作用域；
6. LibXposed API 102 支持情况。

Lunaris/Android 16 是当前参考基线，不代表跨 ROM ABI。验证失败时先读取目标 ROM 源码
或反编译结果，不要凭参数索引猜测修复。

## 验证流程

静态检查：

~~~bash
git diff --check
~~~

构建检查：

~~~bash
gradle --no-daemon :app:assembleDebug
gradle --no-daemon :app:assembleRelease
~~~

设备验证：

1. 安装 APK，启用模块并选择 System Framework/System UI，必要时选择 Android System；
2. 重启设备并授予通知权限；
3. 运行同时发送测试和 2.5 秒分时测试；
4. 检查两个 source summary、六条 child、不同 groupKey 和不同 smallIcon；
5. 搜索 FATAL EXCEPTION、Ranking map does not contain key、hook 安装失败；
6. 用 dumpsys notification --noredact 区分通知真正被替换和仅 summary/icon 渲染异常。

设备操作只有在任务明确需要时执行。日志必须脱敏，不保存账号、凭据、通知正文、真实
序列号或完整 dumpsys。

## 修改和提交

- 修改源码或文档前先检查 git status --short --branch 和现有 diff，保留用户已有 staged/unstaged 改动。
- 使用 apply_patch 修改文件；不要用 reset、checkout 或清理整个工作区覆盖用户内容。
- 一个 commit 只完成一个可回退逻辑阶段，提交信息使用简洁英文。
- 提交前检查变更路径，禁止将 APK、build 目录、日志、keystore、个人路径或敏感数据加入 Git。
- 如果远程仓库、分支或模块归属不明确，只做本地修改/验证，先向用户确认后再 push。
