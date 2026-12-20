package com.sevtinge.hyperceiler.common.utils;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.sevtinge.hyperceiler.common.log.AndroidLog;
import com.sevtinge.hyperceiler.common.utils.prefs.PrefType;
import com.sevtinge.hyperceiler.common.utils.prefs.PrefsChangeObserver;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class PrefsBridge {

    private static final String TAG = "PrefsBridge";
    public static final String PREFS_NAME = "hyperceiler_prefs";
    public static final String REMOTE_PREFS_GROUP = PREFS_NAME + "_remote";
    private static final Set<String> sWarnedHookWrites = Collections.synchronizedSet(new HashSet<>());
    private static final Map<String, Object> sHookCache = new ConcurrentHashMap<>();
    private static final Object sFrameworkStatusWriteLock = PrefsBridge.class;

    // App 进程本地存储句柄
    private static SharedPreferences mPhysicalPrefs;
    private static Context mAppContext;
    // Hook 进程远程存储句柄（来自 LSPosed service）
    private static volatile SharedPreferences mRemotePrefs;
    private static volatile boolean sRemoteCommitFailed;
    private static boolean isHookProcess = false;

    /**
     * App 进程初始化：在模块 Application.onCreate 中调用
     *
     * @param baseContext 建议传入普通的 Context，确保路径在 /data/user/0/ 下以便备份
     */
    public static void initForApp(@NonNull Context baseContext) {
        isHookProcess = false;
        Context protectedContext = getProtectedContext(baseContext);
        mAppContext = protectedContext;
        mPhysicalPrefs = protectedContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static Context getProtectedContext(Context context) {
        return context.createDeviceProtectedStorageContext();
    }

    /**
     * Hook 进程初始化：在 Xposed 模块入口中调用
     * Hook 进程中的偏好设置仅支持读取，不应在该进程内执行写入。
     *
     * @param remote 传入 LSPosed 提供的远程 SharedPreferences 对象
     */
    public static void initForHook(@NonNull SharedPreferences remote) {
        isHookProcess = true;
        clearHookCache();
        mRemotePrefs = remote;
    }

    /**
     * 绑定服务后的注入：在 Application.onServiceBind 中调用
     * 确保激活状态下，App 端的修改能推送到远程
     */
    public static synchronized void setRemotePrefs(SharedPreferences remote) {
        mRemotePrefs = remote;
        sRemoteCommitFailed = false;
        if (remote != null) {
            syncPhysicalToRemote();
        }
    }

    /**
     * 获取原生 SharedPreferences 对象
     * <p>
     * 该方法仅用于直接读取底层 SharedPreferences。
     * 不要对返回值调用 edit() 进行写入，否则会绕过应用侧同步逻辑，
     * Hook 进程下还可能直接命中只读实现。
     * 如需持久化写入，请使用 putByApp/removeByApp/clearAllByApp。
     *
     * @return 根据当前进程环境返回物理句柄或远程句柄
     */
    public static SharedPreferences getSharedPreferences() {
        return getImpl();
    }

    public static boolean isHookProcess() {
        return isHookProcess;
    }

    /**
     * 仅更新 Hook 进程内的临时缓存，不会写入真实 prefs，也不会触发远端同步。
     * 适用于兼容旧版 mPrefsMap 的“刷新本地可见值”场景。
     */
    public static void putHookCache(String key, @Nullable Object value) {
        String rKey = wrap(key);
        if (value == null) {
            sHookCache.remove(rKey);
            return;
        }
        if (value instanceof Set<?> setValue) {
            LinkedHashSet<String> stringSet = new LinkedHashSet<>();
            for (Object item : setValue) {
                if (item instanceof String str) {
                    stringSet.add(str);
                }
            }
            sHookCache.put(rKey, stringSet);
            return;
        }
        sHookCache.put(rKey, value);
    }

    public static void removeHookCache(String key) {
        sHookCache.remove(wrap(key));
    }

    public static void clearHookCache() {
        sHookCache.clear();
    }

    private static String wrap(String key) {
        return (key != null && !key.startsWith("prefs_key_")) ? "prefs_key_" + key : key;
    }

    private static int parseStringInt(@Nullable String value, int def) {
        if (TextUtils.isEmpty(value)) {
            return def;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    // --- 写入方法族 ---
    // 约定：所有写入都应由应用进程发起，再同步到远程。

    public static void putBoolean(String key, boolean val) {
        putByApp(key, val);
    }

    public static void putString(String key, String val) {
        putByApp(key, val);
    }

    public static void putInt(String key, int val) {
        putByApp(key, val);
    }

    public static void putLong(String key, long val) {
        putByApp(key, val);
    }

    public static void putFloat(String key, float val) {
        putByApp(key, val);
    }

    public static void putStringSet(String key, Set<String> vals) {
        putByApp(key, vals);
    }

    /**
     * 应用进程写入入口：先更新本地，再同步到远程。
     * Hook 进程调用会被忽略并输出警告。
     */
    public static synchronized void putByApp(String key, Object value) {
        String rKey = wrap(key);
        if (warnAndSkipIfHookWrite("put", rKey)) return;
        PrefType prefType = resolvePrefType(rKey, value);
        // 一次写入只创建一个 Editor 并只 commit 一次；本地与远程是两个不同的存储，
        // 各自提交一次，同一存储绝不重复提交。
        if (!commitPut(mPhysicalPrefs, rKey, value, "physical")) {
            return;
        }
        if (mRemotePrefs == null) {
            AndroidLog.w(TAG, "Remote prefs not bound yet; " + rKey
                + " saved locally only. It will sync to hook processes when the service binds."
                + " Until then hook processes may read stale values.");
        } else if (mRemotePrefs != mPhysicalPrefs) {
            commitPut(mRemotePrefs, rKey, value, "remote");
        }
        // The provider reads the committed physical file. A missing/read-only remote endpoint
        // must not hide a successful local write from system_server's provider observers.
        notifyPrefChanged(rKey, prefType);
    }

    /**
     * Publish the framework gate and the identity checked for that gate as one revision.
     * Each store receives a single Editor commit; local and remote stores are not a
     * cross-process transaction. Preserve local-first writes and per-key observer URIs.
     */
    public static void putFrameworkStatusByApp(boolean allowHook, @Nullable String reason,
                                               @Nullable String name, @Nullable String version,
                                               long versionCode, int apiVersion, @Nullable String detail) {
        if (warnAndSkipIfHookWrite("put", wrap("framework_api_allow_hook"))) return;
        synchronized (sFrameworkStatusWriteLock) {
            if (mPhysicalPrefs == null) return;
            final Map<String, ?> before;
            try {
                before = mPhysicalPrefs.getAll();
            } catch (RuntimeException unavailable) {
                AndroidLog.w(TAG, "Failed to read physical prefs before publishing framework status.", unavailable);
                return;
            }
            Map<String, Object> values = new LinkedHashMap<>();
            String allowKey = wrap("framework_api_allow_hook");
            values.put(allowKey, allowHook);
            values.put(wrap("framework_check_reason"), reason);
            values.put(wrap("framework_check_name"), name);
            values.put(wrap("framework_check_version"), version);
            values.put(wrap("framework_check_version_code"), versionCode);
            values.put(wrap("framework_check_api_version"), apiVersion);
            values.put(wrap("framework_check_detail"), detail);
            Map<String, PrefType> notifications = frameworkStatusNotifications(values, before, allowKey);
            if (!commitFrameworkStatus(mPhysicalPrefs, values, before, "physical")) return;
            if (mRemotePrefs != null) commitFrameworkStatus(mRemotePrefs, values, null, "remote");
            for (Map.Entry<String, PrefType> entry : notifications.entrySet()) {
                notifyPrefChanged(entry.getKey(), entry.getValue());
            }
        }
    }

    private static Map<String, PrefType> frameworkStatusNotifications(Map<String, Object> values,
                                                                      Map<String, ?> before, String allowKey) {
        Map<String, PrefType> notifications = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            // The old writer notified the allow bit only when absent or changed.
            if (entry.getKey().equals(allowKey)
                && Objects.equals(before.get(allowKey), entry.getValue())) continue;
            Object value = entry.getValue() != null ? entry.getValue() : before.get(entry.getKey());
            notifications.put(entry.getKey(), resolvePrefType(value));
        }
        return notifications;
    }

    private static boolean commitFrameworkStatus(SharedPreferences prefs, Map<String, Object> values,
                                                  @Nullable Map<String, ?> before, String source) {
        try {
            Map<String, ?> existing = before != null ? before : prefs.getAll();
            SharedPreferences.Editor editor = prefs.edit();
            for (Map.Entry<String, Object> entry : values.entrySet()) {
                // libxposed's Editor notifies every put, even unchanged values. Keep the
                // allow-key listener behavior while repairing a stale remote gate if needed.
                if (entry.getKey().equals(wrap("framework_api_allow_hook"))
                    && Objects.equals(existing.get(entry.getKey()), entry.getValue())) continue;
                performPut(editor, entry.getKey(), entry.getValue());
            }
            return commitEditor(editor, source, "publish framework status");
        } catch (RuntimeException e) {
            AndroidLog.w(TAG, "Failed to prepare framework status for " + source + " prefs.", e);
            return false;
        }
    }

    /**
     * 兼容旧调用，语义等同于 {@link #putByApp(String, Object)}。
     */
    public static void put(String key, Object value) {
        putByApp(key, value);
    }

    /**
     * 移除特定配置项
     */
    public static synchronized void removeByApp(String key) {
        String rKey = wrap(key);
        if (warnAndSkipIfHookWrite("remove", rKey)) return;
        PrefType prefType = resolvePrefType(rKey, null);
        if (!commitRemove(mPhysicalPrefs, rKey, "physical")) {
            return;
        }
        if (mRemotePrefs != null) {
            commitRemove(mRemotePrefs, rKey, "remote");
        }
        notifyPrefChanged(rKey, prefType);
    }

    /**
     * 兼容旧调用，语义等同于 {@link #removeByApp(String)}。
     */
    public static void remove(String key) {
        removeByApp(key);
    }

    // --- 读取方法 (自动根据当前环境切换读取源) ---

    /**
     * 读取布尔值
     */
    public static boolean getBoolean(String key) {
        return getBoolean(key, false);
    }

    /**
     * 读取布尔值
     */
    public static boolean getBoolean(String key, boolean def) {
        String rKey = wrap(key);
        Object cached = sHookCache.get(rKey);
        if (cached instanceof Boolean booleanValue) {
            return booleanValue;
        }
        try {
            return requireImpl().getBoolean(rKey, def);
        } catch (ClassCastException ignored) {
            // 存储类型与读取方不一致时回退默认值，不把异常抛到调用方。
            return def;
        }
    }

    /**
     * 读取字符串
     */
    public static String getString(String key, String def) {
        String rKey = wrap(key);
        Object cached = sHookCache.get(rKey);
        if (cached instanceof String stringValue) {
            return stringValue;
        }
        try {
            return requireImpl().getString(rKey, def);
        } catch (ClassCastException ignored) {
            // 同上：类型错乱只影响本次读取，回退默认值。
            return def;
        }
    }

    /**
     * 兼容方法：将 获取到的String转换为Int
     */
    public static int getStringAsInt(String key, int def) {
        String value = getString(key, String.valueOf(def));
        return parseStringInt(value, def);
    }

    /**
     * 读取整型，包含 String 转 Int 的鲁棒性处理
     */
    public static int getInt(String key, int def) {
        String rKey = wrap(key);
        Object cached = sHookCache.get(rKey);
        if (cached instanceof Integer intValue) {
            return intValue;
        }
        if (cached instanceof Number numberValue) {
            return numberValue.intValue();
        }
        if (cached instanceof String stringValue) {
            return parseStringInt(stringValue, def);
        }

        SharedPreferences prefs = requireImpl();
        try {
            return prefs.getInt(rKey, def);
        } catch (ClassCastException ignored) {
            try {
                return parseStringInt(prefs.getString(rKey, null), def);
            } catch (ClassCastException ignoredAgain) {
                return def;
            }
        }
    }

    /**
     * 读取长整型
     */
    public static long getLong(String key, long def) {
        String rKey = wrap(key);
        Object cached = sHookCache.get(rKey);
        if (cached instanceof Long longValue) {
            return longValue;
        }
        if (cached instanceof Number numberValue) {
            return numberValue.longValue();
        }
        try {
            return requireImpl().getLong(rKey, def);
        } catch (ClassCastException ignored) {
            // 历史版本可能写成了 String/Int，这里回退默认值而不是崩溃。
            return def;
        }
    }

    /**
     * 读取浮点型
     */
    public static float getFloat(String key, float def) {
        String rKey = wrap(key);
        Object cached = sHookCache.get(rKey);
        if (cached instanceof Float floatValue) {
            return floatValue;
        }
        if (cached instanceof Number numberValue) {
            return numberValue.floatValue();
        }
        try {
            return requireImpl().getFloat(rKey, def);
        } catch (ClassCastException ignored) {
            // 同上：类型错乱回退默认值。
            return def;
        }
    }

    /**
     * 读取字符串集合
     */
    public static Set<String> getStringSet(String key) {
        return getStringSet(key, new LinkedHashSet<>());
    }

    /**
     * 读取字符串集合
     */
    @Nullable
    public static Set<String> getStringSet(String key, @Nullable Set<String> def) {
        String rKey = wrap(key);
        Object cached = sHookCache.get(rKey);
        if (cached instanceof Set<?> setValue) {
            LinkedHashSet<String> result = new LinkedHashSet<>();
            for (Object item : setValue) {
                if (item instanceof String str) {
                    result.add(str);
                }
            }
            return result;
        }
        Set<String> value = requireImpl().getStringSet(rKey, def);
        return value == null ? null : new LinkedHashSet<>(value);
    }

    /**
     * 获取全量配置 (注意：Hook 进程中大数据量调用可能导致启动变慢)
     */
    public static Map<String, ?> getAll() {
        // 强制从物理句柄读取，确保备份的是磁盘上的真实文件
        if (mPhysicalPrefs != null) {
            return mPhysicalPrefs.getAll();
        }
        // 如果物理句柄为空（极罕见），再尝试远程
        if (mRemotePrefs != null) {
            return mRemotePrefs.getAll();
        }
        return new HashMap<>();
    }

    public static boolean isRemoteBound() {
        return mRemotePrefs != null;
    }

    public static synchronized boolean areRemotePrefsSynced() {
        if (mPhysicalPrefs == null || mRemotePrefs == null || sRemoteCommitFailed) return false;
        try {
            return mPhysicalPrefs.getAll().equals(mRemotePrefs.getAll());
        } catch (RuntimeException e) {
            AndroidLog.w(TAG, "Could not verify remote preferences.", e);
            return false;
        }
    }

    /** One local commit for a prevalidated batch; null values remove individual keys. */
    public static synchronized boolean applyByApp(Map<String, ?> changes) {
        if (warnAndSkipIfHookWrite("apply", PREFS_NAME) || mPhysicalPrefs == null) return false;
        // Validate the whole batch before editing either store.
        for (Map.Entry<String, ?> entry : changes.entrySet()) {
            Object value = entry.getValue();
            if (entry.getKey() == null || !(value == null || value instanceof Boolean
                || value instanceof String || value instanceof Integer || value instanceof Long
                || value instanceof Float || value instanceof Set<?>)) {
                throw new IllegalArgumentException("Unsupported preference value");
            }
            if (value instanceof Set<?> set && set.stream().anyMatch(item -> !(item instanceof String))) {
                throw new IllegalArgumentException("Preference sets must contain strings");
            }
        }
        Map<String, ?> previous = mPhysicalPrefs.getAll();
        SharedPreferences.Editor local = mPhysicalPrefs.edit();
        changes.forEach((key, value) -> performPut(local, wrap(key), value));
        if (!commitEditor(local, "physical", "apply preferences")) return false;
        if (mRemotePrefs != null) {
            try {
                SharedPreferences.Editor remote = mRemotePrefs.edit();
                changes.forEach((key, value) -> performPut(remote, wrap(key), value));
                commitEditor(remote, "remote", "apply preferences");
            } catch (RuntimeException e) {
                sRemoteCommitFailed = true;
                AndroidLog.w(TAG, "Batch saved locally, but remote update failed.", e);
            }
        }
        changes.forEach((key, value) -> notifyPrefChanged(wrap(key),
            resolvePrefType(value != null ? value : previous.get(wrap(key)))));
        return true;
    }


    // --- 内部维护工具 ---

    /**
     * 获取当前活动的配置句柄
     * 在 Hook 进程中，返回注入的远程句柄；在 App 进程，优先物理句柄
     */
    private static SharedPreferences getImpl() {
        if (isHookProcess && mRemotePrefs != null) return mRemotePrefs;
        return mPhysicalPrefs != null ? mPhysicalPrefs : mRemotePrefs;
    }

    private static SharedPreferences requireImpl() {
        SharedPreferences impl = getImpl();
        if (impl == null) {
            throw new IllegalStateException("PrefsBridge is not initialized. Call initForApp/initForHook first.");
        }
        return impl;
    }

    /**
     * 内部通用的写入映射
     */
    private static void performPut(SharedPreferences.Editor editor, String key, Object value) {
        if (value == null) {
            editor.remove(key);
            return;
        }
        if (value instanceof Boolean) editor.putBoolean(key, (Boolean) value);
        else if (value instanceof String) editor.putString(key, (String) value);
        else if (value instanceof Integer) editor.putInt(key, (Integer) value);
        else if (value instanceof Long) editor.putLong(key, (Long) value);
        else if (value instanceof Float) editor.putFloat(key, (Float) value);
        else if (value instanceof Set<?> setValue) {
            LinkedHashSet<String> stringSet = new LinkedHashSet<>();
            for (Object item : setValue) {
                if (item instanceof String str) {
                    stringSet.add(str);
                }
            }
            editor.putStringSet(key, stringSet);
        }
    }

    /**
     * 将物理数据同步到远程
     */
    private static void syncPhysicalToRemote() {
        if (mPhysicalPrefs == null || mRemotePrefs == null) return;
        Map<String, ?> physicalAll = new HashMap<>(mPhysicalPrefs.getAll());
        Map<String, ?> remoteAll = new HashMap<>(mRemotePrefs.getAll());
        LinkedHashSet<String> changedKeys = new LinkedHashSet<>();

        try {
            SharedPreferences.Editor remoteEdit = mRemotePrefs.edit();
            for (String key : remoteAll.keySet()) {
                if (!physicalAll.containsKey(key)) {
                    remoteEdit.remove(key);
                    changedKeys.add(key);
                }
            }
            for (Map.Entry<String, ?> entry : physicalAll.entrySet()) {
                Object remoteValue = remoteAll.get(entry.getKey());
                if (!Objects.equals(remoteValue, entry.getValue())) {
                    performPut(remoteEdit, entry.getKey(), entry.getValue());
                    changedKeys.add(entry.getKey());
                }
            }
            if (changedKeys.isEmpty()) {
                return;
            }
            if (!commitEditor(remoteEdit, "remote", "sync local prefs to remote")) {
                return;
            }
            for (String key : changedKeys) {
                Object value = physicalAll.containsKey(key) ? physicalAll.get(key) : remoteAll.get(key);
                notifyPrefChanged(key, resolvePrefType(value));
            }
        } catch (UnsupportedOperationException e) {
            AndroidLog.w(TAG, "Remote SharedPreferences is read-only while syncing from app process.", e);
        }
    }

    /**
     * 一键重置：清空所有本地与远程数据
     */
    public static synchronized void clearAllByApp() {
        if (warnAndSkipIfHookWrite("clearAll", PREFS_NAME)) return;
        Map<String, ?> localEntries = new HashMap<>(getAll());
        if (!commitClear(mPhysicalPrefs, "physical")) {
            return;
        }
        clearHookCache();
        Map<String, ?> remoteEntries = clearRemotePrefs(mRemotePrefs);
        LinkedHashSet<String> changedKeys = new LinkedHashSet<>(localEntries.keySet());
        changedKeys.addAll(remoteEntries.keySet());
        for (String key : changedKeys) {
            Object value = localEntries.containsKey(key) ? localEntries.get(key) : remoteEntries.get(key);
            notifyPrefChanged(key, resolvePrefType(value));
        }
    }

    private static Map<String, ?> clearRemotePrefs(@Nullable SharedPreferences remote) {
        if (remote == null) return Collections.emptyMap();
        try {
            Map<String, ?> entries = new HashMap<>(remote.getAll());
            if (entries.isEmpty()) return entries;
            SharedPreferences.Editor editor = remote.edit();
            for (String key : entries.keySet()) {
                editor.remove(key);
            }
            if (commitEditor(editor, "remote", "clear remote prefs")) return entries;
        } catch (RuntimeException e) {
            AndroidLog.w(TAG, "Failed to prepare clear on remote prefs.", e);
        }
        return Collections.emptyMap();
    }

    /**
     * 兼容旧调用，语义等同于 {@link #clearAllByApp()}。
     */
    public static void clearAll() {
        clearAllByApp();
    }

    private static boolean warnAndSkipIfHookWrite(String operation, String key) {
        if (!isHookProcess) return false;
        String warnKey = operation + ":" + key;
        if (sWarnedHookWrites.add(warnKey)) {
            AndroidLog.w(TAG, "Ignored prefs " + operation + " for " + key
                + " in hook process. Hook processes are read-only; perform writes from the app process instead.");
        }
        return true;
    }

    private static boolean commitPut(@Nullable SharedPreferences prefs, String key, Object value, String source) {
        if (prefs == null) return false;
        try {
            SharedPreferences.Editor editor = prefs.edit();
            performPut(editor, key, value);
            return commitEditor(editor, source, "put " + key);
        } catch (UnsupportedOperationException e) {
            AndroidLog.w(TAG, "Failed to put " + key + " to " + source + " prefs because the implementation is read-only.", e);
            return false;
        }
    }

    private static boolean commitRemove(@Nullable SharedPreferences prefs, String key, String source) {
        if (prefs == null) return false;
        try {
            SharedPreferences.Editor editor = prefs.edit();
            editor.remove(key);
            return commitEditor(editor, source, "remove " + key);
        } catch (UnsupportedOperationException e) {
            AndroidLog.w(TAG, "Failed to remove " + key + " from " + source + " prefs because the implementation is read-only.", e);
            return false;
        }
    }

    private static boolean commitClear(@Nullable SharedPreferences prefs, String source) {
        if (prefs == null) return false;
        try {
            SharedPreferences.Editor editor = prefs.edit();
            editor.clear();
            return commitEditor(editor, source, "clear all prefs");
        } catch (UnsupportedOperationException e) {
            AndroidLog.w(TAG, "Failed to clear " + source + " prefs because the implementation is read-only.", e);
            return false;
        }
    }

    @Nullable
    private static PrefType resolvePrefType(String key, @Nullable Object value) {
        Object target = value;
        if (target == null && mPhysicalPrefs != null) {
            target = mPhysicalPrefs.getAll().get(key);
        }
        return resolvePrefType(target);
    }

    @Nullable
    private static PrefType resolvePrefType(@Nullable Object value) {
        if (value instanceof String) return PrefType.String;
        if (value instanceof Boolean) return PrefType.Boolean;
        if (value instanceof Integer) return PrefType.Integer;
        if (value instanceof Long) return PrefType.Long;
        if (value instanceof Float) return PrefType.Float;
        if (value instanceof Set<?>) return PrefType.StringSet;
        return null;
    }

    private static boolean commitEditor(SharedPreferences.Editor editor, String source, String action) {
        boolean saved = false;
        try {
            saved = editor.commit();
        } catch (RuntimeException e) {
            // 提交失败只记录一次，避免 catch 和下面的判断重复输出同一条告警。
            if ("remote".equals(source)) sRemoteCommitFailed = true;
            AndroidLog.w(TAG, "Failed to " + action + " on " + source + " prefs.", e);
            return false;
        }
        if ("remote".equals(source)) sRemoteCommitFailed = !saved;
        if (!saved) AndroidLog.w(TAG, "Failed to " + action + " on " + source + " prefs.");
        return saved;
    }

    private static void notifyPrefChanged(String key, @Nullable PrefType prefType) {
        if (mAppContext == null || key == null) {
            return;
        }
        try {
            if (prefType != null) {
                mAppContext.getContentResolver().notifyChange(PrefsChangeObserver.PrefToUri.prefToUri(prefType, key), null);
                mAppContext.getContentResolver().notifyChange(PrefsChangeObserver.PrefToUri.anyPrefToUri(prefType, key), null);
                return;
            }

            for (PrefType type : new PrefType[]{PrefType.String, PrefType.StringSet,
                PrefType.Integer, PrefType.Boolean, PrefType.Long, PrefType.Float}) {
                mAppContext.getContentResolver().notifyChange(PrefsChangeObserver.PrefToUri.prefToUri(type, key), null);
                mAppContext.getContentResolver().notifyChange(PrefsChangeObserver.PrefToUri.anyPrefToUri(type, key), null);
            }
        } catch (Throwable t) {
            AndroidLog.w(TAG, "Failed to notify pref change for " + key, t);
        }
    }
}
