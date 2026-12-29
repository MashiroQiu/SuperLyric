/*
 * This file is part of SuperLyric. Licensed under the GNU General Public License, version 3.
 * Copyright (C) 2026 HChenX
 */
package com.hchen.superlyric.lyricon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.hchen.hooktool.log.XposedLog
import androidx.core.content.ContextCompat
import com.hchen.superlyric.BuildConfig
import com.hchen.superlyric.core.AccessPolicy
import com.hchen.superlyric.core.SystemUiServiceRequest
import com.hchen.superlyric.reload.ReloadResources
import com.hchen.superlyric.reload.ProviderWorkers
import com.hchen.superlyric.reload.SdkWorkers
import com.hchen.superlyricapi.LyricListener
import com.hchen.superlyricapi.LyricView
import com.hchen.superlyricapi.Receiver
import com.hchen.superlyricapi.SuperLyric
import com.hchen.superlyricapi.model.Stop
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.provider.LyriconFactory
import io.github.proify.lyricon.provider.LyriconProvider
import io.github.proify.lyricon.provider.ConnectionListener
import java.util.concurrent.Executors

/** All view/provider state is main-thread-owned; Binder registration runs off the UI thread. */
// Only applicationContext is retained, and close releases it when the module generation retires.
@android.annotation.SuppressLint("StaticFieldLeak")
object LyriconBridge {
    private const val TAG = "SuperLyric-Lyricon"
    private const val CENTRAL_BOOT = "io.github.proify.lyricon.lyric.bridge.CENTRAL_BOOT_COMPLETED"
    const val SERVICE_READY = "com.hchen.superlyric.SERVICE_READY"
    internal var handler = Handler(Looper.getMainLooper())
    internal var providerFactory: (Context, String) -> LyriconProvider = { context, packageName ->
        LyriconFactory.createProvider(
            context,
            providerPackageName = BuildConfig.APPLICATION_ID,
            playerPackageName = packageName,
            processName = null
        )
    }
    private val worker = ReloadResources.own(Executors.newSingleThreadExecutor())
    @Volatile private var retiring = false
    @Volatile private var screenOn = false
    private var app: Context? = null
    private var broadcastRegistered = false
    private var provider: LyriconProvider? = null
    private var publisher: String? = null
    private var cachedSong: Song? = null
    private var cachedLyric: com.hchen.superlyricapi.model.Lyric? = null
    private var lastPlayback: PlaybackState? = null
    private var retryCount = 0
    private var providerRetryCount = 0
    private var inputVersion = 0L
    private var registrationId = 0L
    private var manager: MediaSessionManager? = null
    private var observingSessions = false
    private var controller: MediaController? = null
    private var callback: MediaController.Callback? = null
    private val retry = Runnable { register() }
    private val providerRetry = Runnable { if (screenOn) provider?.register() }
    private val connectionListener = object : ConnectionListener {
        override fun onConnected(provider: LyriconProvider) = connected(provider)
        override fun onReconnected(provider: LyriconProvider) = connected(provider)
        override fun onDisconnected(provider: LyriconProvider) = reconnect(provider)
        override fun onConnectTimeout(provider: LyriconProvider) = reconnect(provider)
    }

    private fun connected(source: LyriconProvider) { handler.post { safely {
        if (source !== provider) return@safely
        handler.removeCallbacks(providerRetry)
        providerRetryCount = 0
        bindController()
        cachedSong?.let { song ->
            source.player.setSong(song)
            source.player.setDisplayTranslation(true)
        }
        val livePlayback = controller?.takeIf { it.packageName == publisher }?.playbackState ?: lastPlayback
        if (screenOn) livePlayback?.let { source.player.setPlaybackState(it) }
        else source.player.setPlaybackState(false)
        XposedLog.logI(TAG, "Output connected: $publisher")
    } } }

