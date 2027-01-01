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

package com.hchen.superlyricx.service.plugin

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import com.hchen.hooktool.reflect.Reflect
import com.hchen.hooktool.util.prefs.PrefsTool
import com.hchen.superlyricx.plugin.api.CoreFetchQuery
import com.hchen.superlyricx.plugin.api.PluginLyricDoc
import com.hchen.superlyricx.plugin.api.ResolveResult
import com.hchen.superlyricx.plugin.api.SubmitOptions
import com.hchen.superlyricx.plugin.api.TimeoutPolicy
import com.hchen.superlyricx.plugin.api.TrackOverride
import com.hchen.superlyricx.plugin.api.TrackSnapshot
import com.hchen.superlyricx.plugin.format.AppHookPolicy
import com.hchen.superlyricx.plugin.format.InstalledPluginRecord
import com.hchen.superlyricx.plugin.ipc.PluginIpcProtocol
import com.hchen.superlyricx.plugin.ipc.PluginIpcProtocol.AppBridgeTx
import com.hchen.superlyricx.plugin.ipc.PluginIpcProtocol.CoreCallbackTx
import com.hchen.superlyricx.plugin.ipc.PluginIpcProtocol.HostServiceTx
import com.hchen.superlyricx.service.config.SlxLog
import com.hchen.superlyricx.service.core.AccessPolicy
import com.hchen.superlyricx.service.engine.UniversalLyricEngine
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure Kotlin gateway interface bridging [UniversalLyricEngine] to the plugin subsystem.
 * Easily fakeable in pure JVM unit tests.
 */
data class AppHookAutoHold(
    val pluginId: String,
    val pluginName: String,
    val priority: Int,
    val timeoutMs: Long,
    val timeoutPolicy: TimeoutPolicy,
)

interface PluginDispatchGateway {
    fun hasResolverForPackage(packageName: String): Boolean
    fun highestResolverPriorityForPackage(packageName: String): Int = Int.MAX_VALUE
    fun appHookAutoHoldForPackage(packageName: String): AppHookAutoHold? = null
    fun resolveTrack(trackEpoch: Long, snapshot: TrackSnapshot): PluginResolveOutcome
    fun notifyPlaybackState(snapshot: TrackSnapshot) {}
    fun priorityOf(pluginId: String): Int = Int.MAX_VALUE
    fun displayNameOf(pluginId: String): String = pluginId
}

data class PluginResolveOutcome(
    val result: ResolveResult,
    val pluginId: String = "",
    val pluginName: String = "",
)

/**
 * Trusted `system_server` coordinator mediating between:
 * - [UniversalLyricEngine] / `LyricRuntime` (the SOLE publisher to SuperLyricApi v3/v4)
 * - Isolated `:plugin` process (`PluginHostService`) for `RESOLVER` / `HYBRID` plugins
 * - Authorized target music apps via `super_lyric.x.plugin` Binder for `APP_HOOK` / `HYBRID` plugins
 *
 * Never executes third-party bytecode in `system_server`.
 */
