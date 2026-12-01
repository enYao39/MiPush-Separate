package com.enyao.mipushseparate;

import android.app.Notification;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.Log;
import android.widget.ImageView;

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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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
    private static final int FLAG_AUTOGROUP_SUMMARY = 0x400;
    private static final long SUMMARY_REQUEST_WINDOW_MS = 3000;

    private boolean serverHooksInstalled;
    private static final Map<Class<?>, Map<String, List<Method>>> CALLBACK_METHODS =
            new ConcurrentHashMap<>();
    private static final Map<Class<?>, Optional<Method>> GET_SBN_METHODS =
            new ConcurrentHashMap<>();
    private SharedPreferences loggingPreferences;
    private volatile boolean debugLogging;
    private final SharedPreferences.OnSharedPreferenceChangeListener loggingListener =
            (preferences, key) -> debugLogging =
                    preferences.getBoolean(ModuleApplication.DEBUG_LOGGING, false);
    private boolean systemUiHooksInstalled;
    private final Map<String, SourceGroupState> sourceGroups = new HashMap<>();
    private final Map<String, IconSource> iconSources = new LinkedHashMap<>();
    private static final Map<Class<?>, Field[]> iconInfoFields = new HashMap<>();
    private final ThreadLocal<AggregateMembers> aggregateMembers = new ThreadLocal<>();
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


    private void installSourceIconHook(ClassLoader loader) throws ReflectiveOperationException {
        String domain = "com.android.systemui.statusbar.notification.icon.domain.interactor.";
        Class<?> combine = Class.forName(
                domain + "StatusBarNotificationIconsInteractor$statusBarNotifs$2", false, loader);
        Class<?> model = Class.forName(domain + "ActiveNotificationIconModel", false, loader);
        Field candidatesField = findField(combine, "L$0");
        Field hiddenKeysField = findField(combine, "L$1");
        Field keyField = findField(model, "notifKey");
        Field iconField = findField(model, "statusBarIcon");
        Method filter = combine.getDeclaredMethod("invokeSuspend", Object.class);
        Constructor<?> copy = model.getDeclaredConstructor(String.class, String.class,
                Icon.class, Icon.class, Icon.class, boolean.class);
        Field groupField = findField(model, "groupKey");
        Field shelfField = findField(model, "shelfIcon");
        Field aodField = findField(model, "aodIcon");
        Field ambientField = findField(model, "isAmbient");

        Class<?> iconManager = Class.forName(
                "com.android.systemui.statusbar.notification.icon.IconManager", false, loader);
        for (Method method : iconManager.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (!"setIcon".equals(method.getName()) || types.length != 6
                    || !ImageView.class.isAssignableFrom(types[2])) {
                continue;
            }
            Field entrySbn = findField(types[0], "mSbn");
            Field viewDescriptor = findField(types[2], "mIcon");
            Field descriptorIcon = findField(types[1], "icon");
            deoptimize(method);
            hook(method).setPriority(XposedInterface.PRIORITY_HIGHEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object entry = chain.getArgs().get(0);
                        StatusBarNotification sbn = (StatusBarNotification) entrySbn.get(entry);
                        String source = getMiPushSourcePackage(sbn);
                        Icon inherited = null;
                        if (source != null) {
                            ImageView view = (ImageView) chain.getArgs().get(2);
                            String identity = sbn.getUserId() + "|" + source;
                            if (isGroupSummary(sbn.getNotification())
                                    && (sbn.getNotification().flags & FLAG_AUTOGROUP_SUMMARY) != 0) {
                                inherited = findChildSmallIcon(entry, sbn, source, entrySbn);
                                if (inherited == null && XMSF_PACKAGE.equals(sbn.getOpPkg())
                                        && sbn.getNotification().getSmallIcon() != null
                                        && sbn.getNotification().getSmallIcon().getType() == Icon.TYPE_BITMAP) {
                                    inherited = sbn.getNotification().getSmallIcon();
                                }
                            }
                            rememberIconSource(sbn.getKey(), identity, inherited, null);
                            Object result = chain.proceed();
                            if (!isGroupSummary(sbn.getNotification()) && view != null) {
                                Object descriptor = viewDescriptor.get(view);
                                if (descriptor != null) {
                                    rememberIconSource(sbn.getKey(), identity, null,
                                            (Icon) descriptorIcon.get(descriptor));
                                }
                            }
                            if (inherited != null) {
                                try {
                                    view.setImageIcon(inherited);
                                } catch (RuntimeException error) {
                                    log(Log.WARN, "could not apply grouped child icon", error);
                                }
                            }
                            return result;
                        }
                        return chain.proceed();
                    });
        }

        deoptimize(filter);
        hook(filter).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object candidates = candidatesField.get(chain.getThisObject());
                    Object hidden = hiddenKeysField.get(chain.getThisObject());
                    if (!(candidates instanceof Set<?>) || !(hidden instanceof Set<?>)) {
                        return chain.proceed();
                    }
                    boolean hasMiPush = false;
                    for (Object candidate : (Set<?>) candidates) {
                        if (!model.isInstance(candidate)) {
                            return chain.proceed();
                        }
                        String key = (String) keyField.get(candidate);
                        if (lookupIconSource(key) != null && !((Set<?>) hidden).contains(key)
                                && iconField.get(candidate) != null) {
                            hasMiPush = true;
                            break;
                        }
                    }
                    if (!hasMiPush) {
                        return chain.proceed();
                    }
                    Set<Object> visible = new LinkedHashSet<>();
                    Set<String> seen = new HashSet<>();
                    for (Object candidate : (Set<?>) candidates) {
                        if (!model.isInstance(candidate)) {
                            return chain.proceed();
                        }
                        String key = (String) keyField.get(candidate);
                        Icon icon = (Icon) iconField.get(candidate);
                        if (icon == null || ((Set<?>) hidden).contains(key)) {
                            continue;
                        }
                        IconSource source = lookupIconSource(key);
                        String identity = source == null
                                ? "icon|" + icon : "mipush|" + source.identity;
                        if (seen.add(identity)) {
                            if (source != null && source.inherited != null) {
                                // Construct a fresh model so the upstream flow's state is intact.
                                visible.add(copy.newInstance(key, groupField.get(candidate),
                                        shelfField.get(candidate), source.inherited,
                                        aodField.get(candidate), ambientField.get(candidate)));
                            } else {
                                visible.add(candidate);
                            }
                        }
                    }
                    return visible;
                });
    }

    private Icon findChildSmallIcon(Object entry, StatusBarNotification summary, String source,
            Field entrySbn) throws IllegalAccessException {
        Object parent = invokeNoArg(invokeNoArg(entry, "getAttachState"), "getParent");
        Object children = invokeNoArg(parent, "getChildren");
        StatusBarNotification newest = null;
        if (children instanceof Iterable<?>) {
            for (Object childEntry : (Iterable<?>) children) {
                if (!entrySbn.getDeclaringClass().isInstance(childEntry)) {
                    continue;
                }
                StatusBarNotification child = (StatusBarNotification) entrySbn.get(childEntry);
                if (sameGroup(summary, child) && isEligibleIconChild(summary, child, source)
                        && (newest == null || child.getPostTime() > newest.getPostTime())) {
                    newest = child;
                }
            }
        }
        if (newest == null) {
            return null;
        }
        IconSource known = lookupIconSource(newest.getKey());
        return known != null && known.rendered != null
                ? known.rendered : newest.getNotification().getSmallIcon();
    }

    private synchronized void rememberIconSource(String key, String identity, Icon inherited,
            Icon rendered) {
        if (iconSources.size() >= 256 && !iconSources.containsKey(key)) {
            iconSources.remove(iconSources.keySet().iterator().next());
        }
        iconSources.put(key, new IconSource(identity, inherited, rendered));
    }

    private synchronized IconSource lookupIconSource(String key) {
        return iconSources.get(key);
    }

    private static final class IconSource {
        final String identity;
        final Icon inherited;
        final Icon rendered;

        IconSource(String identity, Icon inherited, Icon rendered) {
            this.identity = identity;
            this.inherited = inherited;
            this.rendered = rendered;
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
            installAggregateMembersHook(groupHelper);

            hookMethodsByName(groupHelper, "onNotificationPosted", chain -> {
                Object record = findNotificationRecord(chain.getArgs());
                StatusBarNotification sbn = extractSbn(record);
                if (sbn != null && isGroupSummary(sbn.getNotification())) {
                    Object result = chain.proceed();
                    updateOwnedSummaryState(sbn, true);
                    return result;
                }
                String sourcePackage = getMiPushSourcePackage(sbn);
                if (!usesSharedPublisher(sbn, sourcePackage)) {
                    return chain.proceed();
                }

                if (isAlreadyAppGrouped(sbn)) {
                    rememberOwnedChild(sbn, sourcePackage, record);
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
                observeSummaryRemoval(record);
                String sourcePackage = getMiPushSourcePackage(extractSbn(record));
                if (sourcePackage != null) {
                    handleSourceRemoved(chain.getThisObject(), record, sourcePackage);
                }
                // GroupHelper owns framework state separate from sourceGroups, including its
                // canceled-summary cache. Always run the native removal path after updating our
                // own state, even when this child belongs to a MiPush source group.
                return chain.proceed();
            });

            hookMethodsByName(groupHelper, "onNotificationPostedWithDelay", chain -> {
                List<?> args = chain.getArgs();
                Object record = findNotificationRecord(args);
                StatusBarNotification sbn = extractSbn(record);
                String source = getMiPushSourcePackage(sbn);
                if (!usesSharedPublisher(sbn, source)
                        || isGroupSummary(sbn.getNotification())
                        || args.size() != 3 || !(args.get(1) instanceof List<?>)
                        || !(args.get(2) instanceof Map<?, ?>)) {
                    return chain.proceed();
                }
                String group = sbn.getGroupKey();
                StatusBarNotification summary = extractSbn(((Map<?, ?>) args.get(2)).get(group));
                boolean appGrouped = isAlreadyAppGrouped(sbn);
                if (summary == null) {
                    if (appGrouped && XMSF_PACKAGE.equals(sbn.getPackageName())
                            && sbn.getOverrideGroupKey() == null
                            && hasOnlySourceChildren((List<?>) args.get(1), sbn, source)) {
                        if (ensureAppGroupSummary(chain.getThisObject(), record, source)) {
                            for (Object child : (List<?>) args.get(1)) {
                                StatusBarNotification childSbn = extractSbn(child);
                                if (sameGroup(sbn, childSbn)) {
                                    rememberOwnedChild(childSbn, source, child);
                                }
                            }
                            // The requested summary is queued. Do not run the missing-summary
                            // aggregation branch on the same snapshot that caused the request.
                            return defaultValue(returnType(chain.getExecutable()));
                        }
                    }
                    return chain.proceed();
                }
                String stateGroup = appGrouped ? group : SOURCE_GROUP_PREFIX + source;
                return ownsActiveSummary(sbn, source, stateGroup, summary)
                        ? defaultValue(returnType(chain.getExecutable())) : chain.proceed();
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

    private static boolean usesSharedPublisher(StatusBarNotification sbn, String source) {
        return source != null && sbn != null
                && (XMSF_PACKAGE.equals(sbn.getPackageName())
                    || (MODULE_PACKAGE.equals(sbn.getPackageName())
                        && isModuleTestNotification(sbn.getNotification())));
    }

    private static boolean sameGroup(StatusBarNotification child, StatusBarNotification other) {
        return other != null && child.getUserId() == other.getUserId()
                && child.getPackageName().equals(other.getPackageName())
                && TextUtils.equals(child.getGroupKey(), other.getGroupKey());
    }

    private static boolean hasOnlySourceChildren(
            List<?> active, StatusBarNotification trigger, String source) {
        boolean foundTrigger = false;
        int children = 0;
        for (Object record : active) {
            StatusBarNotification sbn = extractSbn(record);
            if (!sameGroup(trigger, sbn)) {
                continue;
            }
            if (isGroupSummary(sbn.getNotification())
                    || !source.equals(getMiPushSourcePackage(sbn))) {
                return false;
            }
            foundTrigger |= trigger.getKey().equals(sbn.getKey());
            children++;
        }
        return foundTrigger && children >= 2;
    }

    private synchronized boolean ownsActiveSummary(StatusBarNotification child, String source,
            String stateGroup, StatusBarNotification summary) {
        SourceGroupState state = sourceGroups.get(sourceGroupId(child, source, stateGroup));
        return state != null && sameGroup(child, summary)
                && state.summaryId == summary.getId()
                && isGroupSummary(summary.getNotification());
    }

    private synchronized void rememberOwnedChild(
            StatusBarNotification child, String source, Object record) {
        if (isGroupSummary(child.getNotification())) {
            return;
        }
        SourceGroupState state = sourceGroups.get(sourceGroupId(child, source, child.getGroupKey()));
        if (state != null) {
            state.records.put(child.getKey(), record);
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

        Map<String, List<Object>> recordsByGroup = new HashMap<>();
        for (Object record : activeRecords) {
            StatusBarNotification sbn = extractSbn(record);
            if (sbn != null && sparse.containsKey(sbn.getGroupKey())) {
                recordsByGroup.computeIfAbsent(sbn.getGroupKey(), key -> new ArrayList<>())
                        .add(record);
            }
        }
        boolean diagnostic = debugLogging;
        ArrayMap<Object, Object> filtered = new ArrayMap<>(sparse.size());
        int removed = 0;
        String removedGroupHash = "none";
        int removedSummaryId = 0;
        int removedChildCount = 0;
        for (int i = 0; i < sparse.size(); i++) {
            Object groupKey = sparse.keyAt(i);
            Object candidateRecord = sparse.valueAt(i);
            SparseSummaryMatch match = verifySparseSummaryCandidate(
                    groupKey, candidateRecord, recordsByGroup.get(groupKey), diagnostic);
            if (match == null) {
                filtered.put(groupKey, candidateRecord);
            } else {
                removed++;
                if (!diagnostic) {
                    continue;
                }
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
        if (!diagnostic) {
            return filtered;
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
            Object key, Object summaryRecord, List<?> activeRecords, boolean diagnostic) {
        if (!(key instanceof String) || summaryRecord == null || activeRecords == null) {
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
        if (!diagnostic) {
            return new SparseSummaryMatch(summarySbn, activeChildren, null, null, null, null);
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
        installSummaryIconUpdateHook(nms);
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
                            if (result != null && candidate == null) {
                                inheritDelegatedSummaryIcon(chain.getThisObject(), chain.getArgs(), result);
                            }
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

    private void inheritDelegatedSummaryIcon(Object nms, List<?> args, Object record) {
        StatusBarNotification summary = extractSbn(record);
        if (summary == null || !XMSF_PACKAGE.equals(summary.getOpPkg())
                || XMSF_PACKAGE.equals(summary.getPackageName())
                || !isGroupSummary(summary.getNotification())
                || args.size() < 3 || !(args.get(2) instanceof String)) {
            return;
        }
        try {
            Object records = findField(nms.getClass(), "mNotificationsByKey").get(nms);
            StatusBarNotification trigger = extractSbn(findTriggerRecord(nms, (String) args.get(2)));
            Icon icon = newestChildIcon(summary, records, args.get(3), trigger);
            if (icon != null) {
                findField(Notification.class, "mSmallIcon").set(summary.getNotification(), icon);
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            log(Log.WARN, "could not inherit delegated summary icon", error);
        }
    }

    private void installAggregateMembersHook(Class<?> groupHelper) {
        try {
            Class<?> groupKey = Class.forName(groupHelper.getName() + "$FullyQualifiedGroupKey",
                    false, groupHelper.getClassLoader());
            Method update = groupHelper.getDeclaredMethod("updateAggregateAppGroup",
                    groupKey, String.class, boolean.class, int.class);
            Field aggregates = findField(groupHelper, "mAggregatedNotifications");
            deoptimize(update);
            hook(update).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object key = chain.getArgs().get(0);
                        Map<?, ?> groups = (Map<?, ?>) aggregates.get(chain.getThisObject());
                        Object group = groups.get(key);
                        if (!(group instanceof Map<?, ?>) || ((Map<?, ?>) group).isEmpty()) {
                            return chain.proceed();
                        }
                        AggregateMembers previous = aggregateMembers.get();
                        // The map is used only during this synchronous GroupHelper call.
                        aggregateMembers.set(new AggregateMembers(key.toString(), (Map<?, ?>) group));
                        try {
                            return chain.proceed();
                        } finally {
                            if (previous == null) {
                                aggregateMembers.remove();
                            } else {
                                aggregateMembers.set(previous);
                            }
                        }
                    });
        } catch (ReflectiveOperationException | RuntimeException error) {
            log(Log.WARN, "could not install aggregate member hook", error);
        }
    }

    private void installSummaryIconUpdateHook(Class<?> nms) {
        try {
            Class<?> attributes = Class.forName(
                    "com.android.server.notification.GroupHelper$NotificationAttributes",
                    false, nms.getClassLoader());
            Method update = nms.getDeclaredMethod("updateAutobundledSummaryLocked",
                    int.class, String.class, String.class, attributes, boolean.class);
            Field summariesField = findField(nms, "mAutobundledSummaries");
            Field recordsField = findField(nms, "mNotificationsByKey");
            Field iconField = findField(attributes, "icon");
            Field flags = findField(attributes, "flags");
            Field color = findField(attributes, "iconColor");
            Field visibility = findField(attributes, "visibility");
            Field alert = findField(attributes, "groupAlertBehavior");
            Field channel = findField(attributes, "channelId");
            Constructor<?> constructor = attributes.getDeclaredConstructor(
                    int.class, Icon.class, int.class, int.class, int.class, String.class);
            constructor.setAccessible(true);
            deoptimize(update);
            hook(update).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        List<Object> args = chain.getArgs();
                        AggregateMembers members = aggregateMembers.get();
                        if (members == null || !members.groupKey.equals(args.get(2))) {
                            return chain.proceed();
                        }
                        Map<?, ?> summaries = (Map<?, ?>) summariesField.get(chain.getThisObject());
                        Object groups = summaries.get(args.get(0));
                        if (!(groups instanceof Map<?, ?>)) {
                            return chain.proceed();
                        }
                        Object summaryKey = ((Map<?, ?>) groups).get(args.get(2));
                        if (summaryKey == null) {
                            return chain.proceed();
                        }
                        Object records = recordsField.get(chain.getThisObject());
                        if (!(records instanceof Map<?, ?>)) {
                            return chain.proceed();
                        }
                        StatusBarNotification summary = extractSbn(((Map<?, ?>) records).get(summaryKey));
                        if (summary == null || !args.get(1).equals(summary.getPackageName())
                                || getMiPushSourcePackage(summary) == null
                                || !isGroupSummary(summary.getNotification())) {
                            return chain.proceed();
                        }
                        Icon newest = newestChildIcon(summary, records, args.get(2), null);
                        Object original = args.get(3);
                        if (newest == null || newest == iconField.get(original)) {
                            return chain.proceed();
                        }
                        Object[] replaced = args.toArray();
                        replaced[3] = constructor.newInstance(flags.getInt(original), newest,
                                color.getInt(original), visibility.getInt(original),
                                alert.getInt(original), channel.get(original));
                        return chain.proceed(replaced);
                    });
        } catch (ReflectiveOperationException | RuntimeException error) {
            log(Log.WARN, "could not install MiPush summary icon update hook", error);
        }
    }

    private Icon newestChildIcon(StatusBarNotification summary, Object records, Object groupKey,
            StatusBarNotification trigger) {
        String source = getMiPushSourcePackage(summary);
        if (source == null) {
            return null;
        }
        StatusBarNotification newest = isEligibleIconChild(summary, trigger, source) ? trigger : null;
        AggregateMembers members = aggregateMembers.get();
        if (members != null && members.groupKey.equals(groupKey)
                && records instanceof Map<?, ?>) {
            Map<?, ?> byKey = (Map<?, ?>) records;
            for (Object key : new ArrayList<>(members.records.keySet())) {
                StatusBarNotification child = extractSbn(byKey.get(key));
                // GroupHelper already assigned membership, even if the SBN override is pending.
                if (isEligibleIconChild(summary, child, source)
                        && (newest == null || child.getPostTime() > newest.getPostTime())) {
                    newest = child;
                }
            }
        }
        return newest == null ? null : newest.getNotification().getSmallIcon();
    }

    private static final class AggregateMembers {
        final String groupKey;
        final Map<?, ?> records;

        AggregateMembers(String groupKey, Map<?, ?> records) {
            this.groupKey = groupKey;
            this.records = records;
        }
    }

    private static boolean isEligibleIconChild(StatusBarNotification summary,
            StatusBarNotification child, String source) {
        return child != null && child.getUserId() == summary.getUserId()
                && summary.getPackageName().equals(child.getPackageName())
                && child.getNotification() != null && !isGroupSummary(child.getNotification())
                && child.getNotification().getSmallIcon() != null
                && source.equals(getMiPushSourcePackage(child));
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
                                candidate.constructedKey = sbn == null ? null : sbn.getKey();
                                if (debugLogging || !verified) {
                                    log(verified ? Log.INFO : Log.WARN,
                                        (verified ? "APP_GROUP_SUMMARY_REWRITTEN"
                                        : "APP_GROUP_SUMMARY_REWRITE_VERIFY_FAILED")
                                        + " summary_id=" + candidate.summaryId
                                        + " override_null=" + (sbn != null
                                        && sbn.getOverrideGroupKey() == null)
                                        + " key_stable=" + verified);
                                }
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
        Object trigger = findTriggerRecord(nms, triggeringKey);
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

    private static Object findTriggerRecord(Object nms, String triggeringKey) {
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
        return trigger;
    }

    private void verifyConstructedAppSummary(Object record, AppSummaryCandidate candidate) {
        StatusBarNotification sbn = extractSbn(record);
        boolean verified = false;
        try {
            verified = candidate.constructorVerified && candidate.verify(sbn)
                    && sbn != null
                    && TextUtils.equals(candidate.constructedKey, sbn.getKey());
        } catch (Throwable error) {
            log(Log.WARN, "APP_GROUP_SUMMARY_REPAIR_OBSERVE_FAILED exception="
                    + error.getClass().getSimpleName());
        }
        if (!debugLogging) {
            if (!verified) {
                log(Log.WARN, "APP_GROUP_SUMMARY_REPAIR_SKIPPED summary_id=" + candidate.summaryId);
            }
            return;
        }
        IconSummary icon = safeIconSummary(sbn == null || sbn.getNotification() == null
                ? null : sbn.getNotification().getSmallIcon());
        log(Log.INFO, (verified ? "APP_GROUP_SUMMARY_REPAIR_APPLIED"
                : "APP_GROUP_SUMMARY_REPAIR_SKIPPED")
                + " summary_id=" + candidate.summaryId
                + " verified=" + verified
                + " key_stable=" + (sbn != null
                && TextUtils.equals(candidate.constructedKey, sbn.getKey()))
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
        String constructedKey;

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
        if (value == null) {
            return null;
        }
        try {
            Method getter = GET_SBN_METHODS.computeIfAbsent(value.getClass(),
                    type -> Optional.ofNullable(findMethod(type, "getSbn", 0))).orElse(null);
            Object sbn = getter == null ? null : getter.invoke(value);
            return sbn instanceof StatusBarNotification ? (StatusBarNotification) sbn : null;
        } catch (Throwable ignored) {
            return null;
        }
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
        if (!state.summaryActive && state.records.size() < 2) {
            return false;
        }

        try {
            Object callback = findField(groupHelper.getClass(), "mCallback").get(groupHelper);
            if (callback == null) {
                log(Log.WARN, "GroupHelper callback is null for source=" + sourcePackage);
                return false;
            }

            if (!state.summaryActive && !state.isSummaryPending()) {
                Object attributes = createNotificationAttributes(groupHelper, record);
                if (attributes == null) {
                    log(Log.WARN, "cannot create source summary attributes source="
                            + sourcePackage);
                    return false;
                }
                state.requestExpiresAt = SystemClock.uptimeMillis() + SUMMARY_REQUEST_WINDOW_MS;
                try {
                    invokeCallback(
                            callback,
                            "addAutoGroupSummary",
                            state.userId,
                            state.packageName,
                            notificationKey(record),
                            state.groupName,
                            state.summaryId,
                            attributes);
                } catch (Exception error) {
                    state.requestExpiresAt = 0;
                    throw error;
                }
                log(Log.DEBUG, "requested source summary source=" + sourcePackage
                        + " group=" + state.groupName);
            }

            for (Map.Entry<String, Object> entry : state.records.entrySet()) {
                StatusBarNotification child = extractSbn(entry.getValue());
                if (entry.getValue() == record || child == null
                        || !state.groupName.equals(child.getOverrideGroupKey())) {
                    invokeCallback(callback, "addAutoGroup", entry.getKey(), state.groupName, true);
                }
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
            if (callback != null && (state.summaryActive || state.requestExpiresAt != 0)) {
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
            // The active summary map was empty. A recent request may still be queued.
            state.summaryActive = false;
            if (state.isSummaryPending()) {
                return true;
            }
            Object attributes = createNotificationAttributes(groupHelper, record);
            if (attributes == null) {
                log(Log.WARN, "cannot create app-group summary attributes source="
                        + sourcePackage);
                return false;
            }
            state.requestExpiresAt = SystemClock.uptimeMillis() + SUMMARY_REQUEST_WINDOW_MS;
            invokeCallback(
                    callback,
                    "addAutoGroupSummary",
                    state.userId,
                    state.packageName,
                    notificationKey(record),
                    state.groupName,
                    state.summaryId,
                    attributes);
            log(Log.DEBUG, "requested app-group summary source=" + sourcePackage
                    + " groupHash=" + hashForLog(appGroup)
                    + " count=" + state.records.size()
                    + " summaryId=" + state.summaryId);
            return true;
        } catch (Throwable throwable) {
            state.requestExpiresAt = 0;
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

    private void observeSummaryRemoval(Object record) {
        StatusBarNotification sbn = extractSbn(record);
        if (sbn == null || !isGroupSummary(sbn.getNotification())) {
            return;
        }
        updateOwnedSummaryState(sbn, false);
    }

    private synchronized void updateOwnedSummaryState(StatusBarNotification sbn, boolean active) {
        Notification notification = sbn.getNotification();
        for (SourceGroupState state : sourceGroups.values()) {
            if (state.userId != sbn.getUserId()
                    || !state.packageName.equals(sbn.getPackageName())
                    || state.summaryId != sbn.getId()
                    || (!state.groupName.equals(sbn.getGroupKey())
                    && !state.groupName.equals(notification.getGroup())
                    && !state.groupName.equals(sbn.getOverrideGroupKey()))) {
                continue;
            }
            state.summaryActive = active;
            state.requestExpiresAt = 0;
            return;
        }
    }

    private static boolean isAppGroupSummaryId(int id) {
        return (id & 0xff000000) == APP_GROUP_SUMMARY_ID_PREFIX;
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
        Class<?> type = receiver.getClass();
        List<Method> methods = CALLBACK_METHODS
                .computeIfAbsent(type, key -> new ConcurrentHashMap<>())
                .computeIfAbsent(name + "/" + args.length,
                        key -> findCallbackMethods(type, name, args.length));
        for (Method method : methods) {
            try {
                return method.invoke(receiver, args);
            } catch (IllegalArgumentException ignored) {
                // Try another overload if the ROM changed a parameter type.
            }
        }
        throw new NoSuchMethodException(name);
    }

    private static List<Method> findCallbackMethods(Class<?> type, String name, int parameterCount) {
        List<Method> methods = new ArrayList<>();
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (name.equals(method.getName()) && method.getParameterCount() == parameterCount) {
                    method.setAccessible(true);
                    methods.add(method);
                }
            }
        }
        return methods;
    }

    private static final class SourceGroupState {
        final int userId;
        final String packageName;
        final String groupName;
        final int summaryId;
        final LinkedHashMap<String, Object> records = new LinkedHashMap<>();
        boolean summaryActive;
        long requestExpiresAt;

        boolean isSummaryPending() {
            return requestExpiresAt > SystemClock.uptimeMillis();
        }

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
