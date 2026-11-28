package com.enyao.mipushseparate;

import android.app.Notification;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.Log;

import java.util.ArrayList;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Executable;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam;

/**
 * API 102 LibXposed entry point.
 *
 * <p>Android 16 performs automatic notification grouping in system_server. MiPushFramework can
 * publish on behalf of XMSF while preserving the real client package in notification extras. We
 * convert that identity into one automatic group per target package inside GroupHelper. This keeps
 * same-target MiPush notifications together and prevents different targets from sharing XMSF's
 * package-level automatic group. Notifications that already have an application-provided group
 * are left on the normal AOSP path so Android 16 does not forced-auto-group them a second time.</p>
 */
public final class MainHook extends XposedModule {
    private static final String TAG = "MiPushSeparate";
    private static final String MODULE_PACKAGE = "com.enyao.mipushseparate";
    private static final String XMSF_PACKAGE = "com.xiaomi.xmsf";
    private static final String EXTRA_TARGET_PACKAGE = "target_package";
    private static final String EXTRA_MIUI_TARGET_PACKAGE = "miui.targetPkg";
    private static final String EXTRA_XMSF_TARGET_PACKAGE = "xmsf_target_package";
    private static final String EXTRA_MODULE_TEST_NOTIFICATION =
            "mipushseparate.test_notification";
    private static final String SOURCE_GROUP_PREFIX = "mipushseparate:";
    private static final int APP_GROUP_SUMMARY_ID_PREFIX = 0x5a000000;

