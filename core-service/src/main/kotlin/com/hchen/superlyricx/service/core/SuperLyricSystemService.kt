/*
 * This file is part of SuperLyricX.
 *
 * Copyright (C) 2026 HChenX
 *
 * SuperLyricX is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SuperLyricX is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SuperLyricX. If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hchen.superlyricx.service.core

import android.app.Notification
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.util.ArrayMap
import com.hchen.hooktool.config.HookConfig
import com.hchen.hooktool.kt.MissingPolicy
import com.hchen.hooktool.kt.argOrNull
import com.hchen.hooktool.kt.hook
import com.hchen.hooktool.reflect.Reflect
import com.hchen.hooktool.util.prefs.PrefsTool
import com.hchen.superlyricx.audio.AudioCapturePolicyHook
import com.hchen.superlyricx.network.recognition.RecognitionEngineMode
import com.hchen.superlyricx.plugin.ipc.PluginIpcProtocol
import com.hchen.superlyricx.service.config.EngineSettings
import com.hchen.superlyricx.service.config.SlxLog
import com.hchen.superlyricx.service.config.SlxPrefs
import io.github.libxposed.api.XposedInterface
import android.content.Intent
import android.os.Bundle
import java.lang.reflect.Method

/**
 * Installs system_server hooks using `hooktool-kt` DSL:
 * - AMS systemReady (before + after): creates [LyricRuntime] and dual Binder facades BEFORE
 *   `systemReady` launches `com.android.systemui`, then registers [SystemPlayStateListener]
 *   once `MediaSessionService` is up.
 * - AMS attachApplicationLocked + getCommonServicesLocked -> exposes `super_lyric` (3.x),
 *   `super_lyric.v4` (4.0), and module-only `super_lyric.x.status`.
 * - AMS appDiedLocked -> cleans up active playback / publishers on process death.
 * - NotificationManagerService enqueueNotificationInternal -> passively collects media notification extras.
 */
