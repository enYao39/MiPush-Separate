package com.enyao.mipushseparate;

import android.app.Application;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

public final class ModuleApplication extends Application
        implements XposedServiceHelper.OnServiceListener {
    static final String LOG_PREFS = "logging";
    static final String DEBUG_LOGGING = "debug_logging";
    private final Handler main = new Handler(Looper.getMainLooper());
    private XposedService service;

    @Override
    public void onCreate() {
        super.onCreate();
        XposedServiceHelper.registerListener(this);
    }

    boolean isDebugLoggingEnabled() {
        return settings().getBoolean(DEBUG_LOGGING, false);
    }

    void setDebugLoggingEnabled(boolean enabled) {
        settings().edit().putBoolean(DEBUG_LOGGING, enabled).apply();
        syncLogging();
    }

    @Override
    public void onServiceBind(XposedService bound) {
        main.post(() -> {
            service = bound;
            syncLogging();
        });
    }

    @Override
    public void onServiceDied(XposedService dead) {
        main.post(() -> {
            if (service == dead) {
                service = null;
            }
        });
    }

    private SharedPreferences settings() {
        return getSharedPreferences(LOG_PREFS, MODE_PRIVATE);
    }

    private void syncLogging() {
        if (service == null) {
            return;
        }
        try {
            if (!service.getRemotePreferences(LOG_PREFS).edit()
                    .putBoolean(DEBUG_LOGGING, isDebugLoggingEnabled()).commit()) {
                Log.w("MiPushSeparate", "Could not sync logging preference");
            }
        } catch (RuntimeException error) {
            Log.w("MiPushSeparate", "Could not sync logging preference", error);
        }
    }
}
