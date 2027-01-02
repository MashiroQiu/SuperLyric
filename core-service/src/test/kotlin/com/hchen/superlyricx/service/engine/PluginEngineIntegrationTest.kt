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

package com.hchen.superlyricx.service.engine

import com.hchen.superlyricx.kernel.catalog.LyricCatalog
import com.hchen.superlyricx.kernel.identity.TrackIdentity
import com.hchen.superlyricx.kernel.metadata.MediaSnapshot
import com.hchen.superlyricx.kernel.model.LyricDoc
import com.hchen.superlyricx.kernel.model.LyricLine
import com.hchen.superlyricx.kernel.outcome.LyricOutcome
import com.hchen.superlyricx.network.cache.LyricCacheStore
import com.hchen.superlyricx.network.lyric.MultiSourceLyricFetcher
import com.hchen.superlyricx.network.lyric.OnlineLyricProvider
import com.hchen.superlyricx.network.recognition.RecognitionOrchestrator
import com.hchen.superlyricx.plugin.api.CoreFetchQuery
import com.hchen.superlyricx.plugin.api.CoreFetchResult
import com.hchen.superlyricx.plugin.api.PluginLyricDoc
import com.hchen.superlyricx.plugin.api.PluginLyricLine
import com.hchen.superlyricx.plugin.api.ResolveResult
import com.hchen.superlyricx.plugin.api.SubmitOptions
import com.hchen.superlyricx.plugin.api.TimeoutPolicy
import com.hchen.superlyricx.plugin.api.TrackOverride
import com.hchen.superlyricx.plugin.api.TrackSnapshot
import com.hchen.superlyricx.service.config.EngineLyricSource
import com.hchen.superlyricx.service.config.EngineResolutionState
import com.hchen.superlyricx.service.config.EngineSettings
import com.hchen.superlyricx.service.config.EngineStatusSnapshot
import com.hchen.superlyricx.service.plugin.AppHookAutoHold
import com.hchen.superlyricx.service.plugin.PluginDispatchGateway
import com.hchen.superlyricx.service.plugin.PluginResolveOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PluginEngineIntegrationTest {

    private class DirectExecutor : AbstractExecutorService() {
        override fun shutdown() = Unit
        override fun shutdownNow(): List<Runnable> = emptyList()
        override fun isShutdown(): Boolean = false
        override fun isTerminated(): Boolean = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
        override fun execute(command: Runnable) = command.run()
    }

    private class CountingOnlineProvider(
        private val docToReturn: LyricDoc,
    ) : OnlineLyricProvider {
        override val name: String = "FakeOnline"
        override val catalog: LyricCatalog = LyricCatalog.QQ
        val calls = AtomicInteger(0)
        var lastQueryTitle: String = ""

        override fun fetch(identity: TrackIdentity, cache: LyricCacheStore?): LyricOutcome {
            calls.incrementAndGet()
            lastQueryTitle = identity.title
            return LyricOutcome.Success(docToReturn)
        }
    }

    private fun coreDoc(title: String = "Core Song") = LyricDoc(
        lines = listOf(LyricLine(0L, 4_000L, "Core lyric line")),
        title = title,
        artist = "Core Artist",
        durationMs = 180_000L,
    )

    private fun pluginDoc(title: String = "Apple Song") = PluginLyricDoc(
        lines = listOf(PluginLyricLine(0L, 4_000L, "Apple TTML word line")),
        title = title,
        artist = "Apple Artist",
        durationMs = 180_000L,
    )

    @Test
    fun exclusivePluginPreventsCoreOnlineFetch() {
        val online = CountingOnlineProvider(coreDoc())
        val resolved = ArrayList<Pair<LyricDoc, EngineLyricSource>>()
        val gateway = object : PluginDispatchGateway {
            override fun hasResolverForPackage(packageName: String) = packageName == "com.apple.android.music"
            override fun priorityOf(pluginId: String) = 10
            override fun resolveTrack(trackEpoch: Long, snapshot: TrackSnapshot) = PluginResolveOutcome(
                result = ResolveResult.Handled(
                    doc = pluginDoc(),
                    options = SubmitOptions(offsetMs = -120L, sourceLabel = "Apple TTML"),
                ),
                pluginId = "com.demo.apple",
                pluginName = "Apple TTML",
            )
        }
        val engine = buildEngine(online, gateway, resolved)

        engine.onMediaSnapshot(
            MediaSnapshot(
                packageName = "com.apple.android.music",
                title = "Apple Song",
                artist = "Apple Artist",
                durationMs = 180_000L,
                timestampMs = 1_000L,
            )
        )

        assertEquals(0, online.calls.get())
        assertEquals(1, resolved.size)
        assertEquals(EngineLyricSource.PLUGIN, resolved[0].second)
        assertEquals("Apple TTML word line", resolved[0].first.lines[0].text)
        assertEquals("com.demo.apple", engine.currentStatus().pluginId)
        assertEquals("Apple TTML", engine.currentStatus().pluginName)
    }

    @Test
    fun pluginProceedWithTrackOverrideFallsBackToCoreWithCleanedMetadata() {
        val online = CountingOnlineProvider(coreDoc("Clean Title"))
        val resolved = ArrayList<Pair<LyricDoc, EngineLyricSource>>()
        val gateway = object : PluginDispatchGateway {
            override fun hasResolverForPackage(packageName: String) = true
            override fun resolveTrack(trackEpoch: Long, snapshot: TrackSnapshot) = PluginResolveOutcome(
                result = ResolveResult.Proceed(
                    overrideTrack = TrackOverride(title = "Clean Title", artist = "Clean Artist"),
                ),
            )
        }
        val engine = buildEngine(online, gateway, resolved)

        engine.onMediaSnapshot(
            MediaSnapshot(
                packageName = "com.spotify.music",
                title = "Noisy [Official Video]",
                artist = "Artist",
                durationMs = 200_000L,
                timestampMs = 1_000L,
            )
        )

        assertEquals(1, online.calls.get())
        assertEquals("Clean Title", online.lastQueryTitle)
        assertEquals(1, resolved.size)
        assertEquals(EngineLyricSource.METADATA_ONLINE, resolved[0].second)
    }

    @Test
    fun priorityArbitrationBlocksLowerPriorityPluginAndNativePublisherBlocksAllPlugins() {
        val online = CountingOnlineProvider(coreDoc())
        val resolved = ArrayList<Pair<LyricDoc, EngineLyricSource>>()
        var nativePkg: String? = null
        val engine = buildEngine(online, gateway = null, resolved = resolved, isNative = { it == nativePkg })

        engine.onMediaSnapshot(
            MediaSnapshot(
                packageName = "com.apple.android.music",
                title = "Song A",
                artist = "Artist",
                durationMs = 180_000L,
                timestampMs = 1_000L,
            )
        )

        // Higher-priority plugin (priority=10) wins
        assertTrue(
            engine.onPluginSubmittedLyric(
                packageName = "com.apple.android.music",
                pluginId = "com.p.high",
                pluginName = "High",
                priority = 10,
                doc = pluginDoc("High Doc"),
                options = SubmitOptions(),
            )
        )
        // Lower-priority plugin (priority=50) is rejected on the same track
        assertFalse(
            engine.onPluginSubmittedLyric(
                packageName = "com.apple.android.music",
                pluginId = "com.p.low",
                pluginName = "Low",
                priority = 50,
                doc = pluginDoc("Low Doc"),
                options = SubmitOptions(),
            )
        )
        assertEquals("com.p.high", engine.currentStatus().pluginId)

        // Native SuperLyricApi publisher strictly overrides & blocks all plugin submissions
        nativePkg = "com.native.player"
        assertFalse(
            engine.onPluginSubmittedLyric(
                packageName = "com.native.player",
                pluginId = "com.p.high",
                pluginName = "High",
                priority = 1,
                doc = pluginDoc("Hijack"),
                options = SubmitOptions(),
            )
        )
    }

    @Test
    fun holdTimeoutFallsBackToCoreAutomatically() {
        val online = CountingOnlineProvider(coreDoc("Fallback Song"))
        val resolved = ArrayList<Pair<LyricDoc, EngineLyricSource>>()
        val gateway = object : PluginDispatchGateway {
            override fun hasResolverForPackage(packageName: String) = true
            override fun priorityOf(pluginId: String) = 5
            override fun resolveTrack(trackEpoch: Long, snapshot: TrackSnapshot) = PluginResolveOutcome(
                result = ResolveResult.Hold(timeoutMs = 350L, timeoutPolicy = TimeoutPolicy.FALLBACK_TO_CORE),
                pluginId = "com.demo.hold",
                pluginName = "HoldPlugin",
            )
        }
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val engine = buildEngine(online, gateway, resolved, holdScheduler = scheduler)
            engine.onMediaSnapshot(
                MediaSnapshot(
                    packageName = "com.apple.android.music",
                    title = "Fallback Song",
                    artist = "Artist",
                    durationMs = 180_000L,
                    timestampMs = 1_000L,
                )
            )
            assertEquals(EngineResolutionState.PLUGIN_HOLDING, engine.currentStatus().resolutionState)
            assertEquals(0, online.calls.get())

            // Wait for hold timeout -> automatic core fallback
            Thread.sleep(550L)
            assertEquals(1, online.calls.get())
            assertEquals(1, resolved.size)
            assertEquals(EngineLyricSource.METADATA_ONLINE, resolved[0].second)
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun pluginCanInvokeCoreOnlineFetcherOnDemand() {
        val online = CountingOnlineProvider(coreDoc("OnDemand"))
        val resolved = ArrayList<Pair<LyricDoc, EngineLyricSource>>()
        val engine = buildEngine(online, gateway = null, resolved = resolved)

        val result = engine.fetchCoreOnlineLyrics(CoreFetchQuery(title = "OnDemand", artist = "Core Artist"))
        assertTrue(result is CoreFetchResult.Success)
        assertEquals("Core lyric line", (result as CoreFetchResult.Success).doc.lines[0].text)
    }

    @Test
    fun slowBuiltInOnlineFetchCannotOverwriteConcurrentAppHookSubmission() {
        val fetchStarted = java.util.concurrent.CountDownLatch(1)
        val allowFetchFinish = java.util.concurrent.CountDownLatch(1)
        val fetchFinished = java.util.concurrent.CountDownLatch(1)
        val slowOnline = object : OnlineLyricProvider {
            override val name: String = "SlowOnline"
            override val catalog: LyricCatalog = LyricCatalog.QQ
            override fun fetch(identity: TrackIdentity, cache: LyricCacheStore?): LyricOutcome {
                fetchStarted.countDown()
                allowFetchFinish.await(2, TimeUnit.SECONDS)
                return LyricOutcome.Success(coreDoc("Stale Online Lyric"))
            }
        }
        val resolved = java.util.Collections.synchronizedList(ArrayList<Pair<LyricDoc, EngineLyricSource>>())
        val bgExecutor = Executors.newSingleThreadExecutor()
        try {
            val engine = UniversalLyricEngine(
                lyricFetcher = MultiSourceLyricFetcher(listOf(slowOnline), null),
                recognitionOrchestrator = RecognitionOrchestrator(),
                audioSourceFactory = { null },
                settingsProvider = { EngineSettings(privilegedCaptureEnabled = false, offsetCalibrationEnabled = false) },
                callback = object : UniversalLyricEngine.Callback {
                    override fun isNativePublisher(packageName: String) = false
                    override fun currentPlaybackPositionMs(packageName: String) = 0L
                    override fun isPlaying(packageName: String) = true
                    override fun uidForPackage(packageName: String) = 10001
                    override fun onEngineLyricResolved(
                        packageName: String,
                        doc: LyricDoc,
                        offsetMs: Long,
                        source: EngineLyricSource,
                    ) {
                        resolved.add(doc to source)
                    }
                    override fun onEngineOffsetCalibrated(packageName: String, offsetMs: Long) = Unit
                    override fun onStatusUpdated(snapshot: EngineStatusSnapshot) = Unit
                },
                executor = bgExecutor,
                audioExecutor = DirectExecutor(),
                pluginGateway = null,
            )

            engine.onMediaSnapshot(
                MediaSnapshot(
                    packageName = "cn.wenyu.bodian",
                    title = "Bodian Song",
                    artist = "Bodian Artist",
                    durationMs = 180_000L,
                    timestampMs = 1_000L,
                )
            )
            assertTrue(fetchStarted.await(2, TimeUnit.SECONDS))

            // APP_HOOK submits local cache lyrics while built-in online fetch is in flight
            assertTrue(
                engine.onPluginSubmittedLyric(
                    packageName = "cn.wenyu.bodian",
                    pluginId = "com.hchen.slx.bodian",
                    pluginName = "Bodian",
                    priority = 10,
                    doc = pluginDoc("Bodian Song"),
                    options = SubmitOptions(sourceLabel = "Bodian LRCX"),
                )
            )

            // Let slow online fetch complete — it MUST be discarded
            allowFetchFinish.countDown()
            bgExecutor.execute { fetchFinished.countDown() }
            assertTrue(fetchFinished.await(2, TimeUnit.SECONDS))

            assertEquals(1, resolved.size)
            assertEquals(EngineLyricSource.PLUGIN, resolved[0].second)
            assertEquals("Apple TTML word line", resolved[0].first.lines[0].text)
            assertEquals("com.hchen.slx.bodian", engine.currentStatus().pluginId)
        } finally {
            bgExecutor.shutdownNow()
        }
    }

    @Test
    fun lateResolverHoldAfterAppHookSubmitDoesNotFallbackToCore() {
        val online = CountingOnlineProvider(coreDoc("Shun"))
        val resolved = mutableListOf<Pair<LyricDoc, EngineLyricSource>>()
        val holdScheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            lateinit var engine: UniversalLyricEngine
            val racingGateway = object : PluginDispatchGateway {
                override fun hasResolverForPackage(packageName: String) = packageName == "cn.wenyu.bodian"
                override fun resolveTrack(trackEpoch: Long, snapshot: TrackSnapshot): PluginResolveOutcome {
                    // Simulate APP_HOOK submitting cached lyric while Resolver IPC is in flight
                    assertTrue(
                        engine.onPluginSubmittedLyric(
                            packageName = "cn.wenyu.bodian",
                            pluginId = "com.hchen.slx.bodian",
                            pluginName = "Bodian",
                            priority = 0,
                            doc = pluginDoc("Shun"),
                            options = SubmitOptions(sourceLabel = "Bodian LRCX"),
                        )
                    )
                    return PluginResolveOutcome(
                        result = ResolveResult.Hold(
                            timeoutMs = 300L,
                            timeoutPolicy = TimeoutPolicy.FALLBACK_TO_CORE,
                        ),
                        pluginId = "com.hchen.slx.bodian",
                        pluginName = "Bodian",
                    )
                }
                override fun notifyPlaybackState(snapshot: TrackSnapshot) = Unit
                override fun priorityOf(pluginId: String) = 0
            }
            engine = buildEngine(online, gateway = racingGateway, resolved = resolved, holdScheduler = holdScheduler)
            engine.onMediaSnapshot(
                MediaSnapshot(
                    packageName = "cn.wenyu.bodian",
                    title = "Shun",
                    artist = "Zheng Runze",
                    durationMs = 284_000L,
                    timestampMs = 1_000L,
                )
            )

            // Wait past the hold timeout and verify core fallback NEVER fired
            Thread.sleep(450L)
            assertEquals(0, online.calls.get())
            assertEquals(EngineResolutionState.MATCHED, engine.currentStatus().resolutionState)
            assertEquals(EngineLyricSource.PLUGIN, engine.currentStatus().lyricSource)
            assertEquals("com.hchen.slx.bodian", engine.currentStatus().pluginId)
            assertEquals(1, resolved.size)
            assertEquals(EngineLyricSource.PLUGIN, resolved[0].second)
        } finally {
            holdScheduler.shutdownNow()
        }
    }

    @Test
    fun pureAppHookAutoHoldSuppressesCoreWithoutResolverAndFallsBackOnTimeout() {
        val online = CountingOnlineProvider(coreDoc("Fallback Song"))
        val resolved = mutableListOf<Pair<LyricDoc, EngineLyricSource>>()
        val holdScheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val gateway = object : PluginDispatchGateway {
                override fun hasResolverForPackage(packageName: String) = false
                override fun appHookAutoHoldForPackage(packageName: String) =
                    if (packageName == "cn.wenyu.bodian") {
                        AppHookAutoHold(
                            pluginId = "com.hchen.slx.bodian",
                            pluginName = "Bodian",
                            priority = 0,
                            timeoutMs = 300L,
                            timeoutPolicy = TimeoutPolicy.FALLBACK_TO_CORE,
                        )
                    } else {
                        null
                    }
                override fun resolveTrack(trackEpoch: Long, snapshot: TrackSnapshot): PluginResolveOutcome {
                    throw AssertionError("Pure APP_HOOK auto-hold must not invoke :plugin resolver IPC")
                }
            }
            val engine = buildEngine(online, gateway = gateway, resolved = resolved, holdScheduler = holdScheduler)
            engine.onMediaSnapshot(
                MediaSnapshot(
                    packageName = "cn.wenyu.bodian",
                    title = "Song 1",
                    artist = "Artist 1",
                    durationMs = 200_000L,
                    timestampMs = 1_000L,
                )
            )
            // Immediately held without touching online providers
            assertEquals(EngineResolutionState.PLUGIN_HOLDING, engine.currentStatus().resolutionState)
            assertEquals(0, online.calls.get())

            // AppHook submits lyric before timeout -> core stays idle
            assertTrue(
                engine.onPluginSubmittedLyric(
                    packageName = "cn.wenyu.bodian",
                    pluginId = "com.hchen.slx.bodian",
                    pluginName = "Bodian",
                    priority = 0,
                    doc = pluginDoc("Song 1"),
                    options = SubmitOptions(sourceLabel = "Bodian LRCX"),
                )
            )
            Thread.sleep(420L)
            assertEquals(0, online.calls.get())
            assertEquals(EngineResolutionState.MATCHED, engine.currentStatus().resolutionState)
            assertEquals(EngineLyricSource.PLUGIN, engine.currentStatus().lyricSource)

            // Track switch #2 where AppHook never submits -> falls back cleanly to core after 300ms
            engine.onMediaSnapshot(
                MediaSnapshot(
                    packageName = "cn.wenyu.bodian",
                    title = "Fallback Song",
                    artist = "Artist 2",
                    durationMs = 240_000L,
                    timestampMs = 5_000L,
                )
            )
            assertEquals(EngineResolutionState.PLUGIN_HOLDING, engine.currentStatus().resolutionState)
            assertEquals(0, online.calls.get())
            Thread.sleep(450L)
            assertEquals(1, online.calls.get())
            assertEquals(EngineLyricSource.METADATA_ONLINE, engine.currentStatus().lyricSource)
        } finally {
            holdScheduler.shutdownNow()
        }
    }

    private val silentHook = object : PluginDispatchGateway {
        override fun hasResolverForPackage(packageName: String) = false
        override fun appHookAutoHoldForPackage(packageName: String) =
            AppHookAutoHold("hook", "Sample Hook", 0, 3500L, TimeoutPolicy.STAY_SILENT)
        override fun resolveTrack(trackEpoch: Long, snapshot: TrackSnapshot): PluginResolveOutcome =
            error("APP_HOOK must not invoke resolver IPC")
    }

    private val home = MediaSnapshot(
        packageName = "example.player.first", title = "Daylight", artist = "Artist A",
        durationMs = 287085L, timestampMs = 1000L,
    )

    private fun submitHome(engine: UniversalLyricEngine) {
        engine.onMediaSnapshot(home)
        assertTrue(engine.onPluginSubmittedLyric(
            home.packageName, "hook", "Sample Hook", 0,
            pluginDoc("Daylight").copy(artist = "Artist A", durationMs = 287000L),
            SubmitOptions(offsetMs = 75L),
        ))
    }

    @Test
    fun restoresPluginLyricsAfterConcurrentPlayerAndAfterTrackRoundTrip() {
        val online = CountingOnlineProvider(coreDoc())
        val resolved = mutableListOf<Pair<LyricDoc, EngineLyricSource>>()
        val engine = buildEngine(online, silentHook, resolved)
        try {
            submitHome(engine)
            engine.onMediaSnapshot(home.copy(packageName = "example.player.second", title = "Track C"))
            assertEquals(1, resolved.size)
            engine.onMediaSnapshot(home.copy(positionMs = 65748L))
            assertEquals(2, resolved.size)
            engine.onMediaSnapshot(home.copy(title = "Track B", artist = "Other", durationMs = 313235L))
            assertEquals(2, resolved.size)
            engine.onMediaSnapshot(home.copy(durationMs = 287000L))
            assertEquals(3, resolved.size)
            assertEquals("Daylight", resolved.last().first.title)
            assertEquals(EngineLyricSource.PLUGIN, resolved.last().second)
            assertEquals(EngineResolutionState.MATCHED, engine.currentStatus().resolutionState)
            assertEquals(75L, engine.currentStatus().offsetMs)
            assertEquals(0, online.calls.get())
        } finally {
            engine.closeForReload()
        }
    }

    @Test
    fun restoresWhenDurationArrivesLateAndPrefersNewSubmissions() {
        val online = CountingOnlineProvider(coreDoc())
        val resolved = mutableListOf<Pair<LyricDoc, EngineLyricSource>>()
        val engine = buildEngine(online, silentHook, resolved)
        try {
            submitHome(engine)
            engine.onMediaSnapshot(home.copy(title = "Other", mediaId = "other", durationMs = 142000L))
            engine.onMediaSnapshot(home.copy(mediaId = "first", durationMs = 0L))
            assertEquals(1, resolved.size)
            engine.onMediaSnapshot(home.copy(mediaId = "first"))
            assertEquals(2, resolved.size)
            assertTrue(engine.onPluginSubmittedLyric(
                home.packageName, "hook", "Sample Hook", 0,
                pluginDoc(home.title!!).copy(artist = "Artist A", durationMs = 287000L, lyricId = "fresh"),
                SubmitOptions(offsetMs = 150L),
            ))
            engine.onMediaSnapshot(home.copy(mediaId = "different"))
            assertEquals(3, resolved.size)
            engine.onMediaSnapshot(home.copy(mediaId = "first"))
            assertEquals("fresh", resolved.last().first.lyricId)
            assertEquals(150L, engine.currentStatus().offsetMs)
            assertEquals(4, resolved.size)
            engine.onSessionCleared(home.packageName)
            engine.onMediaSnapshot(home.copy(mediaId = "first"))
            assertEquals(4, resolved.size)
            assertEquals(0, online.calls.get())
        } finally {
            engine.closeForReload()
        }
    }

    @Test
    fun neverReplaysSameTitleForAnotherArtistOrAfterWithdrawal() {
        val online = CountingOnlineProvider(coreDoc())
        val resolved = mutableListOf<Pair<LyricDoc, EngineLyricSource>>()
        val engine = buildEngine(online, silentHook, resolved)
        try {
            submitHome(engine)
            val other = home.copy(title = "Track B", durationMs = 313235L)
            engine.onMediaSnapshot(other)
            engine.onMediaSnapshot(home.copy(artist = "Other"))
            assertEquals(1, resolved.size)
            engine.onMediaSnapshot(other)
            engine.onMediaSnapshot(home)
            engine.onPluginWithdrewLyric(home.packageName, "hook")
            val before = resolved.size
            engine.onMediaSnapshot(other)
            engine.onMediaSnapshot(home)
            assertEquals(before, resolved.size)
            assertEquals(0, online.calls.get())
        } finally {
            engine.closeForReload()
        }
    }

    private fun buildEngine(
        online: CountingOnlineProvider,
        gateway: PluginDispatchGateway?,
        resolved: MutableList<Pair<LyricDoc, EngineLyricSource>>,
        isNative: (String) -> Boolean = { false },
        holdScheduler: java.util.concurrent.ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
    ): UniversalLyricEngine = UniversalLyricEngine(
        lyricFetcher = MultiSourceLyricFetcher(listOf(online), null),
        recognitionOrchestrator = RecognitionOrchestrator(),
        audioSourceFactory = { null },
        settingsProvider = { EngineSettings(privilegedCaptureEnabled = false, offsetCalibrationEnabled = false) },
        callback = object : UniversalLyricEngine.Callback {
            override fun isNativePublisher(packageName: String) = isNative(packageName)
            override fun currentPlaybackPositionMs(packageName: String) = 0L
            override fun isPlaying(packageName: String) = true
            override fun uidForPackage(packageName: String) = 10001
            override fun onEngineLyricResolved(
                packageName: String,
                doc: LyricDoc,
                offsetMs: Long,
                source: EngineLyricSource,
            ) {
                resolved.add(doc to source)
            }
            override fun onEngineOffsetCalibrated(packageName: String, offsetMs: Long) = Unit
            override fun onStatusUpdated(snapshot: EngineStatusSnapshot) = Unit
        },
        executor = DirectExecutor(),
        audioExecutor = DirectExecutor(),
        pluginGateway = gateway,
        holdScheduler = holdScheduler,
    )
}
