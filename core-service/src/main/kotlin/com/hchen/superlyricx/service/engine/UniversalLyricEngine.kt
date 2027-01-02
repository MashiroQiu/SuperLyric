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

import com.hchen.superlyricx.audio.AudioPcmSource
import com.hchen.superlyricx.audio.ProgressiveCaptureController
import com.hchen.superlyricx.fingerprint.AudioFingerprintEngine
import com.hchen.superlyricx.kernel.clock.OffsetSmoother
import com.hchen.superlyricx.kernel.identity.TrackIdentity
import com.hchen.superlyricx.kernel.metadata.CleanedMetadata
import com.hchen.superlyricx.kernel.metadata.MediaSnapshot
import com.hchen.superlyricx.kernel.metadata.MetadataConfidence
import com.hchen.superlyricx.kernel.metadata.MetadataWindowCleaner
import com.hchen.superlyricx.kernel.model.LyricDoc
import com.hchen.superlyricx.kernel.model.PureMusicDoc
import com.hchen.superlyricx.kernel.outcome.LyricOutcome
import com.hchen.superlyricx.kernel.sync.BluetoothLyricOffsetAligner
import com.hchen.superlyricx.kernel.sync.ConsensusDecision
import com.hchen.superlyricx.kernel.sync.EnvelopeOffsetEstimator
import com.hchen.superlyricx.kernel.sync.OffsetConsensusTracker
import com.hchen.superlyricx.kernel.sync.OffsetEvidenceSource
import com.hchen.superlyricx.kernel.sync.OffsetObservation
import com.hchen.superlyricx.network.lyric.MultiSourceLyricFetcher
import com.hchen.superlyricx.network.match.LyricScorer
import com.hchen.superlyricx.network.recognition.RecognitionEngineMode
import com.hchen.superlyricx.network.recognition.RecognitionOrchestrator
import com.hchen.superlyricx.network.recognition.RecognitionRequest
import com.hchen.superlyricx.network.recognition.RecognitionResult
import com.hchen.superlyricx.plugin.api.CoreFetchQuery
import com.hchen.superlyricx.plugin.api.CoreFetchResult
import com.hchen.superlyricx.plugin.api.PluginLyricDoc
import com.hchen.superlyricx.plugin.api.ResolveResult
import com.hchen.superlyricx.plugin.api.SubmitOptions
import com.hchen.superlyricx.plugin.api.TimeoutPolicy
import com.hchen.superlyricx.plugin.api.TrackOverride
import com.hchen.superlyricx.plugin.api.TrackSnapshot
import com.hchen.superlyricx.plugin.bridge.PluginDocConverter
import com.hchen.superlyricx.service.config.EngineLyricSource
import com.hchen.superlyricx.service.config.EngineResolutionState
import com.hchen.superlyricx.service.config.EngineSettings
import com.hchen.superlyricx.service.config.EngineStatusSnapshot
import com.hchen.superlyricx.service.config.OffsetCalibrationMethod
import com.hchen.superlyricx.service.config.OffsetCalibrationState
import com.hchen.superlyricx.service.config.SlxLog
import com.hchen.superlyricx.service.plugin.AppHookAutoHold
import com.hchen.superlyricx.service.plugin.PluginDispatchGateway
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Universal zero-app-specific lyric resolution engine.
 *
 * Data flow:
 * 1. Native SuperLyricApi publishers always take priority and pause/cancel inference & audio capture.
 * 2. System MediaSession + Notification + artHash pass through [MetadataWindowCleaner].
 * 3. HIGH confidence & unpolluted -> fast-path [MultiSourceLyricFetcher] -> immediate publish.
 * 4. POLLUTED / LOW confidence / metadata miss -> on-demand short-window audio capture (3s->5s->8s)
 *    -> pure DSP [AudioFingerprintEngine] -> [RecognitionOrchestrator] (Shazam / NetEase AFP / AudD)
 *    -> calibrated offsetMs + exact catalog/metadata lyric fetch.
 * 5. Fallback vocal-band [EnvelopeOffsetEstimator] when recognition yields no offset.
 * 6. All async callbacks carry a monotonic [epoch] so track switches / pause / stop discard stale results.
 */