    private fun reconnect(source: LyriconProvider) { handler.post { safely {
        if (source !== provider || !screenOn) return@safely
        handler.removeCallbacks(providerRetry)
        handler.postDelayed(providerRetry, retryDelay(providerRetryCount++))
        XposedLog.logW(TAG, "Output reconnect scheduled: $publisher")
    } } }
    private val listener = object : LyricListener {
        override fun onLyric(view: LyricView) { if (retiring) return; handler.post { safely {
            inputVersion++
            if (screenOn) receive(view)
        } } }
        override fun onStop(stop: Stop) { if (retiring) return; handler.post { safely {
            inputVersion++
            if (stop.publisher == null || stop.publisher == publisher) {
                clearSong()
            }
        } } }
    }
    private val sessions = MediaSessionManager.OnActiveSessionsChangedListener { safely {
        bindController()
        if (retryCount > 0) register()
    } }
    private val broadcasts = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { safely {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    registrationId++
                    handler.removeCallbacks(retry)
                    handler.removeCallbacks(providerRetry)
                    provider?.player?.setPlaybackState(false)
                    unbindController()
                    stopObservingSessions()
                    worker.execute { runCatching { SuperLyric.receiver().unregister(listener) }
                        .onFailure { XposedLog.logW(TAG, "Receiver detach failed", it) } }
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    retryCount = 0
                    providerRetryCount = 0
                    register()
                    observeSessions()
                    if (cachedLyric != null) bindController()
                    provider?.register()
                }
                CENTRAL_BOOT -> {
                    val song = cachedSong
                    val lyric = cachedLyric
                    val playerPackage = publisher
                    val playback = lastPlayback
                    if (song != null && playerPackage != null) {
                        releaseProvider()
                        createProvider(playerPackage)
                        cachedLyric = lyric
                        cachedSong = song
                        lastPlayback = playback
                        provider?.player?.setSong(song)
                        provider?.player?.setDisplayTranslation(true)
                        bindController()
                        if (screenOn) {
                            val live = controller?.takeIf { it.packageName == playerPackage }?.playbackState ?: playback
                            live?.let { provider?.player?.setPlaybackState(it) }
                        } else {
                            provider?.player?.setPlaybackState(false)
                        }
                    }
                    if (screenOn) register()
                }
                SERVICE_READY, Intent.ACTION_USER_UNLOCKED -> if (screenOn) {
                    worker.execute { runCatching {
                        SuperLyric.receiver().unregister(listener)
                        SdkWorkers.resetTransport()
                    }
                        .onFailure { XposedLog.logW(TAG, "Transport reset failed", it) } }
                    retryCount = 0; register()
                }
            }
        } }
    }

    @JvmStatic fun start(context: Context) { handler.post { safely {
        if (app != null) return@safely
        val application = context.applicationContext ?: context
        manager = application.getSystemService(MediaSessionManager::class.java)
        screenOn = application.getSystemService(PowerManager::class.java)?.isInteractive != false
        ContextCompat.registerReceiver(application, broadcasts, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
            addAction(CENTRAL_BOOT); addAction(SERVICE_READY)
            addAction(Intent.ACTION_USER_UNLOCKED)
        }, ContextCompat.RECEIVER_EXPORTED)
        app = application
        broadcastRegistered = true
        XposedLog.logI(TAG, "SystemUI bridge started (interactive=$screenOn)")
        if (screenOn) {
            register()
            observeSessions()
        }
    } } }

    private fun observeSessions() {
        val media = manager ?: return
        if (observingSessions) return
        try {
            media.addOnActiveSessionsChangedListener(sessions, null, handler)
            observingSessions = true
        } catch (error: SecurityException) {
            XposedLog.logW(TAG, "SystemUI media sessions unavailable; using the service clock", error)
            manager = null
        }
    }

    private fun stopObservingSessions() {
        if (!observingSessions) return
        observingSessions = false
        manager?.removeOnActiveSessionsChangedListener(sessions)
    }

    private fun requestService(id: Long) {
        val context = app ?: return
        val request = Intent(SystemUiServiceRequest.ACTION).apply {
            setPackage("android")
            addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
        }
        context.sendOrderedBroadcast(request, null, object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) { safely {
                if (!screenOn || registrationId != id) return@safely
                val endpoint = getResultExtras(false)?.getBinder(AccessPolicy.V4_SERVICE) ?: return@safely
                register(endpoint)
            } }
        }, handler, 0, null, null)
    }

    private fun register(endpoint: IBinder? = null) {
        handler.removeCallbacks(retry)
        if (retiring || !screenOn) return
        val id = ++registrationId
        val version = inputVersion
        worker.execute {
            if (endpoint != null) {
                runCatching { SdkWorkers.recoverTransport(endpoint) }
                    .onFailure { XposedLog.logW(TAG, "Service recovery failed", it) }
            }
            val result = runCatching { SuperLyric.receiver().register(listener) }
                .onFailure { XposedLog.logW(TAG, "SuperLyric subscription failed", it) }.getOrNull()
            val registered = result == Receiver.RegisterResult.OK
            val snapshot = if (registered) runCatching { SuperLyric.receiver().latest() } else null
            handler.post { safely {
                if (!screenOn || registrationId != id) return@safely
                if (registered) {
                    if (retryCount > 0) XposedLog.logI(TAG, "SuperLyric input reconnected")
                    retryCount = 0
                    if (inputVersion == version) {
                        snapshot?.onSuccess { latest ->
                            if (latest != null) receive(latest) else clearSong()
                        }?.onFailure { XposedLog.logW(TAG, "Failed to read the current lyric", it) }
                    }
                } else {
                    handler.postDelayed(retry, retryDelay(retryCount++))
                    if (retryCount == 1 || retryCount == 6) {
                        XposedLog.logW(TAG, "SuperLyric input unavailable ($result); retry scheduled")
                    }
                    if (result == Receiver.RegisterResult.SERVICE_UNAVAILABLE && endpoint == null) {
                        requestService(id)
                    }
                }
            } }
        }
    }

    private fun createProvider(packageName: String) {
        val context = app ?: return
        provider = providerFactory(context, packageName).also {
            ProviderWorkers.track(it)
            // Registration completes asynchronously; replay cached song and native clock on connect.
            it.autoSync = true
            it.service.addConnectionListener(connectionListener)
            it.register()
        }
        publisher = packageName
    }

    private fun receive(view: LyricView) {
        val packageName = view.publisher?.takeIf { it.isNotBlank() } ?: return
        if (publisher != packageName || provider == null) {
            releaseProvider()
            createProvider(packageName)
        }
        val player = provider?.player ?: return
        // STATE frames reuse the same Lyric instance; do not rebuild layouts on every line/state.
        if (cachedLyric !== view.lyric) {
            cachedLyric = view.lyric
            cachedSong = LyriconSongMapper.song(view.lyric)
            player.setSong(cachedSong)
            player.setDisplayTranslation(true)
        }
        bindController()
        val native = controller?.takeIf { it.packageName == packageName }?.playbackState
        selectPlaybackState(
            native = native,
            viewState = view.state?.name,
            viewPosition = view.position,
            viewSpeed = view.speed,
            nowElapsedRealtime = SystemClock.elapsedRealtime()
        )?.let(::syncPlayback)
    }

    private fun unbindController() {
        callback?.let { controller?.unregisterCallback(it) }
        callback = null
        controller = null
    }

    private fun bindController() {
        if (!screenOn || cachedLyric == null || !observingSessions) return
        val candidates = manager?.getActiveSessions(null).orEmpty().filter { it.packageName == publisher }
        val next = candidates
            .filter { isPlayingLike(it.playbackState?.state ?: PlaybackState.STATE_NONE) }
            .maxByOrNull { it.playbackState?.lastPositionUpdateTime ?: Long.MIN_VALUE }
            ?: candidates.maxByOrNull { it.playbackState?.lastPositionUpdateTime ?: Long.MIN_VALUE }
        if (next?.sessionToken == controller?.sessionToken) return
        unbindController()
        controller = next
        callback = next?.let { bound -> object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) { safely {
                if (controller === bound && screenOn && state != null) {
                    if (!isPlayingLike(state.state)) {
                        bindController()
                        if (controller !== bound) return@safely
                    }
                    syncPlayback(state)
                }
            } }
            override fun onSessionDestroyed() { safely {
                if (controller === bound) {
                    provider?.player?.setPlaybackState(false)
                    unbindController(); bindController()
                }
            } }
        } }
        callback?.let { next?.registerCallback(it, handler) }
        next?.playbackState?.let(::syncPlayback)
    }

    private fun syncPlayback(state: PlaybackState) {
        if (cachedLyric == null) return
        lastPlayback = state
        if (screenOn) provider?.player?.setPlaybackState(state)
    }

    private fun clearSong() {
        unbindController()
        if (cachedLyric == null && cachedSong == null) return
        cachedSong = null
        cachedLyric = null
        lastPlayback = null
        provider?.player?.setPlaybackState(false)
        provider?.player?.setSong(null)
    }

    private fun releaseProvider() {
        unbindController()
        handler.removeCallbacks(providerRetry)
        providerRetryCount = 0
        provider?.let { previous ->
            previous.service.removeConnectionListener(connectionListener)
            runCatching {
                previous.player.setPlaybackState(false)
                previous.player.setSong(null)
            }.onFailure { XposedLog.logW(TAG, "Failed to clear the previous Lyricon player", it) }
            previous.destroy()
            ProviderWorkers.release(previous)
        }
        provider = null
        publisher = null
        cachedSong = null
        cachedLyric = null
        lastPlayback = null
    }

    @JvmStatic fun close() {
        retiring = true
        ReloadResources.onMain {
            handler.removeCallbacksAndMessages(null)
            if (broadcastRegistered) app?.unregisterReceiver(broadcasts)
            broadcastRegistered = false
            stopObservingSessions()
            releaseProvider()
            ProviderWorkers.unregisterBootReceiver(app)
            app = null
            null
        }
        ReloadResources.stop(worker)
        SuperLyric.receiver().unregister(listener)
    }

    private inline fun safely(action: () -> Unit) {
        if (retiring) return
        try { action() } catch (error: Exception) { XposedLog.logE(TAG, "Bridge operation failed", error) }
    }

    internal fun isPlayingLike(state: Int): Boolean = when (state) {
        PlaybackState.STATE_PLAYING,
        PlaybackState.STATE_FAST_FORWARDING,
        PlaybackState.STATE_REWINDING,
        PlaybackState.STATE_SKIPPING_TO_NEXT,
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS -> true
        else -> false
    }

    internal fun selectPlaybackState(
        native: PlaybackState?,
        viewState: String?,
        viewPosition: Long,
        viewSpeed: Float,
        nowElapsedRealtime: Long
    ): PlaybackState? {
        if (native != null && isPlayingLike(native.state)) return native
        val safeSpeed = if (viewSpeed > 0f) viewSpeed else 1f
        val safePosition = viewPosition.coerceAtLeast(0L)
        if (viewState == "PLAYING") {
            return PlaybackState.Builder()
                .setState(PlaybackState.STATE_PLAYING, safePosition, safeSpeed, nowElapsedRealtime)
                .build()
        }
        if (native != null && native.state != PlaybackState.STATE_NONE) return native
        val mappedState = when (viewState) {
            "PLAYING" -> PlaybackState.STATE_PLAYING
            "PAUSED" -> PlaybackState.STATE_PAUSED
            "BUFFERING" -> PlaybackState.STATE_BUFFERING
            "STOPPED" -> PlaybackState.STATE_STOPPED
            "ERROR" -> PlaybackState.STATE_ERROR
            else -> null
        } ?: return null
        return PlaybackState.Builder()
            .setState(mappedState, safePosition, safeSpeed, nowElapsedRealtime)
            .build()
    }

    internal fun retryDelay(attempt: Int): Long = 1_000L shl attempt.coerceIn(0, 5)
}
