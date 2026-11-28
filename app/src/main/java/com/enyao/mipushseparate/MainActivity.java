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
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.transition.AutoTransition;
import android.transition.TransitionManager;
import android.transition.TransitionSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.ImageView;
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

    private Bundle expandedCategories = new Bundle();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null && savedInstanceState.containsKey("categories")) {
            expandedCategories = savedInstanceState.getBundle("categories");
        }
        createChannel();
        applyLauncherIconVisibility(getModulePreferences().getBoolean(
                PREF_HIDE_LAUNCHER_ICON, false));
        setContentView(createContentView());
    }

    private View createContentView() {
        LinearLayout content = column();
        content.setPadding(dp(16), dp(12), dp(16), dp(32));

        LinearLayout hero = new LinearLayout(this);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPadding(dp(20), dp(20), dp(20), dp(20));
        hero.setBackground(shape(R.color.hero, 28));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_module);
        hero.addView(icon, new LinearLayout.LayoutParams(dp(68), dp(68)));
        LinearLayout intro = column();
        LinearLayout.LayoutParams introParams = new LinearLayout.LayoutParams(0, -2, 1);
        introParams.setMarginStart(dp(16));
        hero.addView(intro, introParams);
        TextView name = label(getString(R.string.app_name), 24, R.color.hero_text);
        name.setTypeface(null, Typeface.BOLD);
        intro.addView(name);
        intro.addView(label(getString(R.string.hero_summary), 14, R.color.hero_text),
                withTopMargin(4));
        content.addView(hero);

        LinearLayout tests = category(content, "tests", R.string.tests_title, R.string.tests_summary);
        tests.addView(label(getString(R.string.tests_help), 14, R.color.secondary_text));
        addAction(tests, R.string.send_now, this::sendTestNotifications);
        addAction(tests, R.string.send_staggered, this::sendStaggeredTestNotifications);
        addAction(tests, R.string.clear_tests, this::clearTestNotifications);

        addLauncherIconSetting(category(content, "launcher",
                R.string.launcher_title, R.string.launcher_summary));

        LinearLayout diagnostics = category(content, "diagnostics",
                R.string.diagnostics_title, R.string.diagnostics_summary);
        ModuleApplication application = (ModuleApplication) getApplication();
        Switch debug = new Switch(this);
        debug.setMinHeight(dp(48));
        debug.setText(R.string.debug_logging);
        debug.setChecked(application.isDebugLoggingEnabled());
        debug.setOnCheckedChangeListener((view, checked) ->
                application.setDebugLoggingEnabled(checked));
        diagnostics.addView(debug);

        LinearLayout about = column();
        about.setBackground(shape(R.color.card, 28));
        about.setPadding(dp(20), dp(18), dp(20), dp(10));
        about.addView(label(getString(R.string.about_title), 16, R.color.main_text));
        try {
            String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            about.addView(label(getString(R.string.version_value, version), 14,
                    R.color.secondary_text), withTopMargin(10));
        } catch (PackageManager.NameNotFoundException ignored) {
            // Leave the version row absent if package metadata is unavailable.
        }
        content.addView(about, withTopMargin(14));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(getColor(R.color.page));
        scroll.setFillViewport(true);
        scroll.addView(content);
        return scroll;
    }

    private LinearLayout category(LinearLayout content, String key, int title, int summary) {
        LinearLayout card = column();
        card.setBackground(shape(R.color.card, 28));
        card.setClipToOutline(true);
        content.addView(card, withTopMargin(14));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(18), dp(20), dp(18));
        TypedValue selectable = new TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, selectable, true)) {
            header.setBackgroundResource(selectable.resourceId);
        }
        card.addView(header);
        LinearLayout labels = column();
        header.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        TextView heading = label(getString(title), 16, R.color.main_text);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        labels.addView(heading);
        labels.addView(label(getString(summary), 14, R.color.secondary_text), withTopMargin(4));
        ImageView arrow = new ImageView(this);
        arrow.setImageResource(R.drawable.ic_expand);
        arrow.setColorFilter(getColor(R.color.secondary_text));
        LinearLayout.LayoutParams arrowParams = new LinearLayout.LayoutParams(dp(24), dp(24));
        arrowParams.setMarginStart(dp(12));
        header.addView(arrow, arrowParams);

        LinearLayout body = column();
        View divider = new View(this);
        divider.setBackgroundColor(getColor(R.color.divider));
        body.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
        body.setPadding(dp(20), 0, dp(20), dp(16));
        LinearLayout settings = column();
        body.addView(settings, withTopMargin(12));
        card.addView(body);
        boolean expanded = expandedCategories.getBoolean(key);
        body.setVisibility(expanded ? View.VISIBLE : View.GONE);
        arrow.setRotation(expanded ? 180 : 0);
        header.setContentDescription(getString(expanded ? R.string.collapse : R.string.expand,
                getString(title), getString(summary)));
        header.setOnClickListener(view -> {
            boolean open = !expandedCategories.getBoolean(key);
            expandedCategories.putBoolean(key, open);
            AutoTransition transition = new AutoTransition();
            transition.setOrdering(TransitionSet.ORDERING_TOGETHER);
            transition.setDuration(open ? 240 : 200);
            TransitionManager.beginDelayedTransition(content, transition);
            body.setVisibility(open ? View.VISIBLE : View.GONE);
            arrow.animate().rotation(open ? 180 : 0).setDuration(220).start();
            header.setContentDescription(getString(open ? R.string.collapse : R.string.expand,
                    getString(title), getString(summary)));
        });
        return settings;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(getColor(color));
        background.setCornerRadius(dp(radius));
        return background;
    }

    private TextView label(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(getColor(color));
        return view;
    }

    private LinearLayout.LayoutParams withTopMargin(int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        return params;
    }

    private void addAction(LinearLayout content, int title, Runnable action) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setOnClickListener(view -> action.run());
        content.addView(button, withTopMargin(8));
    }

    private void clearTestNotifications() {
        mainHandler.removeCallbacksAndMessages(null);
        NotificationManager manager = getNotificationManager();
        for (String source : TEST_SOURCES) {
            for (int index = 0; index < 3; index++) {
                manager.cancel(notificationIdForSource(source, index));
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBundle("categories", expandedCategories);
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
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

        clearTestNotifications();
        NotificationManager manager = getNotificationManager();
        postSourceNotifications(manager, TEST_SOURCES[0]);
        postSourceNotifications(manager, TEST_SOURCES[1]);
    }

    private void sendStaggeredTestNotifications() {
        if (!canPostNotifications()) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_POST_NOTIFICATIONS);
            return;
        }

        clearTestNotifications();
        NotificationManager manager = getNotificationManager();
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
        boolean hidden = getModulePreferences().getBoolean(PREF_HIDE_LAUNCHER_ICON, false);
        Switch hideSwitch = new Switch(this);
        hideSwitch.setText(R.string.hide_launcher);
        hideSwitch.setChecked(hidden);
        content.addView(hideSwitch, buttonLayoutParams());

        TextView status = label("", 14, R.color.secondary_text);
        content.addView(status, withTopMargin(4));
        boolean[] restoring = {false};
        hideSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (restoring[0]) {
                return;
            }
            try {
                applyLauncherIconVisibility(isChecked);
                getModulePreferences().edit()
                        .putBoolean(PREF_HIDE_LAUNCHER_ICON, isChecked)
                        .apply();
                status.setText("");
            } catch (RuntimeException error) {
                restoring[0] = true;
                hideSwitch.setChecked(!isChecked);
                restoring[0] = false;
                status.setText(R.string.launcher_error);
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
