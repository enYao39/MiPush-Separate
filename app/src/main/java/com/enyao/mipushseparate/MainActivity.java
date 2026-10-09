package com.enyao.mipushseparate;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Small in-module test sender. It uses the same target-package extras that the hook reads, so
 * testing does not require a live MiPush server or any change to MiPushFramework.
 */
public final class MainActivity extends Activity {
    private static final int REQUEST_POST_NOTIFICATIONS = 1001;
    private static final String CHANNEL_ID = "mipush-separate-test";
    private static final String LAUNCHER_ALIAS =
            "com.enyao.mipushseparate.LauncherAlias";
    private static final String PREFS_NAME = "mipush_separate_config";
    private static final String PREF_HIDE_LAUNCHER_ICON = "hide_launcher_icon";
    private static final String EXTRA_TARGET_PACKAGE = "target_package";
    private static final String EXTRA_MIUI_TARGET_PACKAGE = "miui.targetPkg";
    private static final String EXTRA_MODULE_TEST_NOTIFICATION =
            "mipushseparate.test_notification";
    private static final String[] TEST_SOURCES = {
            "com.example.mipush.source.alpha",
            "com.example.mipush.source.beta"
    };
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        createChannel();
        applyLauncherIconVisibility(getModulePreferences().getBoolean(
                PREF_HIDE_LAUNCHER_ICON, false));
        setContentView(createContentView());
    }

    private View createContentView() {
        int padding = dp(20);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(padding, padding, padding, padding);

        TextView title = new TextView(this);
        title.setText("MiPush Separate");
        title.setTextSize(22);
        content.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView description = new TextView(this);
        description.setText("API 102 模块测试\n\n"
                + "点击发送后会生成两组模拟 MiPush 通知：\n"
                + "• source.alpha：3 条，应保持同一分组\n"
                + "• source.beta：3 条，应保持另一分组\n\n"
                + "两组测试通知使用不同的 smallIcon，便于同时检查通知栏收起状态的两个 summary 图标。\n\n"
                + "测试通知使用与最终 MiPush 路径相同的 target_package 元数据和 GroupHelper 分组回调，"
                + "但发布者仍是本模块自身，仅用于本地验证，不会修改 MiPushFramework。请先在 LSPosed "
                + "启用本模块并勾选 System Framework 和 System UI，然后重启设备。首次使用需要允许通知权限。");
        description.setTextSize(16);
        content.addView(description, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button send = new Button(this);
        send.setText("发送 2 个来源各 3 条测试通知");
        send.setOnClickListener(v -> sendTestNotifications());
        content.addView(send, buttonLayoutParams());

        Button staggered = new Button(this);
        staggered.setText("分时发送测试（间隔 2.5 秒）");
        staggered.setOnClickListener(v -> sendStaggeredTestNotifications());
        content.addView(staggered, buttonLayoutParams());

        Button clear = new Button(this);
        clear.setText("清除测试通知");
        clear.setOnClickListener(v -> {
            mainHandler.removeCallbacksAndMessages(null);
            getNotificationManager().cancelAll();
        });
        content.addView(clear, buttonLayoutParams());

        addLauncherIconSetting(content);

        ScrollView scrollView = new ScrollView(this);
        scrollView.addView(content);
        return scrollView;
    }

    private LinearLayout.LayoutParams buttonLayoutParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(12);
        return params;
    }

    private void sendTestNotifications() {
        if (!canPostNotifications()) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_POST_NOTIFICATIONS);
            return;
        }

        NotificationManager manager = getNotificationManager();
        manager.cancelAll();
        postSourceNotifications(manager, TEST_SOURCES[0]);
        postSourceNotifications(manager, TEST_SOURCES[1]);
    }

    private void sendStaggeredTestNotifications() {
        if (!canPostNotifications()) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_POST_NOTIFICATIONS);
            return;
        }

        NotificationManager manager = getNotificationManager();
        manager.cancelAll();
        mainHandler.removeCallbacksAndMessages(null);
        String[] sources = {
                TEST_SOURCES[0], TEST_SOURCES[1], TEST_SOURCES[0],
                TEST_SOURCES[1], TEST_SOURCES[0], TEST_SOURCES[1]
        };
        int[] indexes = {0, 0, 1, 1, 2, 2};
        for (int i = 0; i < sources.length; i++) {
            final String source = sources[i];
            final int index = indexes[i];
            mainHandler.postDelayed(
                    () -> postSourceNotification(manager, source, index),
                    i * 2500L);
        }
    }

    private boolean canPostNotifications() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void postSourceNotifications(NotificationManager manager, String sourcePackage) {
        for (int index = 0; index < 3; index++) {
            postSourceNotification(manager, sourcePackage, index);
        }
    }

    private void postSourceNotification(
            NotificationManager manager, String sourcePackage, int index) {
        int smallIcon = sourcePackage.endsWith("alpha")
                ? R.drawable.ic_test_alpha
                : R.drawable.ic_test_beta;
        String title = sourcePackage.substring(sourcePackage.lastIndexOf('.') + 1)
                + " 测试消息 " + (index + 1);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setSmallIcon(smallIcon)
                .setContentTitle(title)
                .setContentText("目标来源：" + sourcePackage)
                .setStyle(new Notification.BigTextStyle().bigText(
                        "这是 MiPush Separate 的本地测试通知。"))
                .setAutoCancel(false)
                .setExtras(createTestExtras(sourcePackage));
        manager.notify(notificationIdForSource(sourcePackage, index), builder.build());
    }

    private Bundle createTestExtras(String sourcePackage) {
        Bundle extras = new Bundle();
        extras.putString(EXTRA_TARGET_PACKAGE, sourcePackage);
        extras.putString(EXTRA_MIUI_TARGET_PACKAGE, sourcePackage);
        extras.putBoolean(EXTRA_MODULE_TEST_NOTIFICATION, true);
        return extras;
    }

    /**
     * Mirrors MiPushFramework's target-scoped notification-id shape so repeated test runs
     * update only the selected source's record instead of sharing a fixed module-wide id.
     */
    private int notificationIdForSource(String sourcePackage, int index) {
        int sourcePart = (sourcePackage.hashCode() & 0x3fffffff) / 10;
        return sourcePart * 10 + index + 1;
    }

    private void addLauncherIconSetting(LinearLayout content) {
        TextView heading = new TextView(this);
        heading.setText("应用显示选项");
        heading.setTextSize(17);
        content.addView(heading, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView hint = new TextView(this);
        hint.setText("隐藏后不会影响 LSPosed Hook 或通知功能；如需再次打开本页面，"
                + "可使用 adb 直接启动 MainActivity，再关闭此开关。");
        hint.setTextSize(14);
        content.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        boolean hidden = getModulePreferences().getBoolean(PREF_HIDE_LAUNCHER_ICON, false);
        Switch hideSwitch = new Switch(this);
        hideSwitch.setText("在 Launcher 中隐藏应用图标");
        hideSwitch.setChecked(hidden);
        content.addView(hideSwitch, buttonLayoutParams());

        TextView status = new TextView(this);
        status.setText(hidden ? "当前：已隐藏" : "当前：显示");
        status.setTextSize(14);
        content.addView(status, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        hideSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            try {
                applyLauncherIconVisibility(isChecked);
                getModulePreferences().edit()
                        .putBoolean(PREF_HIDE_LAUNCHER_ICON, isChecked)
                        .apply();
                status.setText(isChecked
                        ? "已隐藏 Launcher 图标；模块功能仍在运行。"
                        : "已显示 Launcher 图标。");
            } catch (Throwable throwable) {
                hideSwitch.setChecked(!isChecked);
                status.setText("修改 Launcher 图标失败：" + throwable.getClass().getSimpleName());
            }
        });
    }

    private void applyLauncherIconVisibility(boolean hidden) {
        ComponentName launcher = new ComponentName(this, LAUNCHER_ALIAS);
        getPackageManager().setComponentEnabledSetting(
                launcher,
                hidden
                        ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                        : PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP);
    }

    private SharedPreferences getModulePreferences() {
        Context storageContext = Build.VERSION.SDK_INT >= 24
                ? createDeviceProtectedStorageContext()
                : this;
        return storageContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "MiPush Separate 测试", NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription("仅用于验证不同 MiPush 来源应用的通知分组");
        getNotificationManager().createNotificationChannel(channel);
    }

    private NotificationManager getNotificationManager() {
        return (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