    private boolean serverHooksInstalled;
    private SharedPreferences loggingPreferences;
    private volatile boolean debugLogging;
    private final SharedPreferences.OnSharedPreferenceChangeListener loggingListener =
            (preferences, key) -> debugLogging =
                    preferences.getBoolean(ModuleApplication.DEBUG_LOGGING, false);
    private boolean systemUiHooksInstalled;
    private final Map<String, SourceGroupState> sourceGroups = new HashMap<>();
    private final Map<String, Icon> sourceAppIcons = new HashMap<>();
    private final Set<String> sourceAppIconMisses = new HashSet<>();
    private final Map<String, String> sourceIconOwners = new HashMap<>();
    private static final Map<Class<?>, Field[]> iconInfoFields = new HashMap<>();
    private final ThreadLocal<ArrayDeque<AppSummaryCandidate>> appSummaryCandidates =
            ThreadLocal.withInitial(ArrayDeque::new);

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        try {
            loggingPreferences = getRemotePreferences(ModuleApplication.LOG_PREFS);
            loggingPreferences.registerOnSharedPreferenceChangeListener(loggingListener);
            debugLogging = loggingPreferences.getBoolean(ModuleApplication.DEBUG_LOGGING, false);
        } catch (RuntimeException error) {
            log(Log.WARN, "Logging preferences unavailable", error);
        }
        log(Log.INFO, "loaded API=" + getApiVersion() + " process=" + param.getProcessName()
                + " systemServer=" + param.isSystemServer());
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        installServerHooks(param.getClassLoader());
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        // On Lunaris/AOSP the SystemUI process is named system:ui, but LibXposed
        // dispatches its framework package as "android". Keep the actual package
        // name too for builds that dispatch SystemUI normally.
        String packageName = param.getPackageName();
        if ("com.android.systemui".equals(packageName) || "android".equals(packageName)) {
            log(Log.INFO, "SystemUI candidate package loaded package=" + packageName);
            installSystemUiHooks(param.getDefaultClassLoader());
        }
    }

    private synchronized void installSystemUiHooks(ClassLoader classLoader) {
        if (systemUiHooksInstalled) {
            return;
        }

        try {
            Class<?> iconData = findClassIfExists(
                    "com.android.systemui.statusbar.notification.icon.ui.viewmodel"
                            + ".NotificationIconsViewData",
                    classLoader);
            if (iconData == null) {
                log(Log.WARN, "NotificationIconsViewData not found; no SystemUI icon hook");
                return;
            }

            systemUiHooksInstalled = true;

            for (Constructor<?> constructor : iconData.getDeclaredConstructors()) {
                try {
                    deoptimize(constructor);
                    hook(constructor)
                            .setPriority(XposedInterface.PRIORITY_DEFAULT)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                List<Object> args = chain.getArgs();
                                Object[] replacementArgs = null;
                                if (!args.isEmpty() && args.get(0) instanceof List<?>) {
                                    List<?> original = (List<?>) args.get(0);
                                    List<?> prioritized = prioritizeMiPushIcons(original);
                                    if (prioritized != original) {
                                        replacementArgs = args.toArray();
                                        replacementArgs[0] = prioritized;
                                    }
                                }

                                return replacementArgs == null
                                        ? chain.proceed()
                                        : chain.proceed(replacementArgs);
                            });
                    log(Log.DEBUG, "hooked SystemUI NotificationIconsViewData#" + constructor);
                } catch (Throwable throwable) {
                    log(Log.WARN, "failed to hook SystemUI icon data constructor", throwable);
                }
            }

            installSourceIconHook(classLoader);
            log(Log.INFO, "installed SystemUI icon priority/source-icon hooks");
        } catch (Throwable throwable) {
            log(Log.ERROR, "SystemUI hook installation failed", throwable);
        }
    }

    /**
     * Android 16's StatusBarNotificationIconsInteractor removes duplicate status-bar icons by
     * comparing Icon.toString(). XMSF uses the same package/icon for delegated MiPush records, so
     * different target apps otherwise collapse to one entry before NotificationIconsViewData is
     * constructed. Give each source group the installed target app's launcher icon at this later
     * SystemUI model boundary. This makes the normal status bar see distinct Icon identities while
     * leaving all non-MiPush notifications untouched.
     */
    private void installSourceIconHook(ClassLoader classLoader) {
        Class<?> iconModel = findClassIfExists(
                "com.android.systemui.statusbar.notification.icon.domain.interactor"
                        + ".ActiveNotificationIconModel",
                classLoader);
        if (iconModel == null) {
            log(Log.WARN, "ActiveNotificationIconModel not found; no source icon hook");
            return;
        }

        for (Constructor<?> constructor : iconModel.getDeclaredConstructors()) {
            Class<?>[] parameterTypes = constructor.getParameterTypes();
            if (parameterTypes.length != 6
                    || parameterTypes[0] != String.class
                    || parameterTypes[1] != String.class
                    || parameterTypes[2] != Icon.class
                    || parameterTypes[3] != Icon.class
                    || parameterTypes[4] != Icon.class
                    || parameterTypes[5] != boolean.class) {
                continue;
            }
            try {
                deoptimize(constructor);
                hook(constructor)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            List<Object> args = chain.getArgs();
                            if (args.size() >= 6 && args.get(1) instanceof String) {
                                // The constructor's Java arguments are key, groupKey,
                                // shelfIcon, statusBarIcon, aodIcon, isAmbient. The
                                // groupKey is therefore argument 1, not argument 0.
                                String groupKey = (String) args.get(1);
                                String notificationKey = args.get(0) instanceof String
                                        ? (String) args.get(0) : null;
                                String sourcePackage = sourcePackageForIcon(
                                        groupKey, notificationKey);
                                if (sourcePackage != null) {
                                    Icon original = (Icon) args.get(3);
                                    Icon replacement = chooseSourceIcon(sourcePackage, original);
                                    if (replacement != null && replacement != original) {
                                        Object[] replacementArgs = args.toArray();
                                        // ActiveNotificationIconModel order is:
                                        // key, groupKey, shelfIcon, statusBarIcon, aodIcon,
                                        // isAmbient. Use the same target icon for all surfaces.
                                        replacementArgs[2] = replacement;
                                        replacementArgs[3] = replacement;
                                        replacementArgs[4] = replacement;
                                        log(Log.DEBUG, "assigned source icon source="
                                                + sourcePackage + " group=" + groupKey);
                                        return chain.proceed(replacementArgs);
                                    }
                                }
                            }
                            return chain.proceed();
                        });
                log(Log.DEBUG, "hooked SystemUI ActiveNotificationIconModel#" + constructor);
            } catch (Throwable throwable) {
                log(Log.WARN, "failed to hook SystemUI source icon constructor", throwable);
            }
        }
    }

    /**
     * Preserve the push's own smallIcon whenever it is source-specific. The upstream status-bar
     * interactor deduplicates icons by Icon.toString(), so only a genuinely shared icon needs a
     * fallback identity. A target launcher resource is used for that collision only; it is not the
     * normal icon path.
     */
    private synchronized Icon chooseSourceIcon(String sourcePackage, Icon original) {
        if (original == null || TextUtils.isEmpty(sourcePackage)) {
            return original;
        }

        String signature = original.toString();
        String owner = sourceIconOwners.get(signature);
        if (owner == null || owner.equals(sourcePackage)) {
            sourceIconOwners.put(signature, sourcePackage);
            if (owner == null) {
                log(Log.DEBUG, "kept MiPush push smallIcon source=" + sourcePackage
                        + " icon=" + signature);
            }
            return original;
        }

        // Two target apps have supplied the same Icon identity (usually XMSF's generic resource).
        // Keep the original for the first source and disambiguate only the later source so the
        // status-bar flow can retain both entries. The visual fallback is target-specific.
        Icon fallback = getSourceAppIcon(sourcePackage, original);
        if (fallback != original) {
            log(Log.INFO, "disambiguated shared MiPush push smallIcon firstSource=" + owner
                    + " secondSource=" + sourcePackage);
        }
        return fallback;
    }

    private synchronized Icon getSourceAppIcon(String sourcePackage, Icon fallback) {
        if (TextUtils.isEmpty(sourcePackage)) {
            return fallback;
        }
        Icon cached = sourceAppIcons.get(sourcePackage);
        if (cached != null) {
            return cached;
        }
        if (sourceAppIconMisses.contains(sourcePackage)) {
            return fallback;
        }

        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method currentApplication = activityThread.getDeclaredMethod("currentApplication");
            currentApplication.setAccessible(true);
            Object application = currentApplication.invoke(null);
            if (!(application instanceof Context)) {
                throw new IllegalStateException("SystemUI application is unavailable");
            }
            PackageManager packageManager = ((Context) application).getPackageManager();
            ApplicationInfo applicationInfo = packageManager.getApplicationInfo(sourcePackage, 0);
            if (applicationInfo.icon == 0) {
                throw new IllegalStateException("target application has no icon");
            }
            Icon sourceIcon = Icon.createWithResource(sourcePackage, applicationInfo.icon);
            sourceAppIcons.put(sourcePackage, sourceIcon);
            log(Log.INFO, "resolved source launcher icon source=" + sourcePackage
                    + " resId=0x" + Integer.toHexString(applicationInfo.icon));
            return sourceIcon;
        } catch (Throwable throwable) {
            sourceAppIconMisses.add(sourcePackage);
            log(Log.DEBUG, "source launcher icon unavailable source=" + sourcePackage,
                    throwable);
            return fallback;
        }
    }

    private static List<?> prioritizeMiPushIcons(List<?> original) {
        List<Object> prioritized = null;
        List<Object> deferred = null;
        int firstOrdinary = -1;
        int index = 0;
        for (Object item : original) {
            if (isMiPushIconInfo(item)) {
                // Allocate only when a priority icon must move ahead of another icon.
                if (prioritized == null && firstOrdinary >= 0) {
                    prioritized = new ArrayList<>(original.size());
                    prioritized.addAll(original.subList(0, firstOrdinary));
                    deferred = new ArrayList<>(original.subList(firstOrdinary, index));
                }
                if (prioritized != null) {
                    prioritized.add(item);
                }
            } else if (prioritized != null) {
                deferred.add(item);
            } else if (firstOrdinary < 0) {
                firstOrdinary = index;
            }
            index++;
        }
        if (prioritized == null) {
            return original;
        }
        prioritized.addAll(deferred);
        return prioritized;
    }

    private static boolean isMiPushIconInfo(Object iconInfo) {
        if (iconInfo == null) {
            return false;
        }
        try {
            Field[] fields = getIconInfoFields(iconInfo.getClass());
            Object groupKey = fields[0] == null ? null : fields[0].get(iconInfo);
            if (groupKey instanceof String
                    && ((String) groupKey).startsWith(SOURCE_GROUP_PREFIX)) {
                return true;
            }
            Object notificationKey = fields[1] == null ? null : fields[1].get(iconInfo);
            return notificationKey instanceof String
                    && isAppGroupSummaryKey((String) notificationKey);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static synchronized Field[] getIconInfoFields(Class<?> type) {
        Field[] fields = iconInfoFields.get(type);
        if (fields == null) {
            Field key = optionalIconInfoField(type, "notifKey");
            if (key == null) {
                key = optionalIconInfoField(type, "key");
            }
            if (key == null) {
                key = optionalIconInfoField(type, "notificationKey");
            }
            fields = new Field[]{optionalIconInfoField(type, "groupKey"), key};
            iconInfoFields.put(type, fields);
        }
        return fields;
    }

    private static Field optionalIconInfoField(Class<?> type, String name) {
        try {
            return findField(type, name);
        } catch (NoSuchFieldException ignored) {
            return null;
        }
    }

    private static String sourcePackageForIcon(String groupKey, String notificationKey) {
        if (TextUtils.isEmpty(groupKey)) {
            return null;
        }
        if (groupKey.startsWith(SOURCE_GROUP_PREFIX)) {
            return groupKey.substring(SOURCE_GROUP_PREFIX.length());
        }
        // App-group summaries use the original group key but carry our private summary-id
        // marker in their StatusBarNotification key. For the common MiPush convention where
        // the app group is the target package, PackageManager validation happens in
        // getSourceAppIcon(); arbitrary app groups are left visually untouched if validation
        // fails.
        if (!isAppGroupSummaryKey(notificationKey)) {
            return null;
        }
        int groupMarker = groupKey.lastIndexOf("|g:");
        return groupMarker >= 0 && groupMarker + 3 < groupKey.length()
                ? groupKey.substring(groupMarker + 3)
                : groupKey;
    }

    private static boolean isAppGroupSummaryKey(String notificationKey) {
        if (TextUtils.isEmpty(notificationKey)) {
            return false;
        }
        // StatusBarNotification key starts with user|package|id|tag|uid.
        int userEnd = notificationKey.indexOf('|');
        int packageEnd = userEnd < 0 ? -1 : notificationKey.indexOf('|', userEnd + 1);
        int idEnd = packageEnd < 0 ? -1 : notificationKey.indexOf('|', packageEnd + 1);
        if (idEnd < 0) {
            return false;
        }
        try {
            return isAppGroupSummaryId(Integer.parseInt(
                    notificationKey.substring(packageEnd + 1, idEnd)));
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private synchronized void installServerHooks(ClassLoader classLoader) {
        if (serverHooksInstalled) {
            return;
        }
        serverHooksInstalled = true;

        try {
            Class<?> groupHelper = findClassIfExists(
                    "com.android.server.notification.GroupHelper", classLoader);
            if (groupHelper == null) {
                log(Log.WARN, "GroupHelper not found; no grouping hook installed");
                return;
            }

            installSparseAppGroupProtection(groupHelper);
            installAppGroupSummaryConstructorRepair(classLoader);

            hookMethodsByName(groupHelper, "onNotificationPosted", chain -> {
                Object record = findNotificationRecord(chain.getArgs());
                StatusBarNotification sbn = extractSbn(record);
                String sourcePackage = getMiPushSourcePackage(sbn);
                if (sourcePackage == null) {
                    return chain.proceed();
                }

                // Android 16's forced auto-grouping path marks an already app-grouped record
                // silent and installs an override group/ranking adjustment. Add only a summary
                // in the sender's original group; never move the child through addAutoGroup().
                // The original GroupHelper path still handles the app-grouped child.
                if (isAlreadyAppGrouped(sbn)) {
                    ensureAppGroupSummary(
                            chain.getThisObject(), record, sourcePackage);
                    return chain.proceed();
                }

                // Keep each MiPush target in its own AOSP automatic-group bucket. Calling the
                // GroupHelper callback is important: merely changing groupKey does not create a
                // summary, so SystemUI would still render separate rows.
                boolean groupedSynchronously = handleSourcePosted(
                        chain.getThisObject(), record, sourcePackage);
                Class<?> resultType = returnType(chain.getExecutable());
                if (groupedSynchronously
                        && (resultType == boolean.class || resultType == Boolean.class)) {
                    return Boolean.TRUE;
                }
                return groupedSynchronously ? defaultValue(resultType) : chain.proceed();
            });

            hookMethodsByName(groupHelper, "onNotificationRemoved", chain -> {
                Object record = findNotificationRecord(chain.getArgs());
                resetAppGroupSummaryState(record);
                String sourcePackage = getMiPushSourcePackage(extractSbn(record));
                if (sourcePackage != null) {
                    handleSourceRemoved(chain.getThisObject(), record, sourcePackage);
                }
                // GroupHelper owns framework state separate from sourceGroups, including its
                // canceled-summary cache. Always run the native removal path after updating our
                // own state, even when this child belongs to a MiPush source group.
                return chain.proceed();
            });

            // Android 16 has a delayed force-grouping pass for app-defined groups without a
            // summary. Its aggregate key is based on packageName, so skipping it avoids a later
            // shared XMSF bucket after this hook has created the source-specific summary.
            hookMethodsByName(groupHelper, "onNotificationPostedWithDelay", chain -> {
                Object record = findNotificationRecord(chain.getArgs());
                if (getMiPushSourcePackage(extractSbn(record)) == null) {
                    return chain.proceed();
                }
                StatusBarNotification sbn = extractSbn(record);
                if (isAlreadyAppGrouped(sbn)) {
                    log(Log.DEBUG, "skipped delayed force-grouping already app-grouped source="
                            + getMiPushSourcePackage(sbn));
                } else {
                    log(Log.DEBUG, "skipped delayed force-grouping keyHash="
                            + hashForLog(notificationKey(record)));
                }
                return defaultValue(returnType(chain.getExecutable()));
            });

            Class<?> nms = findClassIfExists(
                    "com.android.server.notification.NotificationManagerService", classLoader);
            if (nms != null) {
                // Let NMS apply the GroupHelper callback normally. It is responsible for
                // propagating the generated child group key to SystemUI.
                log(Log.INFO, "NotificationManagerService found; using GroupHelper callback grouping");
            }

            log(Log.INFO, "installed system_server hooks");
        } catch (Throwable throwable) {
            log(Log.ERROR, "system_server hook installation failed", throwable);
        }
    }

    /**
     * Android 16 builds a temporary sparse-group map and then moves every record in those
     * groups. A synthetic XMSF summary can be selected alongside its live app-group children,
     * after which the native path moves the children and cancels the summary. Filter only the
     * verified MiPush summary entry from a copied sparse result so the native path continues for
     * every other group.
     */
    private void installSparseAppGroupProtection(Class<?> groupHelper) {
        final String fqGroupKeyName =
                "com.android.server.notification.GroupHelper$FullyQualifiedGroupKey";
        final String sectionerName =
                "com.android.server.notification.GroupHelper$NotificationSectioner";
        List<Method> matches = new ArrayList<>();
        for (Method method : groupHelper.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (!"getSparseGroups".equals(method.getName()) || types.length != 4
                    || !fqGroupKeyName.equals(types[0].getName())
                    || types[1] != List.class || types[2] != Map.class
                    || !sectionerName.equals(types[3].getName())
                    || !"android.util.ArrayMap".equals(method.getReturnType().getName())) {
                continue;
            }
            matches.add(method);
        }

        if (matches.size() != 1) {
            log(Log.WARN, "SPARSE_PROTECTION_NOT_INSTALLED method_matches=" + matches.size()
                    + " reason=signature_not_unique");
            return;
        }
        Method method = matches.get(0);
        try {
            deoptimize(method);
            hook(method)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            return filterVerifiedSparseSummary(result, chain.getArgs());
                        } catch (Throwable error) {
                            log(Log.WARN, "SPARSE_PROTECTION_FAIL_OPEN reason=inspection_error"
                                    + " exception=" + error.getClass().getSimpleName());
                            return result;
                        }
                    });
            log(Log.INFO, "SPARSE_PROTECTION_HOOK_READY signature="
                    + method.getName() + " params=FullyQualifiedGroupKey,List,Map,NotificationSectioner"
                    + " return=ArrayMap");
        } catch (Throwable error) {
            log(Log.WARN, "SPARSE_PROTECTION_NOT_INSTALLED reason=hook_error exception="
                    + error.getClass().getSimpleName());
        }
    }

    private Object filterVerifiedSparseSummary(Object result, List<Object> args) {
        if (!(result instanceof ArrayMap<?, ?>) || args == null || args.size() != 4
                || !(args.get(1) instanceof List<?>)) {
            log(Log.WARN, "SPARSE_PROTECTION_FAIL_OPEN reason=unexpected_runtime_shape");
            return result;
        }
        ArrayMap<?, ?> sparse = (ArrayMap<?, ?>) result;
        List<?> activeRecords = (List<?>) args.get(1);
        if (sparse.isEmpty()) {
            return result;
        }

        ArrayMap<Object, Object> filtered = new ArrayMap<>(sparse.size());
        int removed = 0;
        String removedGroupHash = "none";
        int removedSummaryId = 0;
        int removedChildCount = 0;
        for (int i = 0; i < sparse.size(); i++) {
            Object groupKey = sparse.keyAt(i);
            Object candidateRecord = sparse.valueAt(i);
            SparseSummaryMatch match = verifySparseSummaryCandidate(
                    groupKey, candidateRecord, activeRecords);
            if (match == null) {
                filtered.put(groupKey, candidateRecord);
            } else {
                removed++;
                removedGroupHash = sha256Hash8(String.valueOf(groupKey));
                removedSummaryId = match.summary.getId();
                removedChildCount += match.childCount;
                log(Log.INFO, "SPARSE_APP_GROUP_EXCLUDED summary_id=" + removedSummaryId
                        + " group_hash=" + removedGroupHash
                        + " active_children=" + match.childCount
                        + " summary_icon_type=" + match.iconType
                        + " summary_icon_source=" + match.iconSource
                        + " summary_icon_res_id=" + match.iconResId
                        + " summary_icon_descriptor_hash=" + match.iconHash);
            }
        }
        if (removed == 0) {
            return result;
        }
        log(Log.INFO, "SPARSE_PROTECTION_APPLIED before_size=" + sparse.size()
                + " after_size=" + filtered.size()
                + " removed_groups=" + removed
                + " last_group_hash=" + removedGroupHash
                + " last_summary_id=" + removedSummaryId
                + " verified_children=" + removedChildCount);
        return filtered;
    }

    private SparseSummaryMatch verifySparseSummaryCandidate(
            Object key, Object summaryRecord, List<?> activeRecords) {
        if (!(key instanceof String) || summaryRecord == null) {
            return null;
        }
        StatusBarNotification summarySbn = extractSbn(summaryRecord);
        Notification summaryNotification = summarySbn == null ? null : summarySbn.getNotification();
        if (summarySbn == null || summaryNotification == null
                || !XMSF_PACKAGE.equals(summarySbn.getPackageName())
                || !isAppGroupSummaryId(summarySbn.getId())
                || !isGroupSummary(summaryNotification)
                || !key.equals(summarySbn.getGroupKey())
                || !Boolean.TRUE.equals(invokeNoArg(summarySbn, "isAppGroup"))) {
            return null;
        }
        String logicalGroup = summaryNotification.getGroup();
        String sbnGroup = getSbnGroup(summarySbn);
        if (TextUtils.isEmpty(logicalGroup) || !logicalGroup.equals(sbnGroup)
                || summarySbn.getOverrideGroupKey() != null) {
            return null;
        }

        boolean summaryActive = false;
        int activeChildren = 0;
        String matchedSourcePackage = null;
        boolean mixedSources = false;
        for (Object record : activeRecords) {
            StatusBarNotification sbn = extractSbn(record);
            if (sbn == null || !key.equals(sbn.getGroupKey())) {
                continue;
            }
            if (!XMSF_PACKAGE.equals(sbn.getPackageName())
                    || sbn.getUserId() != summarySbn.getUserId()) {
                return null;
            }
            Notification notification = sbn.getNotification();
            if (notification == null) {
                return null;
            }
            if (sbn.getId() == summarySbn.getId()
                    && isGroupSummary(notification)
                    && TextUtils.equals(notificationKey(record), notificationKey(summaryRecord))) {
                summaryActive = true;
            } else if (isGroupSummary(notification)) {
                return null;
            } else {
                if (!logicalGroup.equals(notification.getGroup())
                        || !logicalGroup.equals(getSbnGroup(sbn))
                        || !Boolean.TRUE.equals(invokeNoArg(sbn, "isAppGroup"))
                        || !String.valueOf(key).endsWith("|g:" + logicalGroup)) {
                    return null;
                }
                String sourcePackage = getMiPushSourcePackage(sbn);
                if (TextUtils.isEmpty(sourcePackage)
                        || appGroupSummaryId(sourcePackage, String.valueOf(key))
                        != summarySbn.getId()) {
                    return null;
                }
                if (matchedSourcePackage == null) {
                    matchedSourcePackage = sourcePackage;
                } else if (!matchedSourcePackage.equals(sourcePackage)) {
                    mixedSources = true;
                }
                activeChildren++;
            }
        }
        if (!summaryActive || activeChildren < 1 || mixedSources
                || matchedSourcePackage == null) {
            return null;
        }
        IconSummary icon = safeIconSummary(summaryNotification.getSmallIcon());
        return new SparseSummaryMatch(summarySbn, activeChildren, icon.type, icon.source,
                icon.resourceId, icon.hash);
    }

    private void installAppGroupSummaryConstructorRepair(ClassLoader classLoader) {
        Class<?> nms = findClassIfExists(
                "com.android.server.notification.NotificationManagerService", classLoader);
        Class<?> sbnClass = findClassIfExists(StatusBarNotification.class.getName(), classLoader);
        if (nms == null || sbnClass == null) {
            log(Log.WARN, "APP_GROUP_SUMMARY_REPAIR_NOT_INSTALLED reason=class_missing");
            return;
        }
        int createCount = hookCreateAutoGroupSummary(nms);
        int constructorCount = hookSummarySbnConstructors(sbnClass);
        log(createCount > 0 && constructorCount > 0 ? Log.INFO : Log.WARN,
                "APP_GROUP_SUMMARY_REPAIR_READY ready="
                        + (createCount > 0 && constructorCount > 0)
                        + " create_hooks=" + createCount
                        + " constructor_hooks=" + constructorCount);
    }

    private int hookCreateAutoGroupSummary(Class<?> nmsClass) {
        List<Method> matches = new ArrayList<>();
        for (Method method : nmsClass.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if ("createAutoGroupSummary".equals(method.getName()) && types.length == 6
                    && types[0] == int.class && types[1] == String.class
                    && types[2] == String.class && types[3] == String.class
                    && types[4] == int.class
                    && types[5].getName().equals(
                    "com.android.server.notification.GroupHelper$NotificationAttributes")) {
                matches.add(method);
            }
        }
        if (matches.size() != 1) {
            log(Log.WARN, "APP_GROUP_SUMMARY_CREATE_HOOK_NOT_INSTALLED matches="
                    + matches.size());
            return 0;
        }
        Method method = matches.get(0);
        try {
            deoptimize(method);
            hook(method)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        AppSummaryCandidate candidate;
                        try {
                            candidate = inspectAppSummaryCandidate(
                                    chain.getThisObject(), chain.getArgs());
                        } catch (Throwable error) {
                            candidate = null;
                            log(Log.WARN, "APP_GROUP_SUMMARY_CANDIDATE_OBSERVE_FAILED exception="
                                    + error.getClass().getSimpleName());
                        }
                        if (candidate != null) {
                            appSummaryCandidates.get().addLast(candidate);
                        }
                        try {
                            Object result = chain.proceed();
                            if (candidate != null && result != null) {
                                try {
                                    verifyConstructedAppSummary(result, candidate);
                                } catch (Throwable error) {
                                    log(Log.WARN, "APP_GROUP_SUMMARY_POST_OBSERVE_FAILED exception="
                                            + error.getClass().getSimpleName());
                                }
                            }
                            return result;
                        } finally {
                            if (candidate != null) {
                                ArrayDeque<AppSummaryCandidate> stack =
                                        appSummaryCandidates.get();
                                if (stack.peekLast() == candidate) {
                                    stack.removeLast();
                                } else {
                                    stack.remove(candidate);
                                }
                                if (stack.isEmpty()) {
                                    appSummaryCandidates.remove();
                                }
                            }
                        }
                    });
            return 1;
        } catch (Throwable error) {
            log(Log.WARN, "APP_GROUP_SUMMARY_CREATE_HOOK_FAILED exception="
                    + error.getClass().getSimpleName());
            return 0;
        }
    }

    private int hookSummarySbnConstructors(Class<?> sbnClass) {
        int installed = 0;
        for (Constructor<?> constructor : sbnClass.getDeclaredConstructors()) {
            Class<?>[] types = constructor.getParameterTypes();
            if (types.length != 10 || types[0] != String.class || types[2] != int.class
                    || types[3] != String.class || types[6] != Notification.class
                    || types[8] != String.class || types[9] != long.class) {
                continue;
            }
            try {
                deoptimize(constructor);
                hook(constructor)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            AppSummaryCandidate candidate;
                            List<Object> originalArgs;
                            boolean candidateMatches;
                            try {
                                candidate = appSummaryCandidates.get().peekLast();
                                originalArgs = chain.getArgs();
                                candidateMatches = candidate != null && originalArgs.size() == 10
                                        && candidate.matchesConstructor(originalArgs);
                            } catch (Throwable error) {
                                log(Log.WARN, "APP_GROUP_SUMMARY_CONSTRUCTOR_OBSERVE_FAILED exception="
                                        + error.getClass().getSimpleName());
                                return chain.proceed();
                            }
                            if (!candidateMatches) {
                                return chain.proceed();
                            }
                            Notification notification = (Notification) originalArgs.get(6);
                            Field groupField;
                            try {
                                groupField = findField(notification.getClass(), "mGroupKey");
                            } catch (Throwable error) {
                                log(Log.WARN, "APP_GROUP_SUMMARY_REWRITE_FAIL_OPEN reason=group_field_missing");
                                return chain.proceed();
                            }
                            String originalGroup = notification.getGroup();
                            try {
                                groupField.set(notification, candidate.logicalGroup);
                            } catch (Throwable error) {
                                log(Log.WARN, "APP_GROUP_SUMMARY_REWRITE_FAIL_OPEN reason=group_field_write_failed"
                                        + " exception=" + error.getClass().getSimpleName());
                                return chain.proceed();
                            }
                            Object[] replacement = originalArgs.toArray();
                            replacement[8] = null;
                            Object result;
                            try {
                                result = chain.proceed(replacement);
                            } catch (Throwable error) {
                                try { groupField.set(notification, originalGroup); }
                                catch (Throwable ignored) { }
                                log(Log.WARN, "APP_GROUP_SUMMARY_CONSTRUCTOR_FAILED exception="
                                        + error.getClass().getSimpleName());
                                throw error;
                            }
                            try {
                                StatusBarNotification sbn = result instanceof StatusBarNotification
                                        ? (StatusBarNotification) result
                                        : chain.getThisObject() instanceof StatusBarNotification
                                        ? (StatusBarNotification) chain.getThisObject() : null;
                                boolean verified = candidate.verify(sbn);
                                candidate.constructorVerified = verified;
                                candidate.constructedKeyHash = sbn == null
                                        ? "none" : sha256Hash8(sbn.getKey());
                                log(Log.INFO, (verified ? "APP_GROUP_SUMMARY_REWRITTEN"
                                        : "APP_GROUP_SUMMARY_REWRITE_VERIFY_FAILED")
                                        + " summary_id=" + candidate.summaryId
                                        + " logical_group_hash=" + sha256Hash8(candidate.logicalGroup)
                                        + " effective_group_hash=" + sha256Hash8(candidate.effectiveGroup)
                                        + " override_null=" + (sbn != null
                                        && sbn.getOverrideGroupKey() == null)
                                        + " key_stable=" + verified);
                            } catch (Throwable error) {
                                candidate.constructorVerified = false;
                                log(Log.WARN, "APP_GROUP_SUMMARY_REWRITE_OBSERVE_FAILED exception="
                                        + error.getClass().getSimpleName());
                            }
                            return result;
                        });
                installed++;
            } catch (Throwable error) {
                log(Log.WARN, "APP_GROUP_SUMMARY_CONSTRUCTOR_HOOK_FAILED exception="
                        + error.getClass().getSimpleName());
            }
        }
        return installed;
    }

    private AppSummaryCandidate inspectAppSummaryCandidate(Object nms, List<Object> args) {
        if (nms == null || args == null || args.size() != 6
                || !(args.get(0) instanceof Integer)
                || !XMSF_PACKAGE.equals(args.get(1)) || !(args.get(2) instanceof String)
                || !(args.get(3) instanceof String) || !(args.get(4) instanceof Integer)) {
            return null;
        }
        int summaryId = (Integer) args.get(4);
        if (!isAppGroupSummaryId(summaryId)) {
            return null;
        }
        String triggeringKey = (String) args.get(2);
        String effectiveGroup = (String) args.get(3);
        Object recordMap = null;
        try {
            recordMap = findField(nms.getClass(), "mNotificationsByKey").get(nms);
        } catch (Throwable ignored) {
            // Fall through to the active and enqueued notification collections.
        }
        Object trigger = recordMap instanceof Map<?, ?>
                ? ((Map<?, ?>) recordMap).get(triggeringKey) : null;
        if (trigger == null) {
            for (String fieldName : new String[]{"mNotificationList", "mEnqueuedNotifications"}) {
                Object values;
                try {
                    values = findField(nms.getClass(), fieldName).get(nms);
                } catch (Throwable ignored) {
                    continue;
                }
                if (values instanceof Iterable<?>) {
                    for (Object record : (Iterable<?>) values) {
                        if (triggeringKey.equals(notificationKey(record))) {
                            trigger = record;
                            break;
                        }
                    }
                }
                if (trigger != null) break;
            }
        }
        StatusBarNotification child = extractSbn(trigger);
        Notification notification = child == null ? null : child.getNotification();
        String logicalGroup = notification == null ? null : notification.getGroup();
        if (child == null || notification == null || isGroupSummary(notification)
                || !XMSF_PACKAGE.equals(child.getPackageName())
                || TextUtils.isEmpty(logicalGroup)
                || !effectiveGroup.equals(child.getGroupKey())
                || !effectiveGroup.endsWith("|g:" + logicalGroup)
                || logicalGroup.equals(effectiveGroup)) {
            return null;
        }
        return new AppSummaryCandidate((Integer) args.get(0), summaryId, triggeringKey,
                effectiveGroup, logicalGroup);
    }

    private void verifyConstructedAppSummary(Object record, AppSummaryCandidate candidate) {
        StatusBarNotification sbn = extractSbn(record);
        boolean verified = false;
        try {
            verified = candidate.constructorVerified && candidate.verify(sbn)
                    && sbn != null
                    && candidate.constructedKeyHash.equals(sha256Hash8(sbn.getKey()));
        } catch (Throwable error) {
            log(Log.WARN, "APP_GROUP_SUMMARY_REPAIR_OBSERVE_FAILED exception="
                    + error.getClass().getSimpleName());
        }
        IconSummary icon = safeIconSummary(sbn == null || sbn.getNotification() == null
                ? null : sbn.getNotification().getSmallIcon());
        log(Log.INFO, (verified ? "APP_GROUP_SUMMARY_REPAIR_APPLIED"
                : "APP_GROUP_SUMMARY_REPAIR_SKIPPED")
                + " summary_id=" + candidate.summaryId
                + " verified=" + verified
                + " key_stable=" + (sbn != null
                && candidate.constructedKeyHash.equals(sha256Hash8(sbn.getKey())))
                + " icon_type=" + icon.type
                + " icon_source=" + icon.source
                + " icon_res_id=" + icon.resourceId
                + " icon_descriptor_hash=" + icon.hash);
    }

    private static IconSummary safeIconSummary(Icon icon) {
        if (icon == null) {
            return new IconSummary("null", "none", "none", "none");
        }
        try {
            String type = Integer.toString(icon.getType());
            String source = "none";
            String resourceId = "none";
            if (icon.getType() == Icon.TYPE_RESOURCE) {
                String packageName = icon.getResPackage();
                source = TextUtils.isEmpty(packageName) ? "none" : packageName;
                resourceId = String.format(java.util.Locale.ROOT, "0x%08x", icon.getResId());
            }
            return new IconSummary(type, source, resourceId, sha256Hash8(icon.toString()));
        } catch (Throwable ignored) {
            return new IconSummary("unavailable", "unavailable", "unavailable", "none");
        }
    }

    private static String sha256Hash8(String value) {
        if (value == null) {
            return "none";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                result.append(String.format(java.util.Locale.ROOT, "%02x", digest[i] & 0xff));
            }
            return result.toString();
        } catch (Throwable ignored) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private static final class AppSummaryCandidate {
        final int userId;
        final int summaryId;
        final String triggerKey;
        final String effectiveGroup;
        final String logicalGroup;
        boolean constructorVerified;
        String constructedKeyHash = "none";

        AppSummaryCandidate(int userId, int summaryId, String triggerKey,
                String effectiveGroup, String logicalGroup) {
            this.userId = userId;
            this.summaryId = summaryId;
            this.triggerKey = triggerKey;
            this.effectiveGroup = effectiveGroup;
            this.logicalGroup = logicalGroup;
        }

        boolean matchesConstructor(List<Object> args) {
            if (!(args.get(0) instanceof String) || !(args.get(2) instanceof Integer)
                    || !(args.get(3) instanceof String) || !(args.get(6) instanceof Notification)
                    || args.get(7) == null) {
                return false;
            }
            Object constructorUserId = invokeNoArg(args.get(7), "getIdentifier");
            Notification notification = (Notification) args.get(6);
            return XMSF_PACKAGE.equals(args.get(0))
                    && constructorUserId instanceof Number
                    && ((Number) constructorUserId).intValue() == userId
                    && ((Integer) args.get(2)) == summaryId
                    && effectiveGroup.equals(args.get(3))
                    && effectiveGroup.equals(args.get(8))
                    && isGroupSummary(notification)
                    && effectiveGroup.equals(notification.getGroup());
        }

        boolean verify(StatusBarNotification sbn) {
            if (sbn == null || sbn.getNotification() == null) {
                return false;
            }
            Notification notification = sbn.getNotification();
            return XMSF_PACKAGE.equals(sbn.getPackageName())
                    && sbn.getUserId() == userId
                    && sbn.getId() == summaryId
                    && isGroupSummary(notification)
                    && logicalGroup.equals(notification.getGroup())
                    && logicalGroup.equals(getSbnGroup(sbn))
                    && effectiveGroup.equals(sbn.getGroupKey())
                    && sbn.getOverrideGroupKey() == null;
        }
    }

    private static final class SparseSummaryMatch {
        final StatusBarNotification summary;
        final int childCount;
        final String iconType;
        final String iconSource;
        final String iconResId;
        final String iconHash;

        SparseSummaryMatch(StatusBarNotification summary, int childCount, String iconType,
                String iconSource, String iconResId, String iconHash) {
            this.summary = summary;
            this.childCount = childCount;
            this.iconType = iconType;
            this.iconSource = iconSource;
            this.iconResId = iconResId;
            this.iconHash = iconHash;
        }
    }

    private static final class IconSummary {
        final String type;
        final String source;
        final String resourceId;
        final String hash;

        IconSummary(String type, String source, String resourceId, String hash) {
            this.type = type;
            this.source = source;
            this.resourceId = resourceId;
            this.hash = hash;
        }
    }


    private void hookMethodsByName(
            Class<?> clazz,
            String methodName,
            XposedInterface.Hooker hooker
    ) {
        for (Method method : clazz.getDeclaredMethods()) {
            if (!methodName.equals(method.getName())
                    || Modifier.isAbstract(method.getModifiers())) {
                continue;
            }
            try {
                // GroupHelper is called from critical system_server paths. Deoptimization avoids
                // ART inlining the method before the API 102 hook is attached.
                deoptimize(method);
                hook(method)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(hooker);
                log(Log.DEBUG, "hooked " + clazz.getName() + "#" + method);
            } catch (Throwable throwable) {
                log(Log.WARN, "failed to hook " + clazz.getName() + "#" + method, throwable);
            }
        }
    }

    private static Class<?> findClassIfExists(String name, ClassLoader classLoader) {
        try {
            return Class.forName(name, false, classLoader);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object findNotificationRecord(List<?> args) {
        if (args == null) {
            return null;
        }
        for (Object arg : args) {
            if (arg == null || arg instanceof Boolean || arg instanceof Integer
                    || arg instanceof Long || arg instanceof String) {
                continue;
            }
            StatusBarNotification sbn = extractSbn(arg);
            if (sbn != null) {
                return arg;
            }
        }
        return null;
    }

    private static StatusBarNotification extractSbn(Object value) {
        if (value instanceof StatusBarNotification) {
            return (StatusBarNotification) value;
        }
        Object sbn = invokeNoArg(value, "getSbn");
        return sbn instanceof StatusBarNotification ? (StatusBarNotification) sbn : null;
    }

    private static String getMiPushSourcePackage(StatusBarNotification sbn) {
        if (sbn == null) {
            return null;
        }
        return getMiPushSourcePackage(
                sbn.getPackageName(), sbn.getOpPkg(), sbn.getNotification());
    }

    private static String getMiPushSourcePackage(
            String packageName, String opPackageName, Notification notification) {
        if (TextUtils.isEmpty(packageName) || notification == null) {
            return null;
        }

        String targetPackage = readTargetPackage(notification);

        // The module's own test page uses an explicit marker. This is intentionally narrower
        // than matching the module package, so ordinary notifications from the module remain
        // untouched.
        if (MODULE_PACKAGE.equals(packageName)
                && isModuleTestNotification(notification)
                && !TextUtils.isEmpty(targetPackage)) {
            return targetPackage;
        }

        boolean publishedByXmsf = XMSF_PACKAGE.equals(packageName)
                || XMSF_PACKAGE.equals(opPackageName);
        if (!publishedByXmsf) {
            return null;
        }
        if (!TextUtils.isEmpty(targetPackage)) {
            return targetPackage;
        }

        // Delegated target identity can expose the target as packageName while opPkg remains XMSF.
        if (!XMSF_PACKAGE.equals(packageName) && XMSF_PACKAGE.equals(opPackageName)) {
            return packageName;
        }

        // XMSF's own service/keepalive notifications do not carry a client target.
        return null;
    }

    private static boolean isModuleTestNotification(Notification notification) {
        try {
            return notification != null
                    && notification.extras != null
                    && notification.extras.getBoolean(
                    EXTRA_MODULE_TEST_NOTIFICATION, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String readTargetPackage(Notification notification) {
        try {
            Bundle extras = notification == null ? null : notification.extras;
            if (extras == null) {
                return null;
            }
            String target = extras.getString(EXTRA_TARGET_PACKAGE);
            if (TextUtils.isEmpty(target)) {
                target = extras.getString(EXTRA_MIUI_TARGET_PACKAGE);
            }
            if (TextUtils.isEmpty(target)) {
                target = extras.getString(EXTRA_XMSF_TARGET_PACKAGE);
            }
            return TextUtils.isEmpty(target) ? null : target;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private synchronized boolean handleSourcePosted(
            Object groupHelper, Object record, String sourcePackage) {
        StatusBarNotification sbn = extractSbn(record);
        if (groupHelper == null || record == null || sbn == null
                || TextUtils.isEmpty(sourcePackage)) {
            return false;
        }

        // Keep this guard inside the grouping routine as well as at the hook boundary. It makes
        // the invariant explicit and protects against future callers accidentally reusing this
        // routine without applying the outer GroupHelper decision first.
        if (isAlreadyAppGrouped(sbn)) {
            return false;
        }

        String groupName = SOURCE_GROUP_PREFIX + sourcePackage;
        String groupId = sourceGroupId(sbn, sourcePackage, groupName);
        SourceGroupState state = sourceGroups.get(groupId);
        if (state == null) {
            state = new SourceGroupState(
                    sbn.getUserId(),
                    sbn.getPackageName(),
                    groupName,
                    sourceSummaryId(sourcePackage));
            sourceGroups.put(groupId, state);
        }
        state.records.put(notificationKey(record), record);
        // Do not wait for the normal AOSP two-notification threshold.  Lunaris' status bar may
        // expose only the newest ungrouped XMSF icon when different target apps each have one
        // notification.  A source-specific summary from the first notification gives every
        // target its own stable status-bar icon while still keeping later notifications together.

        try {
            Object callback = findField(groupHelper.getClass(), "mCallback").get(groupHelper);
            if (callback == null) {
                log(Log.WARN, "GroupHelper callback is null for source=" + sourcePackage);
                return false;
            }

            if (!state.summaryRequested) {
                Object attributes = createNotificationAttributes(groupHelper, firstRecord(state));
                if (attributes == null) {
                    log(Log.WARN, "cannot create source summary attributes source="
                            + sourcePackage);
                    return false;
                }
                invokeCallback(
                        callback,
                        "addAutoGroupSummary",
                        state.userId,
                        state.packageName,
                        notificationKey(record),
                        state.groupName,
                        state.summaryId,
                        attributes);
                state.summaryRequested = true;
                log(Log.DEBUG, "requested source summary source=" + sourcePackage
                        + " group=" + state.groupName);
            }

            for (String key : state.records.keySet()) {
                // Explicitly group the current record as well as older children.  AOSP normally
                // applies the current record from the boolean return value, but on this Lunaris
                // build the SystemUI listener can observe the notification before that override
                // is reflected in its collection.  Setting every key here makes the server and
                // SystemUI see the same group state before the post callback is delivered.
                invokeCallback(callback, "addAutoGroup", key, state.groupName, true);
            }
            log(Log.DEBUG, "applied source group source=" + sourcePackage
                    + " count=" + state.records.size());
            return true;
        } catch (Throwable throwable) {
            log(Log.WARN, "source grouping failed source=" + sourcePackage, throwable);
            return false;
        }
    }

    private synchronized void handleSourceRemoved(
            Object groupHelper, Object record, String sourcePackage) {
        StatusBarNotification sbn = extractSbn(record);
        if (groupHelper == null || record == null || sbn == null
                || TextUtils.isEmpty(sourcePackage)) {
            return;
        }

        String appGroup = appGroupName(sbn);
        String groupName = appGroup == null
                ? SOURCE_GROUP_PREFIX + sourcePackage
                : appGroup;
        String groupId = sourceGroupId(sbn, sourcePackage, groupName);
        SourceGroupState state = sourceGroups.get(groupId);
        if (state == null) {
            return;
        }
        String key = notificationKey(record);
        if (!state.records.containsKey(key)) {
            return;
        }
        state.records.remove(key);
        if (!state.records.isEmpty()) {
            return;
        }

        try {
            Object callback = findField(groupHelper.getClass(), "mCallback").get(groupHelper);
            if (callback != null) {
                invokeCallback(
                        callback,
                        "removeAutoGroupSummary",
                        state.userId,
                        state.packageName,
                        state.groupName);
                log(Log.DEBUG, "removed source summary source=" + sourcePackage);
            }
        } catch (Throwable throwable) {
            log(Log.WARN, "source summary removal failed source=" + sourcePackage, throwable);
        } finally {
            sourceGroups.remove(groupId);
        }
    }

    /**
     * Returns whether the sender already assigned an application group to this notification.
     *
     * <p>The reflective call keeps the module loadable on older framework releases where
     * StatusBarNotification.isAppGroup() may not exist. The non-null Notification.group is the
     * fallback semantic signal; it cannot be an override group because overrideGroupKey is kept
     * separately by StatusBarNotification.</p>
     */
    private static boolean isAlreadyAppGrouped(StatusBarNotification sbn) {
        Notification notification = sbn == null ? null : sbn.getNotification();
        if (notification == null || notification.getGroup() == null) {
            return false;
        }

        Object appGroup = invokeNoArg(sbn, "isAppGroup");
        return !(appGroup instanceof Boolean) || Boolean.TRUE.equals(appGroup);
    }

    private static String hashForLog(String value) {
        return value == null ? "none" : Integer.toHexString(value.hashCode());
    }

    /**
     * Ensure an app-provided group has a summary without forcing its children through NMS's
     * auto-group overlay path. The summary uses the child's effective app-group key, which is
     * normally the framework-qualified form of Notification.group (for example package|g:group).
     */
    private synchronized boolean ensureAppGroupSummary(
            Object groupHelper, Object record, String sourcePackage) {
        StatusBarNotification sbn = extractSbn(record);
        String appGroup = appGroupName(sbn);
        if (groupHelper == null || record == null || sbn == null
                || TextUtils.isEmpty(sourcePackage) || TextUtils.isEmpty(appGroup)
                || isGroupSummary(sbn.getNotification())) {
            if (sbn != null && sbn.getNotification() != null
                    && isGroupSummary(sbn.getNotification())) {
                log(Log.DEBUG, "kept existing app group summary source=" + sourcePackage
                        + " groupHash=" + hashForLog(appGroup));
            }
            return false;
        }

        String groupId = sourceGroupId(sbn, sourcePackage, appGroup);
        SourceGroupState state = sourceGroups.get(groupId);
        if (state == null) {
            state = new SourceGroupState(
                    sbn.getUserId(),
                    sbn.getPackageName(),
                    appGroup,
                    appGroupSummaryId(sourcePackage, appGroup));
            sourceGroups.put(groupId, state);
        }
        state.records.put(notificationKey(record), record);

        try {
            Object callback = findField(groupHelper.getClass(), "mCallback").get(groupHelper);
            if (callback == null) {
                log(Log.WARN, "GroupHelper callback is null for app-group source="
                        + sourcePackage);
                return false;
            }
            // Posting is asynchronous, and NMS/GroupHelper can suppress a summary that is still
            // in its canceled-summary cache. The callback deduplicates an active summary, so
            // retry it on each child post instead of trusting our local request flag.
            Object attributes = createNotificationAttributes(groupHelper, record);
            if (attributes == null) {
                log(Log.WARN, "cannot create app-group summary attributes source="
                        + sourcePackage);
                return false;
            }
            invokeCallback(
                    callback,
                    "addAutoGroupSummary",
                    state.userId,
                    state.packageName,
                    notificationKey(record),
                    state.groupName,
                    state.summaryId,
                    attributes);
            state.summaryRequested = true;
            log(Log.DEBUG, "requested app-group summary source=" + sourcePackage
                    + " groupHash=" + hashForLog(appGroup)
                    + " count=" + state.records.size()
                    + " summaryId=" + state.summaryId);
            return true;
        } catch (Throwable throwable) {
            log(Log.WARN, "app-group summary creation failed source=" + sourcePackage,
                    throwable);
            return false;
        }
    }

    private static String sourceGroupId(
            StatusBarNotification sbn, String sourcePackage, String groupName) {
        return sbn.getUserId() + "|" + sbn.getPackageName() + "|" + sourcePackage
                + "|" + groupName;
    }

    private static int sourceSummaryId(String sourcePackage) {
        // Keep this in the positive app-notification id range and stable per source package.
        return 0x40000000 | (sourcePackage.hashCode() & 0x3fffffff);
    }

    private static int appGroupSummaryId(String sourcePackage, String groupName) {
        return APP_GROUP_SUMMARY_ID_PREFIX
                | ((sourcePackage + "|" + groupName).hashCode() & 0x00ffffff);
    }

    private static String appGroupName(StatusBarNotification sbn) {
        Notification notification = sbn == null ? null : sbn.getNotification();
        if (notification == null || notification.getGroup() == null) {
            return null;
        }
        Object isAppGroup = invokeNoArg(sbn, "isAppGroup");
        if (isAppGroup instanceof Boolean && !Boolean.TRUE.equals(isAppGroup)) {
            return null;
        }
        String effectiveGroup = sbn.getGroupKey();
        return TextUtils.isEmpty(effectiveGroup) ? notification.getGroup() : effectiveGroup;
    }

    private static boolean isGroupSummary(Notification notification) {
        return notification != null
                && (notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
    }

    private synchronized void resetAppGroupSummaryState(Object record) {
        StatusBarNotification sbn = extractSbn(record);
        Notification notification = sbn == null ? null : sbn.getNotification();
        if (sbn == null || notification == null || !isGroupSummary(notification)
                || !isAppGroupSummaryId(sbn.getId())) {
            return;
        }

        for (SourceGroupState state : sourceGroups.values()) {
            if (state.userId != sbn.getUserId()
                    || !state.packageName.equals(sbn.getPackageName())
                    || state.summaryId != sbn.getId()
                    || (!state.groupName.equals(sbn.getGroupKey())
                    && !state.groupName.equals(notification.getGroup()))) {
                continue;
            }
            state.summaryRequested = false;
            log(Log.DEBUG, "observed app-group summary removal groupHash="
                    + hashForLog(state.groupName));
        }
    }

    private static boolean isAppGroupSummaryId(int id) {
        return (id & 0xff000000) == APP_GROUP_SUMMARY_ID_PREFIX;
    }

    private static Object firstRecord(SourceGroupState state) {
        return state.records.values().iterator().next();
    }

    private static Object createNotificationAttributes(Object groupHelper, Object record)
            throws Exception {
        Notification notification = (Notification) invokeNoArg(record, "getNotification");
        if (notification == null) {
            return null;
        }

        Object flagsValue = invokeNoArg(record, "getFlags");
        int flags = flagsValue instanceof Number ? ((Number) flagsValue).intValue() : notification.flags;
        String channelId = null;
        Object channel = invokeNoArg(record, "getChannel");
        Object id = invokeNoArg(channel, "getId");
        if (id != null) {
            channelId = String.valueOf(id);
        }

        Class<?> attributesClass = findClassIfExists(
                "com.android.server.notification.GroupHelper$NotificationAttributes",
                groupHelper.getClass().getClassLoader());
        if (attributesClass == null) {
            return null;
        }
        for (Constructor<?> constructor : attributesClass.getDeclaredConstructors()) {
            if (constructor.getParameterTypes().length != 6) {
                continue;
            }
            constructor.setAccessible(true);
            return constructor.newInstance(
                    flags,
                    notification.getSmallIcon(),
                    notification.color,
                    notification.visibility,
                    Notification.GROUP_ALERT_CHILDREN,
                    channelId);
        }
        return null;
    }

    private static Object invokeCallback(Object receiver, String name, Object... args)
            throws Exception {
        for (Class<?> current = receiver.getClass(); current != null;
                current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (!name.equals(method.getName())
                        || method.getParameterTypes().length != args.length) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                    return method.invoke(receiver, args);
                } catch (IllegalArgumentException ignored) {
                    // Try another overload if the ROM changed a parameter type.
                }
            }
        }
        throw new NoSuchMethodException(name);
    }

    private static final class SourceGroupState {
        final int userId;
        final String packageName;
        final String groupName;
        final int summaryId;
        final LinkedHashMap<String, Object> records = new LinkedHashMap<>();
        boolean summaryRequested;

        SourceGroupState(
                int userId,
                String packageName,
                String groupName,
                int summaryId
        ) {
            this.userId = userId;
            this.packageName = packageName;
            this.groupName = groupName;
            this.summaryId = summaryId;
        }
    }

    private static String notificationKey(Object record) {
        Object key = invokeNoArg(record, "getKey");
        if (key != null) {
            return String.valueOf(key);
        }
        StatusBarNotification sbn = extractSbn(record);
        return sbn == null ? "unknown" : sbn.getKey();
    }

    private static Object defaultValue(Class<?> returnType) {
        if (returnType == boolean.class || returnType == Boolean.class) {
            return Boolean.FALSE;
        }
        if (returnType == byte.class || returnType == Byte.class) {
            return (byte) 0;
        }
        if (returnType == short.class || returnType == Short.class) {
            return (short) 0;
        }
        if (returnType == int.class || returnType == Integer.class) {
            return 0;
        }
        if (returnType == long.class || returnType == Long.class) {
            return 0L;
        }
        if (returnType == float.class || returnType == Float.class) {
            return 0f;
        }
        if (returnType == double.class || returnType == Double.class) {
            return 0d;
        }
        if (returnType == char.class || returnType == Character.class) {
            return (char) 0;
        }
        return null;
    }

    private static Class<?> returnType(Executable executable) {
        return executable instanceof Method ? ((Method) executable).getReturnType() : void.class;
    }

    private static Object invokeNoArg(Object receiver, String name) {
        if (receiver == null) {
            return null;
        }
        try {
            Method method = findMethod(receiver.getClass(), name, 0);
            return method == null ? null : method.invoke(receiver);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String getSbnGroup(StatusBarNotification sbn) {
        Object group = invokeNoArg(sbn, "getGroup");
        return group instanceof String ? (String) group : null;
    }

    private static Method findMethod(Class<?> type, String name, int parameterCount) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (name.equals(method.getName())
                        && method.getParameterTypes().length == parameterCount) {
                    try {
                        method.setAccessible(true);
                    } catch (Throwable ignored) {
                        // Invocation may still be allowed for public methods.
                    }
                    return method;
                }
            }
        }
        return null;
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                // Search the superclass.
            }
        }
        throw new NoSuchFieldException(name);
    }

    private void log(int priority, String message) {
        if (debugLogging || priority >= Log.WARN) {
            log(priority, TAG, message);
        }
    }

    private void log(int priority, String message, Throwable throwable) {
        if (debugLogging || priority >= Log.WARN) {
            log(priority, TAG, message, throwable);
        }
    }
}