class SuperLyricSystemService(
    private val forceDebugLog: Boolean = false,
) {

    fun install(cl: ClassLoader, module: XposedInterface, saved: Map<String, Any>?) {
        sForceDebugLog = forceDebugLog
        if (forceDebugLog) {
            HookConfig.setLogLevel(HookConfig.LOG_D)
        }
        val endpoints = ReloadEndpoints(module, saved)
        sEndpoints = endpoints
        AudioCapturePolicyHook.installInSystemServer(cl) { sCachedSettings.hookCaptureBypassEnabled }

        hook("com.android.server.am.ActivityManagerService", cl) {
            onMissing(MissingPolicy.REPORT)

            methods({ it.name == "systemReady" }) {
                before {
                    // SystemUI (hosting receivers such as SuperIslandLyric) starts inside
                    // AMS#systemReady's goingCallback before `after` runs; initialize Binder
                    // facades here so early system processes receive super_lyric / super_lyric.v4.
                    val ams = thisObject ?: return@before
                    val context = Reflect.getObjectFieldIfExists(ams, "mContext") as? Context ?: return@before
                    ensureCoreInitialized(ams, context)
                }
                after {
                    val ams = thisObject ?: return@after
                    val context = Reflect.getObjectFieldIfExists(ams, "mContext") as? Context
                    if (context == null) {
                        SlxLog.e(TAG, "AMS#mContext is null during systemReady; services not initialized", null)
                        return@after
                    }
                    ensureCoreInitialized(ams, context)
                    startListener(context)
                }
            }

            methods({ it.name == "attachApplicationLocked" }) {
                before {
                    val uid = argOrNull<Number>(2)?.toInt() ?: return@before
                    sBindUid.set(uid)
                    AccessPolicy.invalidateUid(uid)
                }
                after {
                    sBindUid.remove()
                }
            }

            methods({ it.name == "getCommonServicesLocked" && Map::class.java.isAssignableFrom(it.returnType) }) {
                after {
                    val raw = result as? Map<*, *> ?: return@after
                    val targetMethod = method as? Method ?: return@after
                    val filtered = newResultMap(targetMethod)
                    filtered.putAll(raw)
                    filtered.remove(AccessPolicy.LEGACY_SERVICE)
                    filtered.remove(AccessPolicy.V4_SERVICE)
                    filtered.remove(SlxPrefs.STATUS_SERVICE_NAME)
                    filtered.remove(PluginIpcProtocol.PLUGIN_BRIDGE_SERVICE_NAME)

                    val uid = sBindUid.get()
                    val isIsolated = targetMethod.parameterTypes.isNotEmpty() &&
                        (argOrNull<Boolean>(0) ?: true)
                    if (uid != null && !isIsolated) {
                        val level = AccessPolicy.levelForUid(uid)
                        var exposedLegacy = false
                        var exposedV4 = false
                        if (sRuntime != null) {
                            if (level.allowsLegacy()) {
                                filtered[AccessPolicy.LEGACY_SERVICE] = endpoints.legacy()
                                exposedLegacy = true
                            }
                            if (level.allowsV4()) {
                                filtered[AccessPolicy.V4_SERVICE] = endpoints.v4()
                                exposedV4 = true
                            }
                            if (AccessPolicy.isModuleUid(uid)) {
                                filtered[SlxPrefs.STATUS_SERVICE_NAME] = endpoints.status()
                            }
                        }
                        val coord = sRuntime?.pluginCoordinator
                        if (coord != null && coord.allowsPluginBridgeForUid(uid)) {
                            filtered[PluginIpcProtocol.PLUGIN_BRIDGE_SERVICE_NAME] = endpoints.plugins()
                        }
                        SlxLog.d(
                            TAG,
                            "Bind services uid=$uid level=$level exposed(v3=$exposedLegacy,v4=$exposedV4)",
                        )
                    }
                    result = filtered
                }
            }

            methods({ m ->
                m.name == "appDiedLocked" &&
                    m.parameterTypes.size >= 4 &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType
            }) {
                after {
                    val runtime = sRuntime ?: return@after
                    val app = argOrNull<Any>(0) ?: return@after
                    val info = Reflect.getObjectFieldIfExists(app, "info") as? ApplicationInfo ?: return@after
                    val pkg = info.packageName ?: return@after
                    val pid = argOrNull<Number>(1)?.toInt() ?: return@after
                    runtime.onProcessDied(pkg, pid)
                }
            }
        }

        // Also cover recents-swipe / force-stop / OOM process teardown paths that bypass appDiedLocked.
        hook("com.android.server.am.ActivityManagerService", cl) {
            onMissing(MissingPolicy.IGNORE)

            methods({ m ->
                m.name == "handleAppDiedLocked" &&
                    m.parameterTypes.isNotEmpty()
            }) {
                after {
                    val runtime = sRuntime ?: return@after
                    val app = argOrNull<Any>(0) ?: return@after
                    val info = Reflect.getObjectFieldIfExists(app, "info") as? ApplicationInfo ?: return@after
                    val pkg = info.packageName ?: return@after
                    // Android 12+ passes pid at arg(1) and stores it in ProcessRecord#mPid;
                    // Android 11 (API 30) passes boolean restarting at arg(1) and stores pid in ProcessRecord#pid.
                    val pid = argOrNull<Number>(1)?.toInt()
                        ?: (Reflect.getObjectFieldIfExists(app, "mPid") as? Number)?.toInt()
                        ?: (Reflect.getObjectFieldIfExists(app, "pid") as? Number)?.toInt()
                        ?: 0
                    runtime.onProcessDied(pkg, pid)
                }
            }
        }

        val maxEnqueueParams = runCatching {
            cl.loadClass("com.android.server.notification.NotificationManagerService")
                .declaredMethods
                .filter { m ->
                    m.name == "enqueueNotificationInternal" &&
                        m.parameterTypes.isNotEmpty() &&
                        m.parameterTypes[0] == String::class.java &&
                        m.parameterTypes.contains(Notification::class.java)
                }
                .maxOfOrNull { it.parameterTypes.size }
        }.getOrNull()

        hook("com.android.server.notification.NotificationManagerService", cl) {
            onMissing(MissingPolicy.IGNORE)

            methods({ m ->
                m.name == "enqueueNotificationInternal" &&
                    m.parameterTypes.isNotEmpty() &&
                    m.parameterTypes[0] == String::class.java &&
                    m.parameterTypes.contains(Notification::class.java) &&
                    (maxEnqueueParams == null || m.parameterTypes.size == maxEnqueueParams)
            }) {
                before {
                    val runtime = sRuntime ?: return@before
                    val targetMethod = method as? Method ?: return@before
                    val notifIdx = targetMethod.parameterTypes.indexOf(Notification::class.java)
                    if (notifIdx < 0) return@before

                    val pkg = argOrNull<String>(0) ?: return@before
                    val notif = argOrNull<Notification>(notifIdx) ?: return@before
                    val extras = notif.extras ?: return@before
                    if (!extras.containsKey(Notification.EXTRA_MEDIA_SESSION) &&
                        Notification.CATEGORY_TRANSPORT != notif.category
                    ) {
                        return@before
                    }
                    val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
                    val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                    val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
                    runtime.onNotificationPosted(pkg, title, text, subText)
                }
            }
        }

        // AMS.systemReady runs only once. On an update attach to the existing AMS instead.
        saved?.get("ams")?.let { ams ->
            val context = Reflect.getObjectFieldIfExists(ams, "mContext") as Context
            ensureCoreInitialized(ams, context, saved["runtime"] as? Bundle)
            if (sRuntime != null) {
                startListener(context)
                runCatching {
                    context.sendBroadcast(Intent("com.hchen.superlyricx.SERVICE_READY")
                        .setPackage("com.android.systemui")
                        .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY))
                }.onFailure { SlxLog.w(TAG, "Could not notify SystemUI after reload", it) }
            }
        }
    }

    companion object {
        private lateinit var sEndpoints: ReloadEndpoints
        private var sAms: Any? = null

        @JvmStatic
        fun retire(): Map<String, Any> {
            val state = sEndpoints.retire()
            val runtime = synchronized(this) {
                sAms?.let { state["ams"] = it }
                sRuntime.also { sRuntime = null }
            }
            sPrefsChangeListener?.let {
                try {
                    PrefsTool.prefs(SlxPrefs.PREFS_NAME).unregisterOnSharedPreferenceChangeListener(it)
                } catch (error: RuntimeException) {
                    SlxLog.w(TAG, "Failed to unregister remote prefs listener", error)
                }
            }
            sPrefsChangeListener = null
            runtime?.let { state["runtime"] = it.retireAndSave() }
            AccessPolicy.closeForReload()
            return state
        }

        @Synchronized
        private fun startListener(context: Context) {
            val runtime = sRuntime ?: return
            if (!sListenerRegistered) {
                try {
                    val listener = SystemPlayStateListener(context, runtime)
                    runtime.setSystemPlayStateListener(listener)
                    if (listener.register()) {
                        sListenerRegistered = true
                        SlxLog.i(TAG, "SuperLyricX MediaSession listener registered")
                    } else {
                        SlxLog.e(TAG, "SuperLyricX initialized, but MediaSession listener failed", null)
                    }
                } catch (t: Throwable) {
                    SlxLog.e(TAG, "Failed to register SystemPlayStateListener", t)
                }
            }
        }

        private const val TAG = "SLX-SystemService"

        @Volatile
        private var sForceDebugLog: Boolean = false

        @Volatile
        private var sListenerRegistered: Boolean = false

        @Volatile
        private var sRuntime: LyricRuntime? = null

        @Volatile
        private var sCachedSettings: EngineSettings = EngineSettings()

        @Volatile
        private var sLastDirectPushElapsedMs: Long = 0L

        private var sPrefsChangeListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

        private val sBindUid = ThreadLocal<Int>()

        @Synchronized
        private fun ensureCoreInitialized(ams: Any, context: Context, saved: Bundle? = null) {
            sAms = ams
            try {
                AccessPolicy.initialize(context)
            } catch (t: Throwable) {
                SlxLog.e(TAG, "Failed to initialize AccessPolicy", t)
            }
            if (sRuntime != null) return
            try {
                reloadSettings()
                registerRemotePrefsListener()
                val runtime = LyricRuntime(ams, context)
                runtime.setSettingsSupplier { sCachedSettings }
                runtime.reloadPlugins()
                if (saved != null) runtime.restoreForReload(saved)
                sEndpoints.publish(
                    SuperLyricService(runtime), SuperLyricV4Service(runtime),
                    SuperLyricXStatusService(runtime) { configJson -> reloadSettings(configJson) },
                    runtime.pluginCoordinator.appPluginBridgeBinder,
                )
                sRuntime = runtime
                SlxLog.i(TAG, "SuperLyricX core runtime and dual Binder facades ready (debug=$sForceDebugLog)")
            } catch (t: Throwable) {
                SlxLog.e(TAG, "Failed to initialize SuperLyricX core runtime", t)
            }
        }

        private fun registerRemotePrefsListener() {
            if (sPrefsChangeListener != null) return
            try {
                val prefs = PrefsTool.prefs(SlxPrefs.PREFS_NAME)
                val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                    // Ignore delayed RemotePreferences echoes immediately following an authoritative Binder push.
                    if (SystemClock.elapsedRealtime() - sLastDirectPushElapsedMs < 2_000L) return@OnSharedPreferenceChangeListener
                    reloadSettings(null)
                }
                prefs.registerOnSharedPreferenceChangeListener(listener)
                sPrefsChangeListener = listener
            } catch (t: Throwable) {
                SlxLog.w(TAG, "Failed to register remote prefs listener", t)
            }
        }

        @JvmStatic
        @Synchronized
        fun reloadSettings(configJson: String? = null) {
            try {
                val parsedPush = EngineSettings.fromJson(configJson)
                val nextSettings: EngineSettings
                val logLevelIndex: Int
                if (parsedPush != null) {
                    sLastDirectPushElapsedMs = SystemClock.elapsedRealtime()
                    nextSettings = parsedPush.first
                    logLevelIndex = parsedPush.second
                        ?: runCatching { PrefsTool.prefs(SlxPrefs.PREFS_NAME).getInt(SlxPrefs.KEY_LOG_LEVEL, 0) }
                            .getOrDefault(0)
                } else {
                    val prefs = PrefsTool.prefs(SlxPrefs.PREFS_NAME)
                    val modeRaw = prefs.getString(SlxPrefs.KEY_RECOGNITION_MODE, RecognitionEngineMode.DUAL.name)
                    val mode = runCatching {
                        RecognitionEngineMode.valueOf(modeRaw ?: RecognitionEngineMode.DUAL.name)
                    }.getOrDefault(RecognitionEngineMode.DUAL)
                    nextSettings = EngineSettings(
                        privilegedCaptureEnabled = prefs.getBoolean(SlxPrefs.KEY_PRIVILEGED_CAPTURE, true),
                        hookCaptureBypassEnabled = prefs.getBoolean(SlxPrefs.KEY_HOOK_CAPTURE_BYPASS, true),
                        recognitionMode = mode,
                        auddApiKey = prefs.getString(SlxPrefs.KEY_AUDD_API_KEY, "").orEmpty(),
                        offsetCalibrationEnabled = prefs.getBoolean(SlxPrefs.KEY_OFFSET_CALIBRATION, true),
                        blacklistedPackages = SlxPrefs.decodePackageSet(
                            prefs.getString(SlxPrefs.KEY_BLACKLISTED_PACKAGES, "")
                        ),
                    )
                    logLevelIndex = prefs.getInt(SlxPrefs.KEY_LOG_LEVEL, 0)
                }
                val previousBlacklist = sCachedSettings.blacklistedPackages
                val nextBlacklist = nextSettings.blacklistedPackages
                sCachedSettings = nextSettings
                val addedBlacklist = nextBlacklist - previousBlacklist
                val removedBlacklist = previousBlacklist - nextBlacklist
                if (addedBlacklist.isNotEmpty()) {
                    sRuntime?.onPackagesBlacklisted(addedBlacklist)
                }
                if (removedBlacklist.isNotEmpty()) {
                    sRuntime?.onPackagesUnblacklisted(removedBlacklist)
                }
                val level = if (sForceDebugLog) {
                    HookConfig.LOG_D
                } else {
                    SlxPrefs.mapLogLevel(logLevelIndex)
                }
                HookConfig.setLogLevel(level)
                SlxLog.d(
                    TAG,
                    "Reloaded settings (push=${parsedPush != null}): privCap=${sCachedSettings.privilegedCaptureEnabled}" +
                        " hookBypass=${sCachedSettings.hookCaptureBypassEnabled}" +
                        " mode=${sCachedSettings.recognitionMode}" +
                        " offsetCal=${sCachedSettings.offsetCalibrationEnabled}" +
                        " blacklist=${nextBlacklist.size} logLevel=$level",
                )
            } catch (t: Throwable) {
                if (sForceDebugLog) HookConfig.setLogLevel(HookConfig.LOG_D)
                SlxLog.w(TAG, "Failed to reload remote settings", t)
            }
        }

        private fun newResultMap(method: Method): MutableMap<Any?, Any?> {
            val returnType = method.returnType
            return when {
                returnType.isAssignableFrom(ArrayMap::class.java) -> ArrayMap()
                returnType.isAssignableFrom(HashMap::class.java) -> HashMap()
                else -> throw IllegalStateException("Unsupported services map type: ${returnType.name}")
            }
        }
    }
}