class PluginCoordinator(
    private val context: Context?,
    private val engineSupplier: () -> UniversalLyricEngine?,
    private val isNativePublisher: (String) -> Boolean,
) : PluginDispatchGateway {

    @Volatile
    private var recordsById: Map<String, InstalledPluginRecord> = emptyMap()

    @Volatile
    private var enabledResolvers: List<InstalledPluginRecord> = emptyList()

    @Volatile
    private var enabledAppHooks: List<InstalledPluginRecord> = emptyList()

    @Volatile
    private var enabledAppHookPackages: Set<String> = emptySet()

    private val runtimeAutoHoldOverrides = ConcurrentHashMap<Pair<String, String>, AppHookPolicy>()

    @Volatile
    private var rawRegistryJson: String = ""

    private val hostBinderRef = AtomicReference<IBinder?>(null)
    private val bindLock = Any()

    @Volatile
    private var isBound = false

    @Volatile
    private var pendingBindLatch: CountDownLatch? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (retired) return
            hostBinderRef.set(service)
            pendingBindLatch?.countDown()
            SlxLog.i(TAG, "Connected to isolated :plugin host service")
            if (service != null) {
                pushReloadToHost(service)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            hostBinderRef.set(null)
            SlxLog.w(TAG, "Disconnected from :plugin host service")
        }

        override fun onBindingDied(name: ComponentName?) {
            hostBinderRef.set(null)
            synchronized(bindLock) { isBound = false }
            SlxLog.w(TAG, "Binding died for :plugin host service; will re-bind on demand")
        }
    }

    /** Callback Binder passed to `:plugin` so resolvers can submit results or invoke core fetcher. */
    private val coreCallbackBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (!AccessPolicy.isModuleUid(Binder.getCallingUid())) return false
            val engine = engineSupplier() ?: return false
            return when (code) {
                CoreCallbackTx.CURRENT_TRACK -> {
                    reply?.writeNoException()
                    reply?.writeString(engine.currentTrackSnapshot()?.toJsonString())
                    true
                }

                CoreCallbackTx.FETCH_CORE_ONLINE -> {
                    val pluginId = data.readString().orEmpty()
                    val query = CoreFetchQuery.fromJsonString(data.readString())
                    val result = if (query != null && isEnabledPlugin(pluginId)) {
                        engine.fetchCoreOnlineLyrics(query)
                    } else {
                        com.hchen.superlyricx.plugin.api.CoreFetchResult.Failure("invalid query or disabled plugin")
                    }
                    reply?.writeNoException()
                    reply?.writeString(result.toJsonString())
                    true
                }

                CoreCallbackTx.SUBMIT_LYRIC -> {
                    val pluginId = data.readString().orEmpty()
                    val pkg = data.readString().orEmpty()
                    val doc = PluginLyricDoc.fromJsonString(data.readString())
                    val options = SubmitOptions.fromJsonString(data.readString())
                    val ok = doc != null &&
                        isAuthorizedResolverFor(pluginId, pkg) &&
                        !isNativePublisher(pkg) &&
                        engine.onPluginSubmittedLyric(
                            packageName = pkg,
                            pluginId = pluginId,
                            pluginName = displayNameOf(pluginId),
                            priority = priorityOf(pluginId),
                            doc = doc,
                            options = options,
                        )
                    reply?.writeNoException()
                    reply?.writeInt(if (ok) 1 else 0)
                    true
                }

                CoreCallbackTx.SUBMIT_PURE_MUSIC -> {
                    val pluginId = data.readString().orEmpty()
                    val pkg = data.readString().orEmpty()
                    val title = data.readString().orEmpty()
                    val artist = data.readString().orEmpty()
                    val durationMs = data.readLong()
                    val placeholder = data.readString()
                    val ok = isAuthorizedResolverFor(pluginId, pkg) &&
                        !isNativePublisher(pkg) &&
                        engine.onPluginSubmittedPureMusic(
                            packageName = pkg,
                            pluginId = pluginId,
                            pluginName = displayNameOf(pluginId),
                            priority = priorityOf(pluginId),
                            title = title,
                            artist = artist,
                            durationMs = durationMs,
                            placeholderText = placeholder,
                        )
                    reply?.writeNoException()
                    reply?.writeInt(if (ok) 1 else 0)
                    true
                }

                CoreCallbackTx.SUBMIT_OFFSET -> {
                    val pluginId = data.readString().orEmpty()
                    val pkg = data.readString().orEmpty()
                    val offsetMs = data.readLong()
                    if (isAuthorizedResolverFor(pluginId, pkg) && !isNativePublisher(pkg)) {
                        engine.onPluginSubmittedOffset(pkg, pluginId, offsetMs)
                    }
                    reply?.writeNoException()
                    true
                }

                CoreCallbackTx.WITHDRAW_LYRIC -> {
                    val pluginId = data.readString().orEmpty()
                    val pkg = data.readString().orEmpty()
                    if (isAuthorizedResolverFor(pluginId, pkg) && !isNativePublisher(pkg)) {
                        engine.onPluginWithdrewLyric(pkg, pluginId)
                    }
                    reply?.writeNoException()
                    true
                }

                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    /**
     * Binder exposed as `super_lyric.x.plugin` ONLY to UIDs that have an enabled `APP_HOOK`/`HYBRID` plugin.
     * Never exposes SuperLyricApi v3/v4 publishing interfaces.
     */
    val appPluginBridgeBinder: Binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val callingUid = Binder.getCallingUid()
            if (!allowsPluginBridgeForUid(callingUid)) return false
            val engine = engineSupplier() ?: return false

            return when (code) {
                AppBridgeTx.CURRENT_TRACK -> {
                    val pluginId = data.readString().orEmpty()
                    val snap = if (isEnabledPlugin(pluginId)) engine.currentTrackSnapshot() else null
                    reply?.writeNoException()
                    reply?.writeString(snap?.toJsonString())
                    true
                }

                AppBridgeTx.FETCH_CORE_ONLINE -> {
                    val pluginId = data.readString().orEmpty()
                    val query = CoreFetchQuery.fromJsonString(data.readString())
                    val result = if (query != null && isEnabledPlugin(pluginId)) {
                        engine.fetchCoreOnlineLyrics(query)
                    } else {
                        com.hchen.superlyricx.plugin.api.CoreFetchResult.Failure("invalid query or disabled plugin")
                    }
                    reply?.writeNoException()
                    reply?.writeString(result.toJsonString())
                    true
                }

                AppBridgeTx.SUBMIT_LYRIC -> {
                    val pluginId = data.readString().orEmpty()
                    val pkg = data.readString().orEmpty()
                    val doc = PluginLyricDoc.fromJsonString(data.readString())
                    val options = SubmitOptions.fromJsonString(data.readString())
                    val ok = doc != null &&
                        isAuthorizedAppHookCaller(callingUid, pluginId, pkg) &&
                        !isNativePublisher(pkg) &&
                        engine.onPluginSubmittedLyric(
                            packageName = pkg,
                            pluginId = pluginId,
                            pluginName = displayNameOf(pluginId),
                            priority = priorityOf(pluginId),
                            doc = doc,
                            options = options,
                        )
                    reply?.writeNoException()
                    reply?.writeInt(if (ok) 1 else 0)
                    true
                }

                AppBridgeTx.SUBMIT_PURE_MUSIC -> {
                    val pluginId = data.readString().orEmpty()
                    val pkg = data.readString().orEmpty()
                    val title = data.readString().orEmpty()
                    val artist = data.readString().orEmpty()
                    val durationMs = data.readLong()
                    val placeholder = data.readString()
                    val ok = isAuthorizedAppHookCaller(callingUid, pluginId, pkg) &&
                        !isNativePublisher(pkg) &&
                        engine.onPluginSubmittedPureMusic(
                            packageName = pkg,
                            pluginId = pluginId,
                            pluginName = displayNameOf(pluginId),
                            priority = priorityOf(pluginId),
                            title = title,
                            artist = artist,
                            durationMs = durationMs,
                            placeholderText = placeholder,
                        )
                    reply?.writeNoException()
                    reply?.writeInt(if (ok) 1 else 0)
                    true
                }

                AppBridgeTx.SUBMIT_OFFSET -> {
                    val pluginId = data.readString().orEmpty()
                    val pkg = data.readString().orEmpty()
                    val offsetMs = data.readLong()
                    if (isAuthorizedAppHookCaller(callingUid, pluginId, pkg) && !isNativePublisher(pkg)) {
                        engine.onPluginSubmittedOffset(pkg, pluginId, offsetMs)
                    }
                    reply?.writeNoException()
                    true
                }

                AppBridgeTx.WITHDRAW_LYRIC -> {
                    val pluginId = data.readString().orEmpty()
                    val pkg = data.readString().orEmpty()
                    if (isAuthorizedAppHookCaller(callingUid, pluginId, pkg) && !isNativePublisher(pkg)) {
                        engine.onPluginWithdrewLyric(pkg, pluginId)
                    }
                    reply?.writeNoException()
                    true
                }

                AppBridgeTx.HOLD_TRACK -> {
                    val pluginId = data.readString().orEmpty()
                    val pkg = data.readString().orEmpty()
                    val timeoutMs = data.readLong()
                    val policy = runCatching {
                        TimeoutPolicy.valueOf(data.readString().orEmpty())
                    }.getOrDefault(TimeoutPolicy.FALLBACK_TO_CORE)
                    val ok = isAuthorizedAppHookCaller(callingUid, pluginId, pkg) &&
                        !isNativePublisher(pkg) &&
                        engine.onPluginHoldTrack(
                            packageName = pkg,
                            pluginId = pluginId,
                            pluginName = displayNameOf(pluginId),
                            priority = priorityOf(pluginId),
                            timeoutMs = timeoutMs,
                            timeoutPolicy = policy,
                        )
                    reply?.writeNoException()
                    reply?.writeInt(if (ok) 1 else 0)
                    true
                }

                AppBridgeTx.RELEASE_TO_CORE -> {
                    val pluginId = data.readString().orEmpty()
                    val pkg = data.readString().orEmpty()
                    val overrideTrack = TrackOverride.fromJsonString(data.readString())
                    val ok = isAuthorizedAppHookCaller(callingUid, pluginId, pkg) &&
                        !isNativePublisher(pkg) &&
                        engine.onPluginReleaseToCore(pkg, pluginId, overrideTrack)
                    reply?.writeNoException()
                    reply?.writeInt(if (ok) 1 else 0)
                    true
                }

                AppBridgeTx.SET_AUTO_HOLD_POLICY -> {
                    val pluginId = data.readString().orEmpty()
                    val pkg = data.readString().orEmpty()
                    val enabled = data.readInt() == 1
                    val timeoutMs = data.readLong().coerceIn(300L, 30_000L)
                    val policy = runCatching {
                        TimeoutPolicy.valueOf(data.readString().orEmpty())
                    }.getOrDefault(TimeoutPolicy.FALLBACK_TO_CORE)
                    val ok = isAuthorizedAppHookCaller(callingUid, pluginId, pkg)
                    if (ok) {
                        runtimeAutoHoldOverrides[pluginId to pkg] = AppHookPolicy(
                            holdOnTrackSwitch = enabled,
                            holdTimeoutMs = timeoutMs,
                            timeoutPolicy = policy,
                        )
                        SlxLog.d(
                            TAG,
                            "Updated APP_HOOK auto-hold for $pluginId/$pkg: enabled=$enabled timeout=${timeoutMs}ms policy=$policy",
                        )
                    }
                    reply?.writeNoException()
                    reply?.writeInt(if (ok) 1 else 0)
                    true
                }

                AppBridgeTx.SEND_TO_RESOLVER -> {
                    val pluginId = data.readString().orEmpty()
                    val pkg = data.readString().orEmpty()
                    val action = data.readString().orEmpty()
                    val payload = data.readString().orEmpty()
                    val ok = action.isNotBlank() &&
                        payload.length <= PluginIpcProtocol.MAX_IPC_JSON_BYTES &&
                        isAuthorizedHybridCaller(callingUid, pluginId, pkg) &&
                        !isNativePublisher(pkg) &&
                        dispatchAppHookMessageToResolver(pluginId, pkg, action, payload)
                    reply?.writeNoException()
                    reply?.writeInt(if (ok) 1 else 0)
                    true
                }

                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    fun reloadRegistry() {
        val json = runCatching {
            PrefsTool.prefs(PluginIpcProtocol.PLUGIN_PREFS_NAME)
                .getString(PluginIpcProtocol.KEY_INSTALLED_REGISTRY_JSON, "")
                .orEmpty()
        }.getOrDefault("")
        applyRegistryJson(json)
    }

    fun applyRegistryJson(json: String) {
        rawRegistryJson = json
        val all = InstalledPluginRecord.decodeList(json)
        val byId = LinkedHashMap<String, InstalledPluginRecord>(all.size)
        val resolvers = ArrayList<InstalledPluginRecord>()
        val appHooks = ArrayList<InstalledPluginRecord>()
        val hookPkgs = HashSet<String>()
        val activeHookIds = HashSet<String>()

        for (rec in all) {
            byId[rec.manifest.id] = rec
            if (!rec.enabled) continue
            if (rec.manifest.supportsResolver) resolvers.add(rec)
            if (rec.manifest.supportsAppHook) {
                appHooks.add(rec)
                activeHookIds.add(rec.manifest.id)
                for (pkg in rec.manifest.targetPackages) {
                    if (pkg != "*") hookPkgs.add(pkg)
                }
            }
        }
        resolvers.sortBy { it.priority }
        appHooks.sortBy { it.priority }
        runtimeAutoHoldOverrides.keys.retainAll { (pluginId, _) -> pluginId in activeHookIds }
        recordsById = byId
        enabledResolvers = resolvers
        enabledAppHooks = appHooks
        enabledAppHookPackages = hookPkgs

        SlxLog.i(
            TAG,
            "Reloaded plugin registry: total=${all.size} resolvers=${resolvers.size} appHookPkgs=$hookPkgs",
        )

        val currentBinder = hostBinderRef.get()
        if (resolvers.isEmpty()) {
            unbindHostIfNeeded()
        } else if (currentBinder != null && currentBinder.isBinderAlive) {
            pushReloadToHost(currentBinder)
        } else {
            ensureHostBound(waitMs = 0L)
        }
    }

    fun allowsPluginBridgeForUid(uid: Int): Boolean {
        if (uid <= 0) return false
        if (AccessPolicy.isModuleUid(uid)) return true
        val hookPkgs = enabledAppHookPackages
        if (hookPkgs.isEmpty()) return false
        val ctx = context ?: return false
        val pkgs = runCatching { ctx.packageManager.getPackagesForUid(uid) }.getOrNull() ?: return false
        return pkgs.any { it in hookPkgs }
    }

    override fun hasResolverForPackage(packageName: String): Boolean {
        val resolvers = enabledResolvers
        if (resolvers.isEmpty()) return false
        return resolvers.any { it.manifest.matchesPackage(packageName) }
    }

    override fun highestResolverPriorityForPackage(packageName: String): Int {
        val resolvers = enabledResolvers
        for (rec in resolvers) {
            if (rec.manifest.matchesPackage(packageName)) return rec.priority
        }
        return Int.MAX_VALUE
    }

    override fun appHookAutoHoldForPackage(packageName: String): AppHookAutoHold? {
        val hooks = enabledAppHooks
        if (hooks.isEmpty()) return null
        for (rec in hooks) {
            if (!rec.manifest.targetPackages.contains(packageName)) continue
            val policy = runtimeAutoHoldOverrides[rec.manifest.id to packageName]
                ?: rec.manifest.appHookPolicy
                ?: continue
            if (policy.holdOnTrackSwitch) {
                return AppHookAutoHold(
                    pluginId = rec.manifest.id,
                    pluginName = rec.manifest.name,
                    priority = rec.priority,
                    timeoutMs = policy.holdTimeoutMs.coerceIn(300L, 30_000L),
                    timeoutPolicy = policy.timeoutPolicy,
                )
            }
        }
        return null
    }

    override fun priorityOf(pluginId: String): Int =
        recordsById[pluginId]?.priority ?: Int.MAX_VALUE

    override fun displayNameOf(pluginId: String): String =
        recordsById[pluginId]?.manifest?.name ?: pluginId

    override fun resolveTrack(trackEpoch: Long, snapshot: TrackSnapshot): PluginResolveOutcome {
        if (!hasResolverForPackage(snapshot.packageName)) {
            return PluginResolveOutcome(ResolveResult.Proceed())
        }
        val binder = ensureHostBound(waitMs = 2_000L)
            ?: return PluginResolveOutcome(ResolveResult.Proceed())
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeLong(trackEpoch)
            data.writeString(snapshot.toJsonString())
            data.writeStrongBinder(coreCallbackBinder)
            if (!binder.transact(HostServiceTx.RESOLVE_TRACK, data, reply, 0)) {
                return PluginResolveOutcome(ResolveResult.Proceed())
            }
            reply.readException()
            val result = ResolveResult.fromJsonString(reply.readString())
            val winId = reply.readString().orEmpty()
            val winName = reply.readString().orEmpty()
            PluginResolveOutcome(result = result, pluginId = winId, pluginName = winName)
        } catch (t: Throwable) {
            SlxLog.w(TAG, "PluginHostService RESOLVE_TRACK failed", t)
            PluginResolveOutcome(ResolveResult.Proceed())
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    override fun notifyPlaybackState(snapshot: TrackSnapshot) {
        if (!hasResolverForPackage(snapshot.packageName)) return
        val binder = hostBinderRef.get() ?: return
        if (!binder.isBinderAlive) return
        val data = Parcel.obtain()
        try {
            data.writeString(snapshot.toJsonString())
            binder.transact(HostServiceTx.NOTIFY_PLAYBACK, data, null, IBinder.FLAG_ONEWAY)
        } catch (_: Throwable) {
        } finally {
            data.recycle()
        }
    }

    private fun dispatchAppHookMessageToResolver(
        pluginId: String,
        packageName: String,
        action: String,
        payload: String,
    ): Boolean {
        val binder = ensureHostBound(waitMs = 2_000L) ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeString(pluginId)
            data.writeString(packageName)
            data.writeString(action)
            data.writeString(payload)
            data.writeStrongBinder(coreCallbackBinder)
            if (!binder.transact(HostServiceTx.DISPATCH_APP_HOOK_MESSAGE, data, reply, 0)) {
                return false
            }
            reply.readException()
            reply.readInt() == 1
        } catch (t: Throwable) {
            SlxLog.w(TAG, "PluginHostService DISPATCH_APP_HOOK_MESSAGE failed for $pluginId", t)
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun getRuntimeStatesJson(): String {
        val binder = hostBinderRef.get()
        if (binder == null || !binder.isBinderAlive) return "[]"
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            if (!binder.transact(HostServiceTx.GET_RUNTIME_STATES, data, reply, 0)) return "[]"
            reply.readException()
            reply.readString().orEmpty().ifBlank { "[]" }
        } catch (_: Throwable) {
            "[]"
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    @Volatile private var retired = false

    fun closeForReload() {
        retired = true
        pendingBindLatch?.countDown()
        unbindHostIfNeeded()
    }

    private fun ensureHostBound(waitMs: Long): IBinder? {
        val existing = hostBinderRef.get()
        if (existing != null && existing.isBinderAlive) return existing
        val ctx = context ?: return null
        if (!isUserUnlocked(ctx)) return null

        val latch: CountDownLatch
        synchronized(bindLock) {
            if (retired) return null
            val again = hostBinderRef.get()
            if (again != null && again.isBinderAlive) return again
            latch = pendingBindLatch?.takeIf { it.count > 0 } ?: CountDownLatch(1).also {
                pendingBindLatch = it
            }
            if (!isBound) {
                val intent = Intent().setComponent(
                    ComponentName(
                        PluginIpcProtocol.MODULE_PACKAGE,
                        PluginIpcProtocol.PLUGIN_HOST_SERVICE_CLASS,
                    )
                )
                isBound = bindServiceAsCurrentUser(ctx, intent, serviceConnection)
                if (!isBound) {
                    SlxLog.w(TAG, "Failed to bind isolated :plugin host service")
                    return null
                }
            }
        }
        if (waitMs > 0L) {
            try {
                latch.await(waitMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
        }
        return hostBinderRef.get()?.takeIf { it.isBinderAlive }
    }

    private fun unbindHostIfNeeded() {
        val ctx = context ?: return
        synchronized(bindLock) {
            if (!isBound) return
            try {
                ctx.unbindService(serviceConnection)
            } catch (_: Throwable) {
            }
            isBound = false
            hostBinderRef.set(null)
        }
    }

    private fun pushReloadToHost(binder: IBinder) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeString(rawRegistryJson)
            data.writeInt(resolveHostVersionCode())
            binder.transact(HostServiceTx.RELOAD_PLUGINS, data, reply, 0)
            reply.readException()
        } catch (t: Throwable) {
            SlxLog.w(TAG, "Failed to push plugin reload to :plugin host", t)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun resolveHostVersionCode(): Int {
        val ctx = context ?: return 100
        return runCatching {
            ctx.packageManager.getPackageInfo(PluginIpcProtocol.MODULE_PACKAGE, 0).longVersionCode.toInt()
        }.getOrDefault(100)
    }

    private fun isEnabledPlugin(pluginId: String): Boolean =
        recordsById[pluginId]?.enabled == true

    private fun isAuthorizedResolverFor(pluginId: String, packageName: String): Boolean {
        val rec = recordsById[pluginId] ?: return false
        return rec.enabled && rec.manifest.supportsResolver && rec.manifest.matchesPackage(packageName)
    }

    private fun isAuthorizedAppHookCaller(callingUid: Int, pluginId: String, packageName: String): Boolean {
        val rec = recordsById[pluginId] ?: return false
        if (!rec.enabled || !rec.manifest.supportsAppHook) return false
        if (!rec.manifest.targetPackages.contains(packageName)) return false
        if (AccessPolicy.isModuleUid(callingUid)) return true
        val ctx = context ?: return false
        val pkgs = runCatching { ctx.packageManager.getPackagesForUid(callingUid) }.getOrNull() ?: return false
        return pkgs.contains(packageName)
    }

    private fun isAuthorizedHybridCaller(callingUid: Int, pluginId: String, packageName: String): Boolean {
        val rec = recordsById[pluginId] ?: return false
        if (!rec.manifest.supportsResolver) return false
        return isAuthorizedAppHookCaller(callingUid, pluginId, packageName)
    }

    private fun isUserUnlocked(ctx: Context): Boolean = runCatching {
        val um = ctx.getSystemService(UserManager::class.java)
        um == null || um.isUserUnlocked
    }.getOrDefault(true)

    private fun bindServiceAsCurrentUser(
        ctx: Context,
        intent: Intent,
        conn: ServiceConnection,
    ): Boolean {
        val currentHandle = Reflect.getStaticObjectFieldIfExists(UserHandle::class.java, "CURRENT") as? UserHandle
        if (currentHandle != null) {
            val invoked = runCatching {
                val method = Context::class.java.getMethod(
                    "bindServiceAsUser",
                    Intent::class.java,
                    ServiceConnection::class.java,
                    Int::class.javaPrimitiveType,
                    UserHandle::class.java,
                )
                method.invoke(ctx, intent, conn, Context.BIND_AUTO_CREATE, currentHandle) as? Boolean
            }.getOrNull()
            if (invoked != null) return invoked
        }
        return runCatching { ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "SLX-PluginCoord"
    }
}