class UniversalLyricEngine @JvmOverloads constructor(
    private val lyricFetcher: MultiSourceLyricFetcher,
    private val recognitionOrchestrator: RecognitionOrchestrator,
    private val captureController: ProgressiveCaptureController = ProgressiveCaptureController(),
    private val audioSourceFactory: (Int) -> AudioPcmSource?,
    private val settingsProvider: () -> EngineSettings,
    private val callback: Callback,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
    private val executor: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "SLX-Fetch").apply { isDaemon = true }
    },
    private val audioExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SLX-Audio").apply { isDaemon = true }
    },
    private val pluginGateway: PluginDispatchGateway? = null,
    private val holdScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SLX-PluginHold").apply { isDaemon = true }
    },
    private val verifiedOffsetReader: ((String) -> Long?)? = null,
    private val verifiedOffsetWriter: ((String, Long) -> Unit)? = null,
) {
    interface Callback {
        fun isNativePublisher(packageName: String): Boolean
        fun currentPlaybackPositionMs(packageName: String): Long
        fun isPlaying(packageName: String): Boolean
        fun uidForPackage(packageName: String): Int
        fun onEngineTrackChanged(packageName: String) {}
        fun onEngineLyricResolved(packageName: String, doc: LyricDoc, offsetMs: Long, source: EngineLyricSource)
        fun onEngineOffsetCalibrated(packageName: String, offsetMs: Long)
        fun onStatusUpdated(snapshot: EngineStatusSnapshot)
    }

    private val cleaner = MetadataWindowCleaner()
    private val offsetSmoother = OffsetSmoother()
    private val bluetoothAligner = BluetoothLyricOffsetAligner()
    private val offsetConsensus = OffsetConsensusTracker()
    private val pluginArbitrationLock = Any()
    private val recentLyrics = RecentPluginLyrics()
    private val calibrationLock = Any()
    // trackEpoch advances only on track switch / session clear / native publisher takeover;
    // captureEpoch also advances on pause/stop so AudioRecord releases immediately without
    // discarding an in-flight online metadata lyric fetch during transient track-switch pauses.
    private val trackEpochSeq = AtomicLong(0L)
    private val captureEpochSeq = AtomicLong(0L)

    @Volatile
    private var pendingPausedCalibration: PendingCalibration? = null

    @Volatile
    private var activePluginOwnerId: String? = null

    @Volatile
    private var activePluginOwnerPriority: Int = Int.MAX_VALUE

    @Volatile
    private var activePluginHoldEpoch: Long = -1L

    @Volatile
    private var activePluginSubmittedEpoch: Long = -1L

    @Volatile
    private var pendingHoldFuture: ScheduledFuture<*>? = null

    @Volatile
    private var latestArtHash: Long = 0L

    @Volatile
    private var latestRawSnapshot: MediaSnapshot? = null

    @Volatile
    private var bluetoothOffsetLocked: Boolean = false

    @Volatile
    private var activeCalibrationController: ProgressiveCaptureController? = null

    @Volatile
    private var activePackage: String = ""

    @Volatile
    private var lastMatchedIdentity: TrackIdentity? = null

    @Volatile
    private var lastMatchedDoc: LyricDoc? = null

    @Volatile
    private var latestCleaned: CleanedMetadata? = null

    @Volatile
    private var currentStatus: EngineStatusSnapshot = EngineStatusSnapshot()

    fun currentStatus(): EngineStatusSnapshot = currentStatus

    fun closeForReload() {
        trackEpochSeq.incrementAndGet()
        cancelAllCaptures()
        resetPluginTrackState()
        clearPendingCalibration()
        synchronized(pluginArbitrationLock) { recentLyrics.clear() }
        holdScheduler.shutdownNow()
        audioExecutor.shutdownNow()
        executor.shutdownNow()
    }

    private fun cancelAllCaptures(): Long {
        val nextCaptureEpoch = captureEpochSeq.incrementAndGet()
        captureController.cancel(nextCaptureEpoch)
        activeCalibrationController?.cancel(nextCaptureEpoch)
        activeCalibrationController = null
        return nextCaptureEpoch
    }

    private fun clearPendingCalibration() {
        synchronized(calibrationLock) {
            pendingPausedCalibration = null
        }
    }

    private fun resetPluginTrackState() {
        synchronized(pluginArbitrationLock) {
            pendingHoldFuture?.cancel(false)
            pendingHoldFuture = null
            activePluginOwnerId = null
            activePluginOwnerPriority = Int.MAX_VALUE
            activePluginHoldEpoch = -1L
            activePluginSubmittedEpoch = -1L
        }
    }

    private fun isSupersededByPlugin(trackEpoch: Long): Boolean = synchronized(pluginArbitrationLock) {
        activePluginOwnerId != null || activePluginHoldEpoch == trackEpoch
    }

    fun currentTrackSnapshot(): TrackSnapshot? {
        val pkg = activePackage
        if (pkg.isBlank()) return null
        val cleaned = latestCleaned
        val raw = latestRawSnapshot
        return TrackSnapshot(
            packageName = pkg,
            mediaId = raw?.mediaId,
            title = cleaned?.title ?: raw?.title.orEmpty(),
            artist = cleaned?.artist ?: raw?.artist.orEmpty(),
            album = cleaned?.album ?: raw?.album.orEmpty(),
            durationMs = cleaned?.durationMs ?: raw?.durationMs ?: 0L,
            positionMs = callback.currentPlaybackPositionMs(pkg),
            isPlaying = callback.isPlaying(pkg),
            artHash = latestArtHash,
            notifTitle = raw?.notifTitle,
            notifText = raw?.notifText,
            pollutionDetected = cleaned?.pollutionDetected ?: false,
            timestampMs = wallClockMs(),
        )
    }

    fun fetchCoreOnlineLyrics(query: CoreFetchQuery): CoreFetchResult {
        if (query.title.isBlank()) return CoreFetchResult.Failure("blank title")
        val identity = TrackIdentity(
            source = activePackage.ifBlank { "plugin" },
            stableId = "plugin_query:${query.title.trim()}::${query.artist.trim()}",
            title = query.title,
            artist = query.artist,
            durationMs = query.durationMs.coerceAtLeast(0L),
            catalogId = null,
        )
        return when (val outcome = lyricFetcher.fetch(identity) { false }) {
            is LyricOutcome.Success -> CoreFetchResult.Success(
                doc = PluginDocConverter.fromKernel(outcome.doc),
                providerName = "CoreOnline",
            )
            is LyricOutcome.NoLyrics -> CoreFetchResult.NoLyrics
            is LyricOutcome.TransientFailure -> CoreFetchResult.Failure(outcome.cause?.message ?: "no match")
            is LyricOutcome.Unsupported -> CoreFetchResult.Failure(outcome.source)
        }
    }

    fun onPluginSubmittedLyric(
        packageName: String,
        pluginId: String,
        pluginName: String,
        priority: Int,
        doc: PluginLyricDoc,
        options: SubmitOptions,
    ): Boolean {
        if (packageName.isBlank() || doc.isEmpty || callback.isNativePublisher(packageName)) return false
        if (settingsProvider().blacklistedPackages.contains(packageName)) return false
        return acceptPluginLyric(packageName, pluginId, pluginName, priority, PluginDocConverter.toKernel(doc), options)
    }

    private fun acceptPluginLyric(
        packageName: String,
        pluginId: String,
        pluginName: String,
        priority: Int,
        kernelDoc: LyricDoc,
        options: SubmitOptions,
        restoreEpoch: Long? = null,
    ): Boolean {
        val epochSnapshot: Long
        synchronized(pluginArbitrationLock) {
            if (activePackage.isNotEmpty() && activePackage != packageName) return false
            val currentOwner = activePluginOwnerId
            if (currentOwner != null && currentOwner != pluginId && priority > activePluginOwnerPriority) {
                SlxLog.d(
                    SlxLog.DIAG_TAG,
                    "Rejected lower-priority plugin submission: $pluginId (prio=$priority) vs owner=$currentOwner (prio=$activePluginOwnerPriority)",
                )
                return false
            }
            epochSnapshot = trackEpochSeq.get()
            val track = latestCleaned?.takeIf { it.packageName == packageName }
            if (restoreEpoch != null) {
                if (restoreEpoch != epochSnapshot || activePluginSubmittedEpoch == epochSnapshot ||
                    track == null || recentLyrics.find(track, pluginId)?.doc !== kernelDoc
                ) return false
            } else if (track != null) {
                recentLyrics.remember(track, pluginId, kernelDoc, options)
            }
            pendingHoldFuture?.cancel(false)
            pendingHoldFuture = null
            activePluginHoldEpoch = -1L
            activePluginSubmittedEpoch = epochSnapshot
            activePluginOwnerId = pluginId
            activePluginOwnerPriority = priority
        }

        cancelAllCaptures()
        clearPendingCalibration()
        lastMatchedDoc = kernelDoc
        bluetoothOffsetLocked = false
        bluetoothAligner.reset(kernelDoc)
        offsetSmoother.reset()
        offsetConsensus.reset()
        callback.onEngineLyricResolved(packageName, kernelDoc, options.offsetMs, EngineLyricSource.PLUGIN)
        val label = options.sourceLabel?.takeIf { it.isNotBlank() } ?: pluginName.ifBlank { pluginId }
        val settings = settingsProvider()
        val willCalibrate = options.enableCoreOffsetCalibration &&
            settings.offsetCalibrationEnabled &&
            settings.privilegedCaptureEnabled
        val initialCalState = when {
            willCalibrate -> OffsetCalibrationState.WAITING_CHECKPOINT
            options.offsetMs != 0L -> OffsetCalibrationState.LOCKED
            !options.enableCoreOffsetCalibration || !settings.offsetCalibrationEnabled -> OffsetCalibrationState.DISABLED
            else -> OffsetCalibrationState.UNAVAILABLE
        }
        val initialCalMethod = if (!willCalibrate && options.offsetMs != 0L) {
            OffsetCalibrationMethod.PLUGIN
        } else {
            OffsetCalibrationMethod.NONE
        }
        publishStatus(
            EngineStatusSnapshot(
                activePackage = packageName,
                resolutionState = EngineResolutionState.MATCHED,
                pollutionDetected = latestCleaned?.pollutionDetected ?: false,
                lyricSource = EngineLyricSource.PLUGIN,
                offsetMs = options.offsetMs,
                offsetCalibrationState = initialCalState,
                offsetCalibrationMethod = initialCalMethod,
                title = kernelDoc.title.ifBlank { latestCleaned?.title.orEmpty() },
                artist = kernelDoc.artist.ifBlank { latestCleaned?.artist.orEmpty() },
                updatedAtMs = wallClockMs(),
                pluginId = pluginId,
                pluginName = label,
            )
        )
        if (willCalibrate) {
            val cleaned = latestCleaned
            if (cleaned != null && cleaned.packageName == packageName) {
                scheduleOffsetCalibration(epochSnapshot, packageName, cleaned, kernelDoc)
            }
        }
        return true
    }

    fun onPluginSubmittedPureMusic(
        packageName: String,
        pluginId: String,
        pluginName: String,
        priority: Int,
        title: String,
        artist: String,
        durationMs: Long,
        placeholderText: String?,
    ): Boolean {
        if (packageName.isBlank() || callback.isNativePublisher(packageName)) return false
        if (settingsProvider().blacklistedPackages.contains(packageName)) return false
        synchronized(pluginArbitrationLock) {
            if (activePackage.isNotEmpty() && activePackage != packageName) return false
            val currentOwner = activePluginOwnerId
            if (currentOwner != null && currentOwner != pluginId && priority > activePluginOwnerPriority) {
                return false
            }
            pendingHoldFuture?.cancel(false)
            pendingHoldFuture = null
            activePluginHoldEpoch = -1L
            recentLyrics.forget(packageName, pluginId)
            activePluginSubmittedEpoch = trackEpochSeq.get()
            activePluginOwnerId = pluginId
            activePluginOwnerPriority = priority
        }

        cancelAllCaptures()
        val effectiveTitle = title.ifBlank { latestCleaned?.title.orEmpty() }
        val effectiveArtist = artist.ifBlank { latestCleaned?.artist.orEmpty() }
        val effectiveDur = if (durationMs > 0L) durationMs else latestCleaned?.durationMs ?: 0L
        val pureDoc = PureMusicDoc.create(
            title = effectiveTitle,
            artist = effectiveArtist,
            album = latestCleaned?.album.orEmpty(),
            durationMs = effectiveDur,
            lyricId = "plugin:$pluginId:$effectiveTitle",
            text = placeholderText?.takeIf { it.isNotBlank() } ?: PureMusicDoc.DEFAULT_TEXT,
        )
        lastMatchedDoc = pureDoc
        callback.onEngineLyricResolved(packageName, pureDoc, 0L, EngineLyricSource.PLUGIN)
        publishStatus(
            EngineStatusSnapshot(
                activePackage = packageName,
                resolutionState = EngineResolutionState.NO_LYRICS,
                pollutionDetected = latestCleaned?.pollutionDetected ?: false,
                lyricSource = EngineLyricSource.PLUGIN,
                offsetMs = 0L,
                title = effectiveTitle,
                artist = effectiveArtist,
                updatedAtMs = wallClockMs(),
                pluginId = pluginId,
                pluginName = pluginName.ifBlank { pluginId },
            )
        )
        return true
    }

    fun onPluginSubmittedOffset(packageName: String, pluginId: String, offsetMs: Long) {
        if (packageName.isBlank() || callback.isNativePublisher(packageName)) return
        if (settingsProvider().blacklistedPackages.contains(packageName)) return
        synchronized(pluginArbitrationLock) {
            if (activePackage != packageName) return
            val owner = activePluginOwnerId
            if (owner != null && owner != pluginId) return
            latestCleaned?.let { recentLyrics.find(it, pluginId) }?.let {
                it.options = it.options.copy(offsetMs = offsetMs)
            }
        }
        callback.onEngineOffsetCalibrated(packageName, offsetMs)
        publishStatus(currentStatus.copy(offsetMs = offsetMs, updatedAtMs = wallClockMs()))
    }

    fun onPluginWithdrewLyric(packageName: String, pluginId: String) {
        if (packageName.isBlank() || callback.isNativePublisher(packageName)) return
        synchronized(pluginArbitrationLock) {
            recentLyrics.forget(packageName, pluginId)
            if (activePackage != packageName) return
            val owner = activePluginOwnerId
            if (owner != null && owner != pluginId) return
            resetPluginTrackState()
        }
        lastMatchedDoc = null
        callback.onEngineTrackChanged(packageName)
    }

    fun onPluginHoldTrack(
        packageName: String,
        pluginId: String,
        pluginName: String,
        priority: Int,
        timeoutMs: Long,
        timeoutPolicy: TimeoutPolicy,
        expectedTrackEpoch: Long? = null,
    ): Boolean {
        if (packageName.isBlank() || callback.isNativePublisher(packageName)) return false
        val clampedTimeout = timeoutMs.coerceIn(300L, 30_000L)
        val epoch: Long
        synchronized(pluginArbitrationLock) {
            if (activePackage.isNotEmpty() && activePackage != packageName) return false
            epoch = trackEpochSeq.get()
            if (expectedTrackEpoch != null && epoch != expectedTrackEpoch) {
                return false
            }
            val currentOwner = activePluginOwnerId
            if (currentOwner != null && currentOwner != pluginId && priority > activePluginOwnerPriority) {
                return false
            }
            // Do not arm a hold timer (or regress status to PLUGIN_HOLDING) if this epoch already
            // received a lyric/pure-music submission from a plugin of equal or higher priority.
            if (activePluginSubmittedEpoch == epoch && currentOwner != null && priority >= activePluginOwnerPriority) {
                return false
            }
            pendingHoldFuture?.cancel(false)
            activePluginOwnerId = pluginId
            activePluginOwnerPriority = priority
            activePluginHoldEpoch = epoch
            pendingHoldFuture = holdScheduler.schedule(
                { onPluginHoldTimedOut(epoch, packageName, pluginId, timeoutPolicy) },
                clampedTimeout,
                TimeUnit.MILLISECONDS,
            )
        }
        cancelAllCaptures()
        publishStatus(
            EngineStatusSnapshot(
                activePackage = packageName,
                resolutionState = EngineResolutionState.PLUGIN_HOLDING,
                pollutionDetected = latestCleaned?.pollutionDetected ?: false,
                lyricSource = EngineLyricSource.PLUGIN,
                offsetMs = 0L,
                title = latestCleaned?.title.orEmpty(),
                artist = latestCleaned?.artist.orEmpty(),
                updatedAtMs = wallClockMs(),
                pluginId = pluginId,
                pluginName = pluginName.ifBlank { pluginId },
            )
        )
        return true
    }

    fun onPluginReleaseToCore(
        packageName: String,
        pluginId: String,
        overrideTrack: TrackOverride? = null,
    ): Boolean {
        if (packageName.isBlank() || callback.isNativePublisher(packageName)) return false
        val epoch: Long
        synchronized(pluginArbitrationLock) {
            recentLyrics.forget(packageName, pluginId)
            if (activePackage != packageName) return false
            val owner = activePluginOwnerId
            if (owner != null && owner != pluginId) return false
            pendingHoldFuture?.cancel(false)
            pendingHoldFuture = null
            activePluginHoldEpoch = -1L
            activePluginSubmittedEpoch = -1L
            activePluginOwnerId = null
            activePluginOwnerPriority = Int.MAX_VALUE
            epoch = trackEpochSeq.get()
        }
        val baseCleaned = latestCleaned?.takeIf { it.packageName == packageName } ?: return false
        val effective = applyTrackOverride(baseCleaned, overrideTrack)
        latestCleaned = effective
        runBuiltInResolution(epoch, effective, latestArtHash)
        return true
    }

    private fun onPluginHoldTimedOut(
        epoch: Long,
        packageName: String,
        pluginId: String,
        timeoutPolicy: TimeoutPolicy,
    ) {
        val shouldFallback: Boolean
        synchronized(pluginArbitrationLock) {
            if (trackEpochSeq.get() != epoch ||
                activePluginHoldEpoch != epoch ||
                activePluginSubmittedEpoch == epoch ||
                activePluginOwnerId != pluginId
            ) {
                return
            }
            pendingHoldFuture = null
            activePluginHoldEpoch = -1L
            shouldFallback = timeoutPolicy == TimeoutPolicy.FALLBACK_TO_CORE
            if (shouldFallback) {
                activePluginOwnerId = null
                activePluginOwnerPriority = Int.MAX_VALUE
            }
        }
        if (shouldFallback && !callback.isNativePublisher(packageName)) {
            val cleaned = latestCleaned?.takeIf { it.packageName == packageName } ?: return
            SlxLog.i(SlxLog.DIAG_TAG, "Plugin $pluginId hold timed out for $packageName; falling back to core")
            runBuiltInResolution(epoch, cleaned, latestArtHash)
        } else {
            SlxLog.d(SlxLog.DIAG_TAG, "Plugin $pluginId hold timed out for $packageName (STAY_SILENT)")
        }
    }

    private fun applyTrackOverride(cleaned: CleanedMetadata, override: TrackOverride?): CleanedMetadata {
        if (override == null) return cleaned
        val newTitle = override.title?.takeIf { it.isNotBlank() } ?: cleaned.title
        val newArtist = override.artist ?: cleaned.artist
        val newAlbum = override.album ?: cleaned.album
        val newDur = override.durationMs?.takeIf { it > 0L } ?: cleaned.durationMs
        return cleaned.copy(
            title = newTitle,
            artist = newArtist,
            album = newAlbum,
            durationMs = newDur,
            identity = cleaned.identity.copy(
                title = newTitle,
                artist = newArtist,
                durationMs = newDur,
            ),
            confidence = if (newTitle.isNotBlank()) MetadataConfidence.HIGH else cleaned.confidence,
            pollutionDetected = if (override.title != null) false else cleaned.pollutionDetected,
        )
    }

    fun onNativePublisherActive(packageName: String, title: String, artist: String) {
        trackEpochSeq.incrementAndGet()
        cancelAllCaptures()
        clearPendingCalibration()
        resetPluginTrackState()
        activePackage = packageName
        lastMatchedIdentity = null
        lastMatchedDoc = null
        latestCleaned = null
        bluetoothOffsetLocked = false
        bluetoothAligner.reset(null)
        offsetSmoother.reset()
        offsetConsensus.reset()
        publishStatus(
            EngineStatusSnapshot(
                activePackage = packageName,
                resolutionState = EngineResolutionState.NATIVE_API,
                pollutionDetected = false,
                lyricSource = EngineLyricSource.NATIVE_API,
                offsetMs = 0L,
                title = title,
                artist = artist,
                updatedAtMs = wallClockMs(),
            )
        )
    }

    fun onPlaybackPausedOrStopped(packageName: String) {
        if (activePackage == packageName) {
            // Release audio capture immediately on pause/stop, but keep trackEpoch intact
            // so in-flight metadata lyric fetches (often interleaved with transient PAUSED
            // frames on track transitions) still complete and publish.
            cancelAllCaptures()
            val cur = currentStatus
            if (cur.activePackage == packageName &&
                cur.offsetCalibrationState in ACTIVE_CALIBRATION_STATES
            ) {
                publishStatus(
                    cur.copy(
                        offsetCalibrationState = OffsetCalibrationState.PAUSED,
                        updatedAtMs = wallClockMs(),
                    )
                )
            }
        }
    }

    fun onPlaybackResumed(packageName: String) {
        if (activePackage != packageName || callback.isNativePublisher(packageName) || bluetoothOffsetLocked) return
        val pending = synchronized(calibrationLock) {
            val candidate = pendingPausedCalibration
            if (candidate != null &&
                candidate.pkg == packageName &&
                candidate.trackEpoch == trackEpochSeq.get()
            ) {
                pendingPausedCalibration = null
                candidate
            } else {
                null
            }
        } ?: return

        SlxLog.d(
            SlxLog.DIAG_TAG,
            "Resuming paused offset calibration: pkg=$packageName cp=${pending.nextCheckpointIndex + 1}",
        )
        audioExecutor.execute {
            runCalibrationLoop(pending)
        }
    }

    fun onSessionCleared(packageName: String) {
        synchronized(pluginArbitrationLock) { recentLyrics.forget(packageName) }
        cleaner.reset(packageName)
        if (activePackage == packageName) {
            trackEpochSeq.incrementAndGet()
            cancelAllCaptures()
            clearPendingCalibration()
            resetPluginTrackState()
            activePackage = ""
            lastMatchedIdentity = null
            lastMatchedDoc = null
            latestCleaned = null
            latestRawSnapshot = null
            latestArtHash = 0L
            bluetoothOffsetLocked = false
            bluetoothAligner.reset(null)
            offsetSmoother.reset()
            offsetConsensus.reset()
            publishStatus(EngineStatusSnapshot(updatedAtMs = wallClockMs()))
        }
    }

    fun onMediaSnapshot(snapshot: MediaSnapshot) {
        val pkg = snapshot.packageName
        if (settingsProvider().blacklistedPackages.contains(pkg)) return
        if (callback.isNativePublisher(pkg)) {
            onNativePublisherActive(pkg, snapshot.title.orEmpty(), snapshot.artist.orEmpty())
            return
        }

        val cleaned = cleaner.onSnapshot(snapshot)
        latestRawSnapshot = snapshot
        latestArtHash = snapshot.artHash
        val switchedPackage = activePackage != pkg
        if (switchedPackage || cleaned.trackChanged) {
            val trackEpoch = trackEpochSeq.incrementAndGet()
            cancelAllCaptures()
            clearPendingCalibration()
            resetPluginTrackState()
            activePackage = pkg
            lastMatchedIdentity = null
            lastMatchedDoc = null
            latestCleaned = cleaned
            bluetoothOffsetLocked = false
            bluetoothAligner.reset(null)
            offsetSmoother.reset()
            offsetConsensus.reset()
            SlxLog.d(
                SlxLog.DIAG_TAG,
                "Track switched: pkg=$pkg title=\"${cleaned.title}\" artist=\"${cleaned.artist}\"" +
                    " dur=${cleaned.durationMs}ms conf=${cleaned.confidence} polluted=${cleaned.pollutionDetected}",
            )
            triggerResolution(trackEpoch, cleaned, snapshot.artHash)
            return
        }

        latestCleaned = cleaned
        // Some controllers deliver duration or artist after the first frame.
        // Retry only as metadata arrives, while this hook still owns the hold.
        val epoch = trackEpochSeq.get()
        if (activePluginHoldEpoch == epoch) {
            val hook = pluginGateway?.appHookAutoHoldForPackage(pkg)
            if (hook != null && hook.pluginId == activePluginOwnerId && restoreHook(epoch, cleaned, hook)) return
        }
        currentTrackSnapshot()?.let { pluginGateway?.notifyPlaybackState(it) }

        // Deterministic zero-capture offset calibration from incoming Bluetooth/AVRCP lyrics.
        if (lastMatchedDoc != null && settingsProvider().offsetCalibrationEnabled) {
            val livePosMs = callback.currentPlaybackPositionMs(pkg).takeIf { it > 0L } ?: snapshot.positionMs
            if (livePosMs >= 0L) {
                val alignedOffset = bluetoothAligner.onLyricFrame(snapshot.title, livePosMs)
                if (alignedOffset != null) {
                    val smoothed = offsetSmoother.update(alignedOffset, highConfidence = true)
                    if (smoothed != null) {
                        bluetoothOffsetLocked = true
                        cancelAllCaptures()
                        clearPendingCalibration()
                        SlxLog.i(
                            SlxLog.DIAG_TAG,
                            "Bluetooth lyric timeline aligned: pkg=$pkg offsetMs=$smoothed (raw=${alignedOffset}ms)",
                        )
                        callback.onEngineOffsetCalibrated(pkg, smoothed)
                        publishStatus(
                            currentStatus.copy(
                                offsetMs = smoothed,
                                offsetCalibrationState = if (smoothed == 0L) {
                                    OffsetCalibrationState.KEEP_ZERO
                                } else {
                                    OffsetCalibrationState.LOCKED
                                },
                                offsetCalibrationMethod = OffsetCalibrationMethod.BLUETOOTH,
                                offsetCheckpointIndex = 0,
                                offsetCheckpointTotal = 0,
                                offsetProvisionalMs = null,
                                updatedAtMs = wallClockMs(),
                            )
                        )
                    }
                }
            }
        }

        // Same track, and Bluetooth lyric pollution was just detected on a later frame.
        if (cleaned.pollutionDetected && !currentStatus.pollutionDetected) {
            publishStatus(currentStatus.copy(pollutionDetected = true, updatedAtMs = wallClockMs()))
            val state = currentStatus.resolutionState
            val hasCleanMetadataPipeline =
                activePluginOwnerId != null ||
                    state == EngineResolutionState.PLUGIN_RESOLVING ||
                    state == EngineResolutionState.PLUGIN_HOLDING ||
                    state == EngineResolutionState.RESOLVING_METADATA ||
                    state == EngineResolutionState.MATCHED ||
                    state == EngineResolutionState.NO_LYRICS
            if (hasCleanMetadataPipeline) {
                // Keep the in-flight first-frame metadata fetch or already-matched lyrics intact.
                // If an in-flight metadata fetch fails, it automatically falls back to audio recognition.
                SlxLog.i(
                    SlxLog.DIAG_TAG,
                    "Bluetooth lyric pollution detected for $pkg while $state; preserving clean metadata pipeline",
                )
            } else if (state != EngineResolutionState.AUDIO_CAPTURING) {
                val trackEpoch = trackEpochSeq.incrementAndGet()
                cancelAllCaptures()
                SlxLog.i(SlxLog.DIAG_TAG, "Bluetooth lyric pollution detected for $pkg; launching audio recognition")
                triggerAudioRecognition(
                    trackEpoch = trackEpoch,
                    cleaned = cleaned,
                    artHash = snapshot.artHash,
                    existingDoc = lastMatchedDoc,
                    metadataAlreadyTried = false,
                )
            }
        }
    }

    private fun restoreHook(epoch: Long, track: CleanedMetadata, hook: AppHookAutoHold): Boolean {
        val cached = synchronized(pluginArbitrationLock) {
            recentLyrics.find(track, hook.pluginId)
        } ?: return false
        return acceptPluginLyric(
            track.packageName, hook.pluginId, hook.pluginName, hook.priority, cached.doc,
            cached.options.copy(enableCoreOffsetCalibration = false), epoch,
        )
    }

    private fun triggerResolution(trackEpoch: Long, cleaned: CleanedMetadata, artHash: Long) {
        val pkg = cleaned.packageName
        val gateway = pluginGateway
        val autoHold = gateway?.appHookAutoHoldForPackage(pkg)
        val hasResolver = gateway != null && gateway.hasResolverForPackage(pkg)

        val preferHook = autoHold != null && (!hasResolver || autoHold.priority < gateway.highestResolverPriorityForPackage(pkg))

        // A hook may publish once per track. Restore only the selected hook's own
        // document, before clearing the receiver. Fresh submissions can replace it.
        if (preferHook && restoreHook(trackEpoch, cleaned, autoHold)) return
        if (trackEpochSeq.get() != trackEpoch || activePluginSubmittedEpoch == trackEpoch) return
        callback.onEngineTrackChanged(pkg)

        // Pure APP_HOOK auto-hold (or an APP_HOOK with higher priority than matching resolvers):
        // hold core online/audio resolution immediately in system_server with zero :plugin IPC.
        if (preferHook) {
            onPluginHoldTrack(
                packageName = pkg,
                pluginId = autoHold.pluginId,
                pluginName = autoHold.pluginName,
                priority = autoHold.priority,
                timeoutMs = autoHold.timeoutMs,
                timeoutPolicy = autoHold.timeoutPolicy,
                expectedTrackEpoch = trackEpoch,
            )
            return
        }

        if (hasResolver) {
            val trackSnap = currentTrackSnapshot()
            if (trackSnap != null) {
                publishStatus(
                    EngineStatusSnapshot(
                        activePackage = pkg,
                        resolutionState = EngineResolutionState.PLUGIN_RESOLVING,
                        pollutionDetected = cleaned.pollutionDetected,
                        lyricSource = EngineLyricSource.PLUGIN,
                        offsetMs = 0L,
                        title = cleaned.title,
                        artist = cleaned.artist,
                        updatedAtMs = wallClockMs(),
                    )
                )
                executor.execute {
                    if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg)) return@execute
                    val outcome = try {
                        gateway.resolveTrack(trackEpoch, trackSnap)
                    } catch (t: Throwable) {
                        SlxLog.w(SlxLog.DIAG_TAG, "Plugin dispatch error for $pkg; proceeding to core", t)
                        com.hchen.superlyricx.service.plugin.PluginResolveOutcome(ResolveResult.Proceed())
                    }
                    if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg)) return@execute
                    when (val res = outcome.result) {
                        is ResolveResult.Handled -> {
                            onPluginSubmittedLyric(
                                packageName = pkg,
                                pluginId = outcome.pluginId,
                                pluginName = outcome.pluginName,
                                priority = gateway.priorityOf(outcome.pluginId),
                                doc = res.doc,
                                options = res.options,
                            )
                        }
                        is ResolveResult.ExplicitNoLyrics -> {
                            onPluginSubmittedPureMusic(
                                packageName = pkg,
                                pluginId = outcome.pluginId,
                                pluginName = outcome.pluginName,
                                priority = gateway.priorityOf(outcome.pluginId),
                                title = cleaned.title,
                                artist = cleaned.artist,
                                durationMs = cleaned.durationMs,
                                placeholderText = res.placeholderText,
                            )
                        }
                        is ResolveResult.Hold -> {
                            onPluginHoldTrack(
                                packageName = pkg,
                                pluginId = outcome.pluginId,
                                pluginName = outcome.pluginName,
                                priority = gateway.priorityOf(outcome.pluginId),
                                timeoutMs = res.timeoutMs,
                                timeoutPolicy = res.timeoutPolicy,
                                expectedTrackEpoch = trackEpoch,
                            )
                        }
                        is ResolveResult.Proceed -> {
                            val effective = applyTrackOverride(cleaned, res.overrideTrack)
                            latestCleaned = effective
                            if (activePluginOwnerId == null) {
                                val fallbackHold = gateway.appHookAutoHoldForPackage(pkg)
                                if (fallbackHold != null) {
                                    onPluginHoldTrack(
                                        packageName = pkg,
                                        pluginId = fallbackHold.pluginId,
                                        pluginName = fallbackHold.pluginName,
                                        priority = fallbackHold.priority,
                                        timeoutMs = fallbackHold.timeoutMs,
                                        timeoutPolicy = fallbackHold.timeoutPolicy,
                                        expectedTrackEpoch = trackEpoch,
                                    )
                                } else {
                                    runBuiltInResolution(trackEpoch, effective, artHash)
                                }
                            }
                        }
                    }
                }
                return
            }
        }
        runBuiltInResolution(trackEpoch, cleaned, artHash)
    }

    private fun runBuiltInResolution(trackEpoch: Long, cleaned: CleanedMetadata, artHash: Long) {
        val pkg = cleaned.packageName
        synchronized(pluginArbitrationLock) {
            if (activePluginOwnerId != null || activePluginHoldEpoch == trackEpoch) return
        }
        if (cleaned.confidence == MetadataConfidence.HIGH && !cleaned.pollutionDetected) {
            publishStatus(
                EngineStatusSnapshot(
                    activePackage = pkg,
                    resolutionState = EngineResolutionState.RESOLVING_METADATA,
                    pollutionDetected = false,
                    lyricSource = EngineLyricSource.NONE,
                    offsetMs = 0L,
                    title = cleaned.title,
                    artist = cleaned.artist,
                    updatedAtMs = wallClockMs(),
                )
            )

            executor.execute {
                if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || isSupersededByPlugin(trackEpoch)) return@execute
                val outcome = try {
                    lyricFetcher.fetch(cleaned.identity) { trackEpochSeq.get() != trackEpoch || isSupersededByPlugin(trackEpoch) }
                } catch (t: Throwable) {
                    SlxLog.e(SlxLog.DIAG_TAG, "Unexpected error during lyric fetch for \"${cleaned.title}\"", t)
                    LyricOutcome.TransientFailure(t)
                }
                if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || isSupersededByPlugin(trackEpoch)) {
                    SlxLog.d(SlxLog.DIAG_TAG, "Discarding stale fetch outcome for \"${cleaned.title}\" (trackEpoch=$trackEpoch)")
                    return@execute
                }
                when (outcome) {
                    is LyricOutcome.Success -> {
                        lastMatchedIdentity = cleaned.identity
                        lastMatchedDoc = outcome.doc
                        bluetoothAligner.reset(outcome.doc)
                        callback.onEngineLyricResolved(pkg, outcome.doc, 0L, EngineLyricSource.METADATA_ONLINE)
                        val settings = settingsProvider()
                        val initialCalState = when {
                            !settings.offsetCalibrationEnabled -> OffsetCalibrationState.DISABLED
                            !settings.privilegedCaptureEnabled -> OffsetCalibrationState.UNAVAILABLE
                            else -> OffsetCalibrationState.WAITING_CHECKPOINT
                        }
                        publishStatus(
                            EngineStatusSnapshot(
                                activePackage = pkg,
                                resolutionState = EngineResolutionState.MATCHED,
                                pollutionDetected = currentStatus.pollutionDetected || cleaned.pollutionDetected,
                                lyricSource = EngineLyricSource.METADATA_ONLINE,
                                lyricProvider = extractLyricProvider(outcome.doc),
                                offsetMs = 0L,
                                offsetCalibrationState = initialCalState,
                                offsetCalibrationMethod = OffsetCalibrationMethod.NONE,
                                title = cleaned.title,
                                artist = cleaned.artist,
                                updatedAtMs = wallClockMs(),
                            )
                        )
                        // Background offset calibration: prefers millisecond fingerprint offset, falls back to vocal-band envelope.
                        if (settings.offsetCalibrationEnabled && settings.privilegedCaptureEnabled) {
                            scheduleOffsetCalibration(trackEpoch, pkg, cleaned, outcome.doc)
                        }
                    }

                    is LyricOutcome.NoLyrics -> {
                        val pureDoc = PureMusicDoc.create(
                            title = cleaned.title,
                            artist = cleaned.artist,
                            album = cleaned.album,
                            durationMs = cleaned.durationMs,
                            lyricId = cleaned.identity.stableId,
                        )
                        lastMatchedDoc = pureDoc
                        callback.onEngineLyricResolved(pkg, pureDoc, 0L, EngineLyricSource.METADATA_ONLINE)
                        publishStatus(
                            EngineStatusSnapshot(
                                activePackage = pkg,
                                resolutionState = EngineResolutionState.NO_LYRICS,
                                pollutionDetected = currentStatus.pollutionDetected || cleaned.pollutionDetected,
                                lyricSource = EngineLyricSource.METADATA_ONLINE,
                                offsetMs = 0L,
                                title = cleaned.title,
                                artist = cleaned.artist,
                                updatedAtMs = wallClockMs(),
                            )
                        )
                    }

                    is LyricOutcome.TransientFailure, is LyricOutcome.Unsupported -> {
                        // Never fabricate instrumental placeholder; fall back to audio fingerprinting if enabled.
                        val settings = settingsProvider()
                        val effectiveCleaned = latestCleaned?.takeIf { it.packageName == pkg } ?: cleaned
                        if (settings.privilegedCaptureEnabled && settings.recognitionMode != RecognitionEngineMode.OFF) {
                            triggerAudioRecognition(
                                trackEpoch = trackEpoch,
                                cleaned = effectiveCleaned,
                                artHash = artHash,
                                existingDoc = null,
                                metadataAlreadyTried = true,
                            )
                        } else {
                            publishStatus(
                                EngineStatusSnapshot(
                                    activePackage = pkg,
                                    resolutionState = EngineResolutionState.TRANSIENT_FAILURE,
                                    pollutionDetected = currentStatus.pollutionDetected || effectiveCleaned.pollutionDetected,
                                    lyricSource = EngineLyricSource.NONE,
                                    offsetMs = 0L,
                                    title = effectiveCleaned.title,
                                    artist = effectiveCleaned.artist,
                                    updatedAtMs = wallClockMs(),
                                )
                            )
                        }
                    }
                }
            }
        } else {
            triggerAudioRecognition(
                trackEpoch = trackEpoch,
                cleaned = cleaned,
                artHash = artHash,
                existingDoc = null,
                metadataAlreadyTried = false,
            )
        }
    }

    private fun triggerAudioRecognition(
        trackEpoch: Long,
        cleaned: CleanedMetadata,
        artHash: Long,
        existingDoc: LyricDoc?,
        metadataAlreadyTried: Boolean,
    ) {
        val pkg = cleaned.packageName
        val settings = settingsProvider()
        if (!settings.privilegedCaptureEnabled || settings.recognitionMode == RecognitionEngineMode.OFF) {
            // Smooth fallback to restored metadata when recognition is disabled
            if (existingDoc == null && !metadataAlreadyTried && cleaned.title.isNotBlank()) {
                fallbackToMetadataFetch(trackEpoch, cleaned)
            }
            return
        }

        publishStatus(
            EngineStatusSnapshot(
                activePackage = pkg,
                resolutionState = EngineResolutionState.AUDIO_CAPTURING,
                pollutionDetected = currentStatus.pollutionDetected || cleaned.pollutionDetected,
                lyricSource = currentStatus.lyricSource,
                offsetMs = offsetSmoother.current(),
                title = cleaned.title,
                artist = cleaned.artist,
                updatedAtMs = wallClockMs(),
            )
        )

        audioExecutor.execute {
            if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || !callback.isPlaying(pkg) || isSupersededByPlugin(trackEpoch)) return@execute
            val captureEpoch = captureEpochSeq.incrementAndGet()
            val uid = callback.uidForPackage(pkg)
            val source = audioSourceFactory(uid)
            if (source == null) {
                SlxLog.w(SlxLog.DIAG_TAG, "Audio capture unavailable for pkg=$pkg uid=$uid")
                val fallback = latestCleaned?.takeIf { it.packageName == pkg } ?: cleaned
                if (existingDoc == null && !metadataAlreadyTried && fallback.title.isNotBlank()) {
                    fallbackToMetadataFetch(trackEpoch, fallback)
                } else {
                    publishStatus(
                        currentStatus.copy(
                            resolutionState = if (existingDoc != null) EngineResolutionState.MATCHED else EngineResolutionState.TRANSIENT_FAILURE,
                            updatedAtMs = wallClockMs(),
                        )
                    )
                }
                return@execute
            }

            val cacheKey = if (artHash != 0L && cleaned.durationMs > 0L) {
                "${pkg}_${artHash}_${cleaned.durationMs / 1000L}"
            } else {
                null
            }

            var matched: RecognitionResult? = null
            var matchedWindowStartPosMs = 0L
            var matchedWindowEndPosMs = 0L
            var matchedPcm: FloatArray? = null

            captureController.capture(
                epoch = captureEpoch,
                source = source,
                playbackPositionProvider = { callback.currentPlaybackPositionMs(pkg) },
            ) { window ->
                if (trackEpochSeq.get() != trackEpoch || captureEpochSeq.get() != captureEpoch || callback.isNativePublisher(pkg)) {
                    return@capture true
                }
                val bundle = AudioFingerprintEngine.extract(
                    pcmMono = window.pcmMono,
                    sampleRate = window.sampleRate,
                    includeShazam = settings.recognitionMode != RecognitionEngineMode.NETEASE_AFP,
                    includeNeteaseAfp = settings.recognitionMode != RecognitionEngineMode.SHAZAM,
                ) ?: return@capture false

                val req = RecognitionRequest(
                    pcmMono16k = window.pcmMono,
                    sampleRate = window.sampleRate,
                    bundle = bundle,
                    capturedPlaybackPositionMs = window.windowStartPlaybackPosMs,
                    captureStartWallMs = window.captureWallMs,
                    cacheKey = cacheKey,
                )
                val res = recognitionOrchestrator.recognize(settings.recognitionMode, req) {
                    trackEpochSeq.get() != trackEpoch || captureEpochSeq.get() != captureEpoch
                }
                if (res != null) {
                    matched = res
                    matchedWindowStartPosMs = window.windowStartPlaybackPosMs
                    matchedWindowEndPosMs = window.windowEndPlaybackPosMs
                    matchedPcm = window.pcmMono
                    true
                } else {
                    false
                }
            }

            if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || isSupersededByPlugin(trackEpoch)) return@execute
            val rec = matched
            if (rec == null) {
                // Keep any existing high-scoring result; if recognition missed and we have not yet
                // tried metadata search, fall back to cleaned/restored metadata before giving up.
                val fallback = latestCleaned?.takeIf { it.packageName == pkg } ?: cleaned
                if (existingDoc == null && !metadataAlreadyTried && fallback.title.isNotBlank()) {
                    SlxLog.d(
                        SlxLog.DIAG_TAG,
                        "Audio recognition missed for pkg=$pkg; falling back to metadata search for \"${fallback.title}\"",
                    )
                    fallbackToMetadataFetch(trackEpoch, fallback)
                } else {
                    publishStatus(
                        currentStatus.copy(
                            resolutionState = if (existingDoc != null) EngineResolutionState.MATCHED else EngineResolutionState.TRANSIENT_FAILURE,
                            updatedAtMs = wallClockMs(),
                        )
                    )
                }
                return@execute
            }

            val recognizedIdentity = TrackIdentity(
                source = pkg,
                stableId = rec.sourceTrackId?.let { "${rec.providerName.lowercase()}:$it" } ?: cleaned.identity.stableId,
                title = rec.title,
                artist = rec.artist,
                durationMs = if (rec.durationMs > 0L) rec.durationMs else cleaned.durationMs,
                catalogId = rec.toCatalogId(),
            )

            var calibratedOffset = 0L
            var recCalState = if (!settings.offsetCalibrationEnabled) {
                OffsetCalibrationState.DISABLED
            } else {
                OffsetCalibrationState.KEEP_ZERO
            }
            var recCalMethod = OffsetCalibrationMethod.NONE
            val recMatchOffsetMs = rec.matchOffsetMs
            if (settings.offsetCalibrationEnabled && recMatchOffsetMs != null && matchedWindowStartPosMs >= 0L) {
                val trackDurLimit = maxOf(recognizedIdentity.durationMs, cleaned.durationMs)
                val outOfTrackRange = trackDurLimit > 0L && recMatchOffsetMs > trackDurLimit + 15_000L
                val frozenZeroClock = matchedWindowStartPosMs == 0L && matchedWindowEndPosMs == 0L && recMatchOffsetMs > 2_000L
                if (frozenZeroClock || outOfTrackRange) {
                    recCalState = OffsetCalibrationState.UNAVAILABLE
                    SlxLog.w(
                        SlxLog.DIAG_TAG,
                        "Ignoring recognition offset for $pkg: frozenZero=$frozenZeroClock outOfRange=$outOfTrackRange" +
                            " (matchOffsetMs=$recMatchOffsetMs trackDur=$trackDurLimit)",
                    )
                } else {
                    val rawOffset = recMatchOffsetMs - matchedWindowStartPosMs
                    calibratedOffset = offsetSmoother.update(rawOffset, highConfidence = true) ?: 0L
                    recCalMethod = OffsetCalibrationMethod.RECOGNITION
                    recCalState = if (calibratedOffset == 0L) {
                        OffsetCalibrationState.KEEP_ZERO
                    } else {
                        OffsetCalibrationState.LOCKED
                    }
                    SlxLog.d(
                        SlxLog.DIAG_TAG,
                        "Recognition offset: pkg=$pkg matchOffsetMs=$recMatchOffsetMs" +
                            " winStart=${matchedWindowStartPosMs}ms winEnd=${matchedWindowEndPosMs}ms" +
                            " raw=${rawOffset}ms applied=${calibratedOffset}ms",
                    )
                }
            }

            val lyricSource = when (rec.providerName) {
                "Shazam" -> EngineLyricSource.SHAZAM
                "NeteaseAFP" -> EngineLyricSource.NETEASE_AFP
                "AudD" -> EngineLyricSource.AUDD
                else -> EngineLyricSource.METADATA_ONLINE
            }

            when (val outcome = lyricFetcher.fetch(recognizedIdentity) { trackEpochSeq.get() != trackEpoch || isSupersededByPlugin(trackEpoch) }) {
                is LyricOutcome.Success -> {
                    if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || isSupersededByPlugin(trackEpoch)) return@execute
                    // If recognition didn't supply matchOffsetMs, try lightweight vocal-band envelope fallback
                    val pcm = matchedPcm
                    if (settings.offsetCalibrationEnabled && rec.matchOffsetMs == null && pcm != null) {
                        val est = EnvelopeOffsetEstimator.estimate(
                            pcmMono = pcm,
                            sampleRate = 16_000,
                            windowStartMs = matchedWindowStartPosMs,
                            doc = outcome.doc,
                        )
                        if (est.accepted) {
                            calibratedOffset = offsetSmoother.update(est.offsetMs, highConfidence = false) ?: 0L
                            recCalMethod = OffsetCalibrationMethod.ENVELOPE
                            recCalState = if (calibratedOffset == 0L) {
                                OffsetCalibrationState.KEEP_ZERO
                            } else {
                                OffsetCalibrationState.LOCKED
                            }
                        }
                    }

                    lastMatchedIdentity = recognizedIdentity
                    lastMatchedDoc = outcome.doc
                    bluetoothAligner.reset(outcome.doc)
                    callback.onEngineLyricResolved(pkg, outcome.doc, calibratedOffset, lyricSource)
                    publishStatus(
                        EngineStatusSnapshot(
                            activePackage = pkg,
                            resolutionState = EngineResolutionState.MATCHED,
                            pollutionDetected = cleaned.pollutionDetected,
                            lyricSource = lyricSource,
                            lyricProvider = extractLyricProvider(outcome.doc),
                            offsetMs = calibratedOffset,
                            offsetCalibrationState = recCalState,
                            offsetCalibrationMethod = recCalMethod,
                            title = rec.title,
                            artist = rec.artist,
                            updatedAtMs = wallClockMs(),
                        )
                    )
                }

                is LyricOutcome.NoLyrics -> {
                    if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || isSupersededByPlugin(trackEpoch)) return@execute
                    val pure = PureMusicDoc.create(
                        title = rec.title,
                        artist = rec.artist,
                        album = rec.album,
                        durationMs = recognizedIdentity.durationMs,
                        lyricId = recognizedIdentity.stableId,
                    )
                    lastMatchedDoc = pure
                    callback.onEngineLyricResolved(pkg, pure, 0L, lyricSource)
                    publishStatus(
                        EngineStatusSnapshot(
                            activePackage = pkg,
                            resolutionState = EngineResolutionState.NO_LYRICS,
                            pollutionDetected = cleaned.pollutionDetected,
                            lyricSource = lyricSource,
                            offsetMs = 0L,
                            title = rec.title,
                            artist = rec.artist,
                            updatedAtMs = wallClockMs(),
                        )
                    )
                }

                is LyricOutcome.TransientFailure, is LyricOutcome.Unsupported -> {
                    if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || isSupersededByPlugin(trackEpoch)) return@execute
                    publishStatus(
                        currentStatus.copy(
                            resolutionState = if (existingDoc != null) EngineResolutionState.MATCHED else EngineResolutionState.TRANSIENT_FAILURE,
                            title = rec.title,
                            artist = rec.artist,
                            updatedAtMs = wallClockMs(),
                        )
                    )
                }
            }
        }
    }

    private fun fallbackToMetadataFetch(trackEpoch: Long, cleaned: CleanedMetadata) {
        val pkg = cleaned.packageName
        executor.execute {
            if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || isSupersededByPlugin(trackEpoch)) return@execute
            val outcome = try {
                lyricFetcher.fetch(cleaned.identity) { trackEpochSeq.get() != trackEpoch || isSupersededByPlugin(trackEpoch) }
            } catch (t: Throwable) {
                SlxLog.e(SlxLog.DIAG_TAG, "Unexpected error during metadata fallback for \"${cleaned.title}\"", t)
                LyricOutcome.TransientFailure(t)
            }
            if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || isSupersededByPlugin(trackEpoch)) return@execute
            when (outcome) {
                is LyricOutcome.Success -> {
                    lastMatchedIdentity = cleaned.identity
                    lastMatchedDoc = outcome.doc
                    bluetoothAligner.reset(outcome.doc)
                    callback.onEngineLyricResolved(pkg, outcome.doc, 0L, EngineLyricSource.METADATA_ONLINE)
                    val settings = settingsProvider()
                    val initialCalState = when {
                        !settings.offsetCalibrationEnabled -> OffsetCalibrationState.DISABLED
                        !settings.privilegedCaptureEnabled -> OffsetCalibrationState.UNAVAILABLE
                        else -> OffsetCalibrationState.WAITING_CHECKPOINT
                    }
                    publishStatus(
                        EngineStatusSnapshot(
                            activePackage = pkg,
                            resolutionState = EngineResolutionState.MATCHED,
                            pollutionDetected = currentStatus.pollutionDetected || cleaned.pollutionDetected,
                            lyricSource = EngineLyricSource.METADATA_ONLINE,
                            lyricProvider = extractLyricProvider(outcome.doc),
                            offsetMs = 0L,
                            offsetCalibrationState = initialCalState,
                            offsetCalibrationMethod = OffsetCalibrationMethod.NONE,
                            title = cleaned.title,
                            artist = cleaned.artist,
                            updatedAtMs = wallClockMs(),
                        )
                    )
                    if (settings.offsetCalibrationEnabled && settings.privilegedCaptureEnabled) {
                        scheduleOffsetCalibration(trackEpoch, pkg, cleaned, outcome.doc)
                    }
                }

                is LyricOutcome.NoLyrics -> {
                    val pureDoc = PureMusicDoc.create(
                        title = cleaned.title,
                        artist = cleaned.artist,
                        album = cleaned.album,
                        durationMs = cleaned.durationMs,
                        lyricId = cleaned.identity.stableId,
                    )
                    lastMatchedDoc = pureDoc
                    callback.onEngineLyricResolved(pkg, pureDoc, 0L, EngineLyricSource.METADATA_ONLINE)
                    publishStatus(
                        EngineStatusSnapshot(
                            activePackage = pkg,
                            resolutionState = EngineResolutionState.NO_LYRICS,
                            pollutionDetected = currentStatus.pollutionDetected || cleaned.pollutionDetected,
                            lyricSource = EngineLyricSource.METADATA_ONLINE,
                            offsetMs = 0L,
                            title = cleaned.title,
                            artist = cleaned.artist,
                            updatedAtMs = wallClockMs(),
                        )
                    )
                }

                is LyricOutcome.TransientFailure, is LyricOutcome.Unsupported -> {
                    publishStatus(
                        EngineStatusSnapshot(
                            activePackage = pkg,
                            resolutionState = EngineResolutionState.TRANSIENT_FAILURE,
                            pollutionDetected = currentStatus.pollutionDetected || cleaned.pollutionDetected,
                            lyricSource = EngineLyricSource.NONE,
                            offsetMs = 0L,
                            title = cleaned.title,
                            artist = cleaned.artist,
                            updatedAtMs = wallClockMs(),
                        )
                    )
                }
            }
        }
    }

    private data class PendingCalibration(
        val trackEpoch: Long,
        val pkg: String,
        val cleaned: CleanedMetadata,
        val doc: LyricDoc,
        val nextCheckpointIndex: Int,
        val plannedCheckpoints: List<PlannedCheckpoint>,
        val minNextAllowedStartMs: Long,
        val offsetCacheKey: String?,
    )

    private enum class WaitOutcome {
        READY,
        PAUSED,
        ABORTED,
    }

    private fun parkCalibrationForPause(pending: PendingCalibration): Boolean {
        synchronized(calibrationLock) {
            if (trackEpochSeq.get() != pending.trackEpoch ||
                callback.isNativePublisher(pending.pkg) ||
                bluetoothOffsetLocked
            ) {
                return true
            }
            if (callback.isPlaying(pending.pkg)) {
                return false
            }
            pendingPausedCalibration = pending
        }
        val cur = currentStatus
        if (cur.activePackage == pending.pkg &&
            cur.offsetCalibrationState !in TERMINAL_CALIBRATION_STATES
        ) {
            publishStatus(
                cur.copy(
                    offsetCalibrationState = OffsetCalibrationState.PAUSED,
                    offsetCheckpointIndex = if (pending.plannedCheckpoints.isNotEmpty()) {
                        (pending.nextCheckpointIndex + 1).coerceAtMost(pending.plannedCheckpoints.size)
                    } else {
                        cur.offsetCheckpointIndex
                    },
                    offsetCheckpointTotal = if (pending.plannedCheckpoints.isNotEmpty()) {
                        pending.plannedCheckpoints.size
                    } else {
                        cur.offsetCheckpointTotal
                    },
                    updatedAtMs = wallClockMs(),
                )
            )
        }
        SlxLog.d(
            SlxLog.DIAG_TAG,
            "Paused offset calibration until playback resumes: pkg=${pending.pkg} nextCp=${pending.nextCheckpointIndex + 1}",
        )
        return true
    }

    private fun scheduleOffsetCalibration(
        trackEpoch: Long,
        pkg: String,
        cleaned: CleanedMetadata,
        doc: LyricDoc,
    ) {
        audioExecutor.execute {
            if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || bluetoothOffsetLocked) return@execute

            // Fast-path: reuse previously verified consensus offset for this exact track & lyric doc
            // immediately without waiting for playback startup or audio capture.
            val offsetCacheKey = buildVerifiedOffsetCacheKey(pkg, cleaned, doc)
            val cachedOffset = offsetCacheKey?.let { key -> verifiedOffsetReader?.invoke(key) }
            if (cachedOffset != null) {
                SlxLog.d(SlxLog.DIAG_TAG, "Applied cached verified offset: pkg=$pkg offsetMs=$cachedOffset")
                if (trackEpochSeq.get() == trackEpoch && !callback.isNativePublisher(pkg)) {
                    val applied = if (cachedOffset != 0L) {
                        (offsetSmoother.update(cachedOffset, highConfidence = true) ?: cachedOffset).also {
                            callback.onEngineOffsetCalibrated(pkg, it)
                        }
                    } else {
                        0L
                    }
                    publishStatus(
                        currentStatus.copy(
                            offsetMs = applied,
                            offsetCalibrationState = if (applied == 0L) {
                                OffsetCalibrationState.KEEP_ZERO
                            } else {
                                OffsetCalibrationState.LOCKED
                            },
                            offsetCalibrationMethod = OffsetCalibrationMethod.CACHE,
                            offsetCheckpointIndex = 0,
                            offsetCheckpointTotal = 0,
                            offsetProvisionalMs = null,
                            updatedAtMs = wallClockMs(),
                        )
                    )
                }
                return@execute
            }

            // Wait briefly if playback is still buffering right after a track switch.
            var waited = 0
            while (!callback.isPlaying(pkg) && waited < 2_500) {
                if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || bluetoothOffsetLocked) return@execute
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {
                    return@execute
                }
                waited += 250
            }
            if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || bluetoothOffsetLocked) {
                return@execute
            }

            val initialPending = PendingCalibration(
                trackEpoch = trackEpoch,
                pkg = pkg,
                cleaned = cleaned,
                doc = doc,
                nextCheckpointIndex = 0,
                plannedCheckpoints = emptyList(),
                minNextAllowedStartMs = 0L,
                offsetCacheKey = offsetCacheKey,
            )
            if (!callback.isPlaying(pkg) && parkCalibrationForPause(initialPending)) {
                return@execute
            }

            runCalibrationLoop(initialPending)
        }
    }

    private fun runCalibrationLoop(start: PendingCalibration) {
        val trackEpoch = start.trackEpoch
        val pkg = start.pkg
        val cleaned = start.cleaned
        val doc = start.doc
        val offsetCacheKey = start.offsetCacheKey

        if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || bluetoothOffsetLocked) {
            return
        }

        val currentPos = callback.currentPlaybackPositionMs(pkg).coerceAtLeast(0L)
        val useRecognition = settingsProvider().recognitionMode != RecognitionEngineMode.OFF
        val plannedCheckpoints: List<PlannedCheckpoint>
        var cpIdx = start.nextCheckpointIndex
        var minNextAllowedStartMs = start.minNextAllowedStartMs

        if (start.plannedCheckpoints.isEmpty()) {
            val vocalCheckpoints = EnvelopeOffsetEstimator.findBestCalibrationWindows(
                doc = doc,
                fromPosMs = currentPos,
                windowMs = ENVELOPE_CALIBRATION_WINDOW_MS,
                maxCount = MAX_CALIBRATION_CHECKPOINTS,
                minGapMs = MIN_CHECKPOINT_GAP_MS,
                headGuardMs = EnvelopeOffsetEstimator.DEFAULT_HEAD_GUARD_MS,
            )
            plannedCheckpoints = buildCalibrationSchedule(
                currentPosMs = currentPos,
                trackDurationMs = cleaned.durationMs,
                useRecognition = useRecognition,
                vocalCheckpoints = vocalCheckpoints,
            )
            cpIdx = 0
            minNextAllowedStartMs = 0L
        } else {
            val nextTarget = start.plannedCheckpoints.getOrNull(cpIdx)?.targetStartMs ?: currentPos
            if (currentPos + 15_000L < nextTarget || currentPos + 2_000L < minNextAllowedStartMs) {
                // Playback was seeked backward while paused; re-anchor remaining checkpoints to live position.
                val remainingSlots = (MAX_CALIBRATION_CHECKPOINTS - cpIdx).coerceAtLeast(1)
                val vocalCheckpoints = EnvelopeOffsetEstimator.findBestCalibrationWindows(
                    doc = doc,
                    fromPosMs = currentPos,
                    windowMs = ENVELOPE_CALIBRATION_WINDOW_MS,
                    maxCount = remainingSlots,
                    minGapMs = MIN_CHECKPOINT_GAP_MS,
                    headGuardMs = 0L,
                )
                val rebuiltTail = buildCalibrationSchedule(
                    currentPosMs = currentPos,
                    trackDurationMs = cleaned.durationMs,
                    useRecognition = useRecognition,
                    vocalCheckpoints = vocalCheckpoints,
                ).take(remainingSlots)
                plannedCheckpoints = start.plannedCheckpoints.take(cpIdx) + rebuiltTail
                minNextAllowedStartMs = currentPos
            } else {
                plannedCheckpoints = start.plannedCheckpoints
            }
        }

        val totalCheckpoints = plannedCheckpoints.size
        var captureUnavailable = false

        while (cpIdx < totalCheckpoints) {
            if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || bluetoothOffsetLocked) {
                return
            }
            val plan = plannedCheckpoints[cpIdx]
            val desiredStart = maxOf(plan.targetStartMs, minNextAllowedStartMs)
            val hasProvisional = currentStatus.offsetProvisionalMs != null
            publishStatus(
                currentStatus.copy(
                    offsetCalibrationState = if (hasProvisional) {
                        OffsetCalibrationState.NEED_CONFIRMATION
                    } else {
                        OffsetCalibrationState.WAITING_CHECKPOINT
                    },
                    offsetCheckpointIndex = cpIdx + 1,
                    offsetCheckpointTotal = totalCheckpoints,
                    updatedAtMs = wallClockMs(),
                )
            )

            when (waitUntilPosition(trackEpoch, pkg, desiredStart)) {
                WaitOutcome.ABORTED -> return
                WaitOutcome.PAUSED -> {
                    val pausedState = PendingCalibration(
                        trackEpoch = trackEpoch,
                        pkg = pkg,
                        cleaned = cleaned,
                        doc = doc,
                        nextCheckpointIndex = cpIdx,
                        plannedCheckpoints = plannedCheckpoints,
                        minNextAllowedStartMs = minNextAllowedStartMs,
                        offsetCacheKey = offsetCacheKey,
                    )
                    if (parkCalibrationForPause(pausedState)) return
                    continue
                }
                WaitOutcome.READY -> Unit
            }

            if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || bluetoothOffsetLocked) {
                return
            }
            if (!callback.isPlaying(pkg)) {
                val pausedState = PendingCalibration(
                    trackEpoch = trackEpoch,
                    pkg = pkg,
                    cleaned = cleaned,
                    doc = doc,
                    nextCheckpointIndex = cpIdx,
                    plannedCheckpoints = plannedCheckpoints,
                    minNextAllowedStartMs = minNextAllowedStartMs,
                    offsetCacheKey = offsetCacheKey,
                )
                if (parkCalibrationForPause(pausedState)) return
                continue
            }

            val outcome = runSingleCalibrationCheckpoint(
                trackEpoch = trackEpoch,
                pkg = pkg,
                cleaned = cleaned,
                doc = doc,
                checkpointIndex = cpIdx,
                totalCheckpoints = totalCheckpoints,
                allowEnvelopeFallback = plan.allowEnvelopeFallback,
            )
            if (outcome.interruptedByPause) {
                val pausedState = PendingCalibration(
                    trackEpoch = trackEpoch,
                    pkg = pkg,
                    cleaned = cleaned,
                    doc = doc,
                    nextCheckpointIndex = cpIdx,
                    plannedCheckpoints = plannedCheckpoints,
                    minNextAllowedStartMs = minNextAllowedStartMs,
                    offsetCacheKey = offsetCacheKey,
                )
                if (parkCalibrationForPause(pausedState)) return
                continue
            }
            if (outcome.sourceUnavailable) {
                captureUnavailable = true
                break
            }

            when (val decision = outcome.decision) {
                is ConsensusDecision.Locked -> {
                    val finalOffset = decision.offsetMs
                    SlxLog.i(
                        SlxLog.DIAG_TAG,
                        "Smart offset calibration locked: pkg=$pkg offsetMs=$finalOffset (${decision.reason})",
                    )
                    if (offsetCacheKey != null) {
                        verifiedOffsetWriter?.invoke(offsetCacheKey, finalOffset)
                    }
                    if (trackEpochSeq.get() == trackEpoch && !callback.isNativePublisher(pkg)) {
                        val applied = if (finalOffset != 0L) {
                            (offsetSmoother.update(finalOffset, highConfidence = true) ?: finalOffset).also {
                                callback.onEngineOffsetCalibrated(pkg, it)
                            }
                        } else {
                            0L
                        }
                        publishStatus(
                            currentStatus.copy(
                                offsetMs = applied,
                                offsetCalibrationState = if (applied == 0L) {
                                    OffsetCalibrationState.KEEP_ZERO
                                } else {
                                    OffsetCalibrationState.LOCKED
                                },
                                offsetCalibrationMethod = outcome.method,
                                offsetCheckpointIndex = 0,
                                offsetCheckpointTotal = 0,
                                offsetProvisionalMs = null,
                                updatedAtMs = wallClockMs(),
                            )
                        )
                    }
                    return
                }

                is ConsensusDecision.NeedConfirmation -> {
                    SlxLog.d(
                        SlxLog.DIAG_TAG,
                        "Provisional offset=${decision.provisionalOffsetMs}ms at cp=$cpIdx; awaiting confirmation >= ${decision.minNextWindowStartMs}ms",
                    )
                    publishStatus(
                        currentStatus.copy(
                            offsetCalibrationState = OffsetCalibrationState.NEED_CONFIRMATION,
                            offsetCalibrationMethod = outcome.method,
                            offsetCheckpointIndex = cpIdx + 1,
                            offsetCheckpointTotal = totalCheckpoints,
                            offsetProvisionalMs = decision.provisionalOffsetMs,
                            updatedAtMs = wallClockMs(),
                        )
                    )
                    minNextAllowedStartMs = decision.minNextWindowStartMs
                }

                is ConsensusDecision.RejectedOutlier -> {
                    SlxLog.d(SlxLog.DIAG_TAG, "Rejected calibration outlier at cp=$cpIdx: ${decision.reason}")
                    minNextAllowedStartMs = callback.currentPlaybackPositionMs(pkg) + MIN_CHECKPOINT_GAP_MS
                }

                null -> {
                    // Inconclusive or dirty capture window; advance cleanly to next checkpoint.
                    minNextAllowedStartMs = callback.currentPlaybackPositionMs(pkg) + 3_000L
                }
            }
            cpIdx++
        }

        if (trackEpochSeq.get() == trackEpoch && !callback.isNativePublisher(pkg) && !bluetoothOffsetLocked) {
            if (captureUnavailable) {
                publishStatus(
                    currentStatus.copy(
                        offsetCalibrationState = OffsetCalibrationState.UNAVAILABLE,
                        offsetCheckpointIndex = 0,
                        offsetCheckpointTotal = 0,
                        offsetProvisionalMs = null,
                        updatedAtMs = wallClockMs(),
                    )
                )
            } else {
                SlxLog.d(SlxLog.DIAG_TAG, "Smart offset calibration finished without non-zero consensus; keeping 0ms for pkg=$pkg")
                publishStatus(
                    currentStatus.copy(
                        offsetCalibrationState = OffsetCalibrationState.KEEP_ZERO,
                        offsetCheckpointIndex = 0,
                        offsetCheckpointTotal = 0,
                        offsetProvisionalMs = null,
                        updatedAtMs = wallClockMs(),
                    )
                )
            }
        }
    }

    private fun waitUntilPosition(trackEpoch: Long, pkg: String, targetPosMs: Long): WaitOutcome {
        if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || bluetoothOffsetLocked) {
            return WaitOutcome.ABORTED
        }
        if (!callback.isPlaying(pkg)) return WaitOutcome.PAUSED
        val current = callback.currentPlaybackPositionMs(pkg).coerceAtLeast(0L)
        if (targetPosMs <= current + 1_200L) return WaitOutcome.READY
        val maxWaitMs = (targetPosMs - current).coerceAtMost(MAX_INTRO_WAIT_MS)
        SlxLog.d(
            SlxLog.DIAG_TAG,
            "Deferring calibration capture until checkpoint: pkg=$pkg pos=${current}ms target=${targetPosMs}ms",
        )
        var waited = 0L
        while (waited < maxWaitMs) {
            if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || bluetoothOffsetLocked) {
                return WaitOutcome.ABORTED
            }
            if (!callback.isPlaying(pkg)) return WaitOutcome.PAUSED
            val livePos = callback.currentPlaybackPositionMs(pkg)
            if (livePos >= targetPosMs - 500L) return WaitOutcome.READY
            try {
                Thread.sleep(250L)
            } catch (_: InterruptedException) {
                return WaitOutcome.ABORTED
            }
            waited += 250L
        }
        if (trackEpochSeq.get() != trackEpoch || callback.isNativePublisher(pkg) || bluetoothOffsetLocked) {
            return WaitOutcome.ABORTED
        }
        return if (callback.isPlaying(pkg)) WaitOutcome.READY else WaitOutcome.PAUSED
    }

    internal data class PlannedCheckpoint(
        val targetStartMs: Long,
        val allowEnvelopeFallback: Boolean,
    )

    internal fun buildCalibrationSchedule(
        currentPosMs: Long,
        trackDurationMs: Long,
        useRecognition: Boolean,
        vocalCheckpoints: List<Long>,
    ): List<PlannedCheckpoint> {
        if (!useRecognition) {
            val base = vocalCheckpoints.ifEmpty {
                val fallbackStart = maxOf(
                    currentPosMs,
                    if (trackDurationMs >= 25_000L) EnvelopeOffsetEstimator.DEFAULT_HEAD_GUARD_MS else currentPosMs,
                )
                listOf(fallbackStart, fallbackStart + MIN_CHECKPOINT_GAP_MS, fallbackStart + MIN_CHECKPOINT_GAP_MS * 2L)
            }
            return base.take(MAX_CALIBRATION_CHECKPOINTS).map { PlannedCheckpoint(it, allowEnvelopeFallback = true) }
        }

        // Fingerprint recognition works on any musical segment (intro, verse, or chorus) and does
        // not require vocal/silence breath pauses. Keep checkpoints tightly spaced (~9s apart) so
        // 2-window consensus completes in ~18-22s even on dense-vocal tracks, snapping to a nearby
        // vocal checkpoint (<= 4s away) whenever available to keep 8s envelope fallback active.
        val headGuard = if (trackDurationMs >= 25_000L) EARLY_FINGERPRINT_START_MS else currentPosMs
        val earlyStart = maxOf(currentPosMs, headGuard)
        val schedule = ArrayList<PlannedCheckpoint>(MAX_CALIBRATION_CHECKPOINTS)
        for (slot in 0 until MAX_CALIBRATION_CHECKPOINTS) {
            val base = if (slot == 0) earlyStart else schedule.last().targetStartMs + MIN_CHECKPOINT_GAP_MS
            val snapAllowance = if (slot == MAX_CALIBRATION_CHECKPOINTS - 1 && schedule.none { it.allowEnvelopeFallback }) {
                FINAL_VOCAL_SNAP_WAIT_MS
            } else {
                MAX_VOCAL_SNAP_WAIT_MS
            }
            val nearbyVocal = vocalCheckpoints.firstOrNull { it in base..(base + snapAllowance) }
            if (nearbyVocal != null) {
                schedule += PlannedCheckpoint(nearbyVocal, allowEnvelopeFallback = true)
            } else {
                schedule += PlannedCheckpoint(base, allowEnvelopeFallback = false)
            }
        }
        return schedule
    }

    private data class CheckpointOutcome(
        val decision: ConsensusDecision? = null,
        val method: OffsetCalibrationMethod = OffsetCalibrationMethod.NONE,
        val sourceUnavailable: Boolean = false,
        val interruptedByPause: Boolean = false,
    )

    private fun runSingleCalibrationCheckpoint(
        trackEpoch: Long,
        pkg: String,
        cleaned: CleanedMetadata,
        doc: LyricDoc,
        checkpointIndex: Int,
        totalCheckpoints: Int,
        allowEnvelopeFallback: Boolean,
    ): CheckpointOutcome {
        val captureEpoch = captureEpochSeq.incrementAndGet()
        val settings = settingsProvider()
        val uid = callback.uidForPackage(pkg)
        val source = audioSourceFactory(uid) ?: return CheckpointOutcome(sourceUnavailable = true)

        publishStatus(
            currentStatus.copy(
                offsetCalibrationState = OffsetCalibrationState.CALIBRATING,
                offsetCheckpointIndex = checkpointIndex + 1,
                offsetCheckpointTotal = totalCheckpoints,
                updatedAtMs = wallClockMs(),
            )
        )

        val useRecognition = settings.recognitionMode != RecognitionEngineMode.OFF
        val milestones = when {
            useRecognition && allowEnvelopeFallback -> longArrayOf(4_000L, ENVELOPE_CALIBRATION_WINDOW_MS)
            useRecognition -> longArrayOf(4_000L)
            else -> longArrayOf(ENVELOPE_CALIBRATION_WINDOW_MS)
        }
        val calController = ProgressiveCaptureController(windowMilestonesMs = milestones)
        activeCalibrationController = calController
        var decision: ConsensusDecision? = null
        var method = OffsetCalibrationMethod.NONE

        try {
            calController.capture(
                epoch = captureEpoch,
                source = source,
                playbackPositionProvider = { callback.currentPlaybackPositionMs(pkg) },
            ) { window ->
                if (trackEpochSeq.get() != trackEpoch || captureEpochSeq.get() != captureEpoch || callback.isNativePublisher(pkg)) {
                    return@capture true
                }

                // Continuity guard: discard any window polluted by buffering stalls, seeks, or startup lag.
                if (!window.isTimingReliable(trackDurationMs = cleaned.durationMs)) {
                    SlxLog.d(
                        SlxLog.DIAG_TAG,
                        "Discarded unstable capture window at cp=$checkpointIndex: start=${window.windowStartPlaybackPosMs}ms" +
                            " end=${window.windowEndPlaybackPosMs}ms wall=${window.windowElapsedWallMs}ms stall=${window.stalledMs}ms",
                    )
                    return@capture window.stageIndex == milestones.lastIndex
                }

                // Stage A: Fingerprint match offset with duration + title + range + local vocal consistency guards.
                // Using acceptResult allows DUAL mode to fall through to Shazam if NetEase returns a remix/megamix timestamp.
                if (useRecognition) {
                    val bundle = AudioFingerprintEngine.extract(
                        pcmMono = window.pcmMono,
                        sampleRate = window.sampleRate,
                        includeShazam = settings.recognitionMode != RecognitionEngineMode.NETEASE_AFP,
                        includeNeteaseAfp = settings.recognitionMode != RecognitionEngineMode.SHAZAM,
                    )
                    if (bundle != null) {
                        val req = RecognitionRequest(
                            pcmMono16k = window.pcmMono,
                            sampleRate = window.sampleRate,
                            bundle = bundle,
                            capturedPlaybackPositionMs = window.windowStartPlaybackPosMs,
                            captureStartWallMs = window.captureWallMs,
                            cacheKey = null,
                        )
                        var validatedRawOffset = 0L
                        var validatedTitleSim = 0.0
                        val rec = recognitionOrchestrator.recognize(
                            mode = settings.recognitionMode,
                            request = req,
                            allowCache = false,
                            acceptResult = { cand ->
                                val matchOffset = cand.matchOffsetMs ?: return@recognize false
                                if (cleaned.durationMs > 0L && matchOffset > cleaned.durationMs + 15_000L) {
                                    SlxLog.d(
                                        SlxLog.DIAG_TAG,
                                        "CP#$checkpointIndex fingerprint (${cand.providerName}) rejected out-of-range" +
                                            " matchOffset=${matchOffset}ms > dur=${cleaned.durationMs}ms",
                                    )
                                    return@recognize false
                                }
                                val titleSim = LyricScorer.calculateTitleSimilarity(cleaned.title, cand.title)
                                val durationDiff = if (cand.durationMs > 0L && cleaned.durationMs > 0L) {
                                    abs(cand.durationMs - cleaned.durationMs)
                                } else {
                                    0L
                                }
                                val rawOffset = matchOffset - window.windowStartPlaybackPosMs
                                val vocalConsistent = EnvelopeOffsetEstimator.verifyOffsetConsistency(
                                    pcmMono = window.pcmMono,
                                    sampleRate = window.sampleRate,
                                    windowStartMs = window.windowStartPlaybackPosMs,
                                    doc = doc,
                                    candidateOffsetMs = rawOffset,
                                )
                                SlxLog.d(
                                    SlxLog.DIAG_TAG,
                                    "CP#$checkpointIndex fingerprint (${cand.providerName}): rec=\"${cand.title}\"" +
                                        " titleSim=$titleSim durDiff=${durationDiff}ms rawOffset=${rawOffset}ms vocalOk=$vocalConsistent",
                                )
                                val accepted = (titleSim >= 0.70 || cleaned.title.isBlank()) &&
                                    durationDiff <= MAX_FINGERPRINT_DURATION_DIFF_MS &&
                                    vocalConsistent &&
                                    abs(rawOffset) <= MAX_FINGERPRINT_CALIBRATION_OFFSET_MS
                                if (accepted) {
                                    validatedRawOffset = rawOffset
                                    validatedTitleSim = titleSim
                                }
                                accepted
                            },
                        ) { trackEpochSeq.get() != trackEpoch || captureEpochSeq.get() != captureEpoch }
                        if (rec != null) {
                            method = OffsetCalibrationMethod.FINGERPRINT
                            decision = offsetConsensus.record(
                                OffsetObservation(
                                    windowStartMs = window.windowStartPlaybackPosMs,
                                    offsetMs = validatedRawOffset,
                                    source = OffsetEvidenceSource.FINGERPRINT,
                                    confidence = validatedTitleSim.coerceIn(0.7, 1.0),
                                )
                            )
                            return@capture true
                        }
                    }
                }

                // Stage B: 8s vocal-dominance envelope cross-correlation (only on checkpoints with vocal content).
                if (allowEnvelopeFallback && window.stageIndex == milestones.lastIndex) {
                    val est = EnvelopeOffsetEstimator.estimate(
                        pcmMono = window.pcmMono,
                        sampleRate = window.sampleRate,
                        windowStartMs = window.windowStartPlaybackPosMs,
                        doc = doc,
                        maxShiftMs = EnvelopeOffsetEstimator.DEFAULT_MAX_SHIFT_MS,
                    )
                    SlxLog.d(
                        SlxLog.DIAG_TAG,
                        "CP#$checkpointIndex envelope: accepted=${est.accepted} offsetMs=${est.offsetMs}" +
                            " corr=${"%.3f".format(est.peakCorrelation)} prom=${"%.2f".format(est.prominenceRatio)}" +
                            " windowStart=${window.windowStartPlaybackPosMs}ms",
                    )
                    if (est.accepted) {
                        method = OffsetCalibrationMethod.ENVELOPE
                        decision = offsetConsensus.record(
                            OffsetObservation(
                                windowStartMs = window.windowStartPlaybackPosMs,
                                offsetMs = est.offsetMs,
                                source = OffsetEvidenceSource.ENVELOPE,
                                confidence = est.peakCorrelation,
                            )
                        )
                    }
                    return@capture true
                }
                false
            }
        } finally {
            if (activeCalibrationController === calController) {
                activeCalibrationController = null
            }
        }
        val interruptedByPause = decision == null &&
            captureEpochSeq.get() != captureEpoch &&
            trackEpochSeq.get() == trackEpoch &&
            !callback.isPlaying(pkg) &&
            !callback.isNativePublisher(pkg) &&
            !bluetoothOffsetLocked
        return CheckpointOutcome(
            decision = decision,
            method = method,
            interruptedByPause = interruptedByPause,
        )
    }

    private fun extractLyricProvider(doc: LyricDoc): String {
        val id = doc.lyricId?.lowercase().orEmpty()
        return when {
            id.startsWith("qq:") -> "qq"
            id.startsWith("kugou:") -> "kugou"
            id.startsWith("netease:") -> "netease"
            id.startsWith("lrclib:") -> "lrclib"
            else -> ""
        }
    }

    private fun buildVerifiedOffsetCacheKey(pkg: String, cleaned: CleanedMetadata, doc: LyricDoc): String? {
        val normTitle = cleaned.title.trim().lowercase()
        if (normTitle.isBlank()) return null
        val normArtist = cleaned.artist.trim().lowercase()
        val durBucket = (cleaned.durationMs / 2_000L)
        val docId = doc.lyricId.orEmpty()
        return "$pkg|$normTitle|$normArtist|$durBucket|$docId"
    }

    private companion object {
        const val MAX_FINGERPRINT_CALIBRATION_OFFSET_MS = 12_000L
        const val MAX_FINGERPRINT_DURATION_DIFF_MS = 4_000L
        const val ENVELOPE_CALIBRATION_WINDOW_MS = 8_000L
        const val EARLY_FINGERPRINT_START_MS = 5_000L
        const val MAX_VOCAL_SNAP_WAIT_MS = 4_000L
        const val FINAL_VOCAL_SNAP_WAIT_MS = 10_000L
        const val MIN_CHECKPOINT_GAP_MS = 9_000L
        const val MAX_CALIBRATION_CHECKPOINTS = 3
        const val MAX_INTRO_WAIT_MS = 45_000L

        val ACTIVE_CALIBRATION_STATES = setOf(
            OffsetCalibrationState.WAITING_CHECKPOINT,
            OffsetCalibrationState.CALIBRATING,
            OffsetCalibrationState.NEED_CONFIRMATION,
        )
        val TERMINAL_CALIBRATION_STATES = setOf(
            OffsetCalibrationState.LOCKED,
            OffsetCalibrationState.KEEP_ZERO,
            OffsetCalibrationState.DISABLED,
            OffsetCalibrationState.UNAVAILABLE,
        )
    }

    private fun publishStatus(snapshot: EngineStatusSnapshot) {
        currentStatus = snapshot
        callback.onStatusUpdated(snapshot)
    }
}
