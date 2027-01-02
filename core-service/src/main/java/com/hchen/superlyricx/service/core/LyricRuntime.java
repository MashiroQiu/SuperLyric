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

package com.hchen.superlyricx.service.core;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.MediaMetadata;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.RemoteException;
import android.os.SystemClock;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hchen.hooktool.reflect.Reflect;
import com.hchen.superlyricapi.ISuperLyricReceiver;
import com.hchen.superlyricapi.SuperLyricData;
import com.hchen.superlyricapi.model.Lyric;
import com.hchen.superlyricapi.model.State;
import com.hchen.superlyricapi.model.Stop;
import com.hchen.superlyricapi.model.StopReason;
import com.hchen.superlyricapi.v4.ILyricFrameListener;
import com.hchen.superlyricapi.wire.Frame;
import com.hchen.superlyricapi.wire.WireFormatException;
import com.hchen.superlyricx.audio.SystemAudioCapturer;
import com.hchen.superlyricx.kernel.metadata.MediaSnapshot;
import com.hchen.superlyricx.kernel.model.LyricDoc;
import com.hchen.superlyricx.kernel.orchestrate.PlaybackSignal;
import com.hchen.superlyricx.kernel.orchestrate.StopEvidence;
import com.hchen.superlyricx.kernel.orchestrate.StopGate;
import com.hchen.superlyricx.network.cache.LyricCacheStore;
import com.hchen.superlyricx.network.http.NetworkDiag;
import com.hchen.superlyricx.network.lyric.MultiSourceLyricFetcher;
import com.hchen.superlyricx.network.recognition.RecognitionOrchestrator;
import com.hchen.superlyricx.service.bridge.LyricDocAdapter;
import com.hchen.superlyricx.service.config.EngineLyricSource;
import com.hchen.superlyricx.service.config.EngineSettings;
import com.hchen.superlyricx.service.config.EngineStatusSnapshot;
import com.hchen.superlyricx.service.config.SlxLog;
import com.hchen.superlyricx.service.config.SlxPrefs;
import com.hchen.superlyricx.service.engine.UniversalLyricEngine;
import com.hchen.superlyricx.service.plugin.PluginCoordinator;
import com.hchen.superlyricx.service.publisher.PlaybackTracker;
import com.hchen.superlyricx.service.utils.ArtHashExtractor;
import com.hchen.superlyricx.service.utils.LyricSanitizer;
import com.hchen.superlyricx.service.utils.PlaybackStates;
import com.hchen.superlyricx.service.utils.PublishGuard;

import java.io.File;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Unified non-Binder lyric runtime in system_server.
 *
 * Core session state stores ONLY 4.0 {@link Lyric}. {@link SuperLyricData} appears strictly at
 * the 3.x inbound/outbound boundary via {@link LyricDocAdapter}.
 * Native SuperLyricApi publishers always take precedence over the universal metadata/audio engine.
 */
@SuppressWarnings("deprecation") // 3.x boundary: SuperLyricData inbound/outbound conversion only
@SuppressLint("RestrictedApi") // Server SPI: encodes/decodes SuperLyricApi wire Frame & State
public final class LyricRuntime {
    private static final String TAG = "SLX-Runtime";

    static final int RESULT_OK = 0;
    static final int RESULT_PAYLOAD_TOO_LARGE = 2;
    static final int RESULT_REJECTED = 3;
    static final int RESULT_REJECTED_TRACK_MISMATCH = 4;
    static final int RESULT_REJECTED_MALFORMED = 5;
    static final int RESULT_REJECTED_NOT_REGISTERED = 6;
    static final int RESULT_REJECTED_QUOTA = 7;

    private static final int MAX_PUBLISHER_PACKAGES = 32;
    private static final int MAX_PIDS_PER_PACKAGE = 8;
    private static final int MAX_CACHED_SESSIONS = 8;

    private final Object mAms;
    @Nullable
    private final Context mContext;
    private final Object mLock = new Object();

    private final ReceiverBroadcaster mReceivers = new ReceiverBroadcaster();
    private final FrameBroadcaster mFrames = new FrameBroadcaster();
    private final PlaybackTracker mTracker = new PlaybackTracker("SLX-Tracker");

    private final ConcurrentHashMap<String, Set<Integer>> mNativePublisherPids = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> mGenerations = new ConcurrentHashMap<>();
    private final AtomicLong mGenerationSeq = new AtomicLong();
    private final Set<String> mDisabledPlayStatePackages = ConcurrentHashMap.newKeySet();

    private final ConcurrentHashMap<String, Session> mSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, StopGate> mStopGates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, StopEvidence> mStopEvidence = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, StopReason> mPendingStopReasons = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, NotifSnapshot> mNotificationCache = new ConcurrentHashMap<>();

    @Nullable
    private volatile String mActivePublisher;
    private long mPlaySequence;
    @Nullable
    private volatile byte[] mLastStopFrame;
    @Nullable
    private volatile SystemPlayStateListener mPlayStateListener;
    @NonNull
    private volatile Supplier<EngineSettings> mSettingsSupplier = EngineSettings::new;
    @Nullable
    private final LyricCacheStore mCacheStore;
    @NonNull
    private final MultiSourceLyricFetcher mLyricFetcher;
    @NonNull
    private final PluginCoordinator mPluginCoordinator;
    @NonNull
    private final UniversalLyricEngine mUniversalEngine;

    private final ExecutorService mBroadcastExecutor = boundedSingleThread("SLX-Broadcaster", 32);
    private final ExecutorService mFrameExecutor = boundedSingleThread("SLX-FrameBroadcaster", 16);
    private final ScheduledExecutorService mStopConfirmer = Executors.newSingleThreadScheduledExecutor(
        daemonFactory("SLX-StopConfirm")
    );
    private final ExecutorService mDeathNotifier = Executors.newSingleThreadExecutor(
        daemonFactory("SLX-DeathNotice")
    );

    public LyricRuntime(@Nullable Object ams, @Nullable Context context) {
        this.mAms = ams;
        this.mContext = context;

        NetworkDiag.INSTANCE.setLogger(new NetworkDiag.Logger() {
            @Override
            public void d(@NonNull String tag, @NonNull String msg) {
                SlxLog.d(tag, msg);
            }

            @Override
            public void w(@NonNull String tag, @NonNull String msg, @Nullable Throwable t) {
                SlxLog.w(tag, msg, t);
            }
        });

        File cacheDir = resolveSystemCacheDir(context);
        this.mCacheStore = cacheDir != null ? new LyricCacheStore(cacheDir) : null;

        this.mLyricFetcher = MultiSourceLyricFetcher.createDefault(mCacheStore);
        RecognitionOrchestrator recognizer = RecognitionOrchestrator.createDefault(
            () -> mSettingsSupplier.get().getAuddApiKey(),
            mCacheStore
        );

        this.mPluginCoordinator = new PluginCoordinator(
            context,
            this::getUniversalEngine,
            this::isNativePublisher
        );

        this.mUniversalEngine = new UniversalLyricEngine(
            mLyricFetcher,
            recognizer,
            new com.hchen.superlyricx.audio.ProgressiveCaptureController(),
            uid -> SystemAudioCapturer.INSTANCE.openForUid(uid, mContext),
            () -> mSettingsSupplier.get(),
            new UniversalLyricEngine.Callback() {
                @Override
                public boolean isNativePublisher(@NonNull String packageName) {
                    return LyricRuntime.this.isNativePublisher(packageName);
                }

                @Override
                public long currentPlaybackPositionMs(@NonNull String packageName) {
                    synchronized (mLock) {
                        Session s = mSessions.get(packageName);
                        if (TextUtils.equals(mActivePublisher, packageName)
                            && s != null && s.fullLyric && s.lyric != null) {
                            return mTracker.rawPositionNow();
                        }
                        if (s != null && s.playbackState != null) {
                            return extrapolatePlaybackPositionMs(s.playbackState);
                        }
                        return 0L;
                    }
                }

                @Override
                public boolean isPlaying(@NonNull String packageName) {
                    synchronized (mLock) {
                        Session s = mSessions.get(packageName);
                        return s != null && s.isPlaying();
                    }
                }

                @Override
                public int uidForPackage(@NonNull String packageName) {
                    return resolveUidForPackage(packageName);
                }

                @Override
                public void onEngineTrackChanged(@NonNull String packageName) {
                    clearEngineLyricOnTrackSwitch(packageName);
                }

                @Override
                public void onEngineLyricResolved(@NonNull String packageName, @NonNull LyricDoc doc,
                                                  long offsetMs, @NonNull EngineLyricSource source) {
                    publishEngineLyric(packageName, doc, offsetMs);
                }

                @Override
                public void onEngineOffsetCalibrated(@NonNull String packageName, long offsetMs) {
                    applyEngineOffset(packageName, offsetMs);
                }

                @Override
                public void onStatusUpdated(@NonNull EngineStatusSnapshot snapshot) {
                    SlxLog.d(SlxLog.DIAG_TAG, "Status: pkg=" + snapshot.getActivePackage()
                        + " state=" + snapshot.getResolutionState()
                        + " src=" + snapshot.getLyricSource()
                        + " plugin=" + snapshot.getPluginId()
                        + " polluted=" + snapshot.getPollutionDetected()
                        + " offsetMs=" + snapshot.getOffsetMs());
                }
            },
            System::currentTimeMillis,
            Executors.newFixedThreadPool(2, daemonFactory("SLX-Fetch")),
            Executors.newSingleThreadExecutor(daemonFactory("SLX-Audio")),
            mPluginCoordinator,
            Executors.newSingleThreadScheduledExecutor(daemonFactory("SLX-PluginHold")),
            key -> mCacheStore != null ? mCacheStore.getVerifiedOffset(key) : null,
            (key, offset) -> {
                if (mCacheStore != null) mCacheStore.putVerifiedOffset(key, offset);
                return kotlin.Unit.INSTANCE;
            }
        );

        this.mTracker.setOnProgressAdvanceListener(this::onLineAdvanced);
    }

    public void setSettingsSupplier(@NonNull Supplier<EngineSettings> supplier) {
        this.mSettingsSupplier = supplier;
    }

    private volatile boolean mRetired;
    private byte[] mPendingNativeFrame;
    private String mPendingPublisher;
    private int mPendingPid;

    Bundle retireAndSave() {
        mRetired = true;
        Bundle state = new Bundle();
        synchronized (mLock) {
            String active = mActivePublisher;
            Session session = active == null ? null : mSessions.get(active);
            if (session != null && session.nativePublished && session.fullLyric && session.lyric != null) {
                long position = Math.max(0L, mTracker.positionNow());
                State snapshot = buildStateLocked(session, session.lyric.indexAt(position), position);
                state.putByteArray("nativeFrame", encode(Frame.full(session.lyric, snapshot, active)));
                state.putString("active", active);
                state.putInt("pid", session.publishingPid);
            }
        }
        if (mPlayStateListener != null) mPlayStateListener.closeForReload();
        mPluginCoordinator.closeForReload();
        mUniversalEngine.closeForReload();
        mTracker.closeForReload();
        mStopConfirmer.shutdownNow();
        mDeathNotifier.shutdownNow();
        mBroadcastExecutor.shutdownNow();
        mFrameExecutor.shutdownNow();
        if (mCacheStore != null) mCacheStore.closeForReload();

        state.putBundle("frames", mFrames.retire());
        state.putBundle("receivers", mReceivers.retire());
        Bundle publishers = new Bundle();
        mNativePublisherPids.forEach((pkg, pids) ->
            publishers.putIntArray(pkg, pids.stream().mapToInt(Integer::intValue).toArray()));
        state.putBundle("publishers", publishers);
        state.putStringArray("disabled", mDisabledPlayStatePackages.toArray(new String[0]));
        return state;
    }

    // Rebuild playback from live MediaSessions. Never replay a cached song from a previous player.
    void restoreForReload(Bundle state) {
        mFrames.restore(state.getBundle("frames"));
        mReceivers.restore(state.getBundle("receivers"));
        Bundle publishers = state.getBundle("publishers");
        if (publishers == null) return;
        for (String pkg : publishers.keySet()) {
            int[] pids = publishers.getIntArray(pkg);
            if (pids == null) continue;
            int uid = resolveUidForPackage(pkg);
            for (int pid : pids) {
                if (pkg.equals(packageNameForPid(pid))) ensureNativePublisher(pid, pkg, uid);
            }
        }
        String active = state.getString("active");
        int pid = state.getInt("pid");
        if (active != null && isNativePublisherProcess(active, pid)) {
            mPendingNativeFrame = state.getByteArray("nativeFrame");
            mPendingPublisher = active;
            mPendingPid = pid;
        }
        String[] disabled = state.getStringArray("disabled");
        if (disabled != null) {
            for (String pkg : disabled) if (isNativePublisher(pkg)) mDisabledPlayStatePackages.add(pkg);
        }
    }

    public void setSystemPlayStateListener(@Nullable SystemPlayStateListener listener) {
        this.mPlayStateListener = listener;
    }

    @NonNull
    public EngineStatusSnapshot currentEngineStatus() {
        return mUniversalEngine.currentStatus();
    }

    public boolean clearCaches() {
        mLyricFetcher.clearMemoryCache();
        return mCacheStore == null || mCacheStore.clearAll();
    }

    @NonNull
    private UniversalLyricEngine getUniversalEngine() {
        return mUniversalEngine;
    }

    @NonNull
    public PluginCoordinator getPluginCoordinator() {
        return mPluginCoordinator;
    }

    public void reloadPlugins() {
        mPluginCoordinator.reloadRegistry();
    }

    public void reloadPlugins(@Nullable String registryJson) {
        if (registryJson != null) {
            mPluginCoordinator.applyRegistryJson(registryJson);
        } else {
            mPluginCoordinator.reloadRegistry();
        }
    }

    @NonNull
    public String getPluginRuntimeStatesJson() {
        return mPluginCoordinator.getRuntimeStatesJson();
    }

    // ---- Native publisher registration & status ----

    public boolean isNativePublisher(@NonNull String packageName) {
        Set<Integer> pids = mNativePublisherPids.get(packageName);
        return pids != null && !pids.isEmpty();
    }

    boolean isNativePublisherProcess(@NonNull String packageName, int pid) {
        Set<Integer> pids = mNativePublisherPids.get(packageName);
        return pids != null && pids.contains(pid);
    }

    boolean isSystemPlayStateListenerDisabled(@NonNull String packageName) {
        return mDisabledPlayStatePackages.contains(packageName);
    }

    public boolean isPackageBlacklisted(@NonNull String packageName) {
        if (packageName.isEmpty() || SlxPrefs.INSTANCE.getPROTECTED_CORE_PACKAGES().contains(packageName)) {
            return false;
        }
        return mSettingsSupplier.get().getBlacklistedPackages().contains(packageName);
    }

    public void onPackagesBlacklisted(@NonNull Set<String> packages) {
        if (packages.isEmpty()) return;
        for (String pkg : packages) {
            if (pkg == null || pkg.isEmpty() || SlxPrefs.INSTANCE.getPROTECTED_CORE_PACKAGES().contains(pkg)) {
                continue;
            }
            cancelPendingStop(pkg);
            byte[] stopFrame = null;
            boolean wasActive;
            synchronized (mLock) {
                wasActive = clearSessionLocked(pkg, StopReason.CLEARED);
                mSessions.remove(pkg);
                mNotificationCache.remove(pkg);
                mStopGates.remove(pkg);
                mStopEvidence.remove(pkg);
                mPendingStopReasons.remove(pkg);
                if (wasActive) {
                    stopFrame = encode(Frame.stop(new Stop(null, StopReason.CLEARED, pkg)));
                    if (stopFrame != null) mLastStopFrame = stopFrame;
                }
            }
            if (wasActive) {
                SlxLog.i(TAG, "Cleared active lyric for newly blacklisted package: pkg=" + pkg);
                SuperLyricData empty = new SuperLyricData();
                notifyReceiver(pkg, "onStop", cap -> empty,
                    (receiver, publisher, payload) -> receiver.onStop(publisher, payload));
                notifyFrames(pkg, stopFrame);
            }
        }
    }

    public void onPackagesUnblacklisted(@NonNull Set<String> packages) {
        SystemPlayStateListener listener = mPlayStateListener;
        if (packages.isEmpty() || listener == null) return;
        for (String pkg : packages) {
            if (pkg == null || pkg.isEmpty() || isPackageBlacklisted(pkg)) continue;
            listener.syncCurrentStateForPackage(pkg);
        }
    }

    private synchronized int ensureNativePublisher(int pid, @NonNull String packageName, int uid) {
        Set<Integer> pids = mNativePublisherPids.get(packageName);
        if (pids != null && pids.contains(pid)) return RESULT_OK;
        if (!AccessPolicy.allowsLegacy(uid) && !AccessPolicy.allowsV4(uid)) {
            return RESULT_REJECTED_NOT_REGISTERED;
        }
        if (pids == null) {
            if (mNativePublisherPids.size() >= MAX_PUBLISHER_PACKAGES) return RESULT_REJECTED_QUOTA;
            pids = ConcurrentHashMap.newKeySet();
            mNativePublisherPids.put(packageName, pids);
        } else if (pids.size() >= MAX_PIDS_PER_PACKAGE) {
            return RESULT_REJECTED_QUOTA;
        }
        pids.add(pid);
        mGenerations.put(packageName, mGenerationSeq.incrementAndGet());
        if (mPlayStateListener != null) {
            mPlayStateListener.syncCurrentStateForPackage(packageName);
        }
        return RESULT_OK;
    }

    void registerPublisher(int pid, @NonNull String packageName, int uid) {
        if (packageName.isEmpty()) return;
        ensureNativePublisher(pid, packageName, uid);
    }

    void unregisterPublisher(int pid, @NonNull String packageName) {
        if (packageName.isEmpty()) return;
        removeNativePublisherProcess(packageName, pid);
    }

    boolean isPublisherRegistered(int pid, @NonNull String packageName) {
        return isNativePublisherProcess(packageName, pid);
    }

    void setSystemPlayStateListenerEnabled(int pid, @NonNull String packageName, boolean enabled) {
        if (!isNativePublisherProcess(packageName, pid)) return;
        if (enabled) mDisabledPlayStatePackages.remove(packageName);
        else mDisabledPlayStatePackages.add(packageName);
    }

    // ---- 3.x inbound ----

    void sendLyric(int pid, @NonNull String packageName, int uid, @Nullable SuperLyricData data) {
        if (data == null || packageName.isEmpty() || isPackageBlacklisted(packageName)) return;
        if (ensureNativePublisher(pid, packageName, uid) != RESULT_OK) return;

        Lyric incoming = LyricSanitizer.sanitizeLyric(LyricDocAdapter.fromLegacy(data));
        if (incoming == null) return;

        mUniversalEngine.onNativePublisherActive(packageName, incoming.getTitle(), incoming.getArtist());
        cancelPendingStop(packageName);

        boolean full = data.hasAllLyrics();
        long position = Math.max(0L, data.getPosition());
        boolean shouldBroadcast;
        boolean fullSource;
        int index;
        Lyric lyric;
        byte[] frame = null;

        synchronized (mLock) {
            Session session = getOrCreateSessionLocked(packageName);
            session.publishingPid = pid;
            session.nativePublished = true;
            evidence(packageName).record();

            if (full) {
                session.lyric = LyricDocAdapter.withDuration(incoming, session.durationMs);
                session.fullLyric = true;
                session.positionMs = position;
                lyric = session.lyric;
                index = legacyIndex(lyric, data.hasCurrentLyricIndex()
                    ? data.getCurrentLyricIndex() : lyric.indexAt(position));
                fullSource = true;
                shouldBroadcast = claimActiveLocked(packageName);
                if (shouldBroadcast) {
                    mTracker.setLyrics(lyric);
                    mTracker.setOffsetMs(0L);
                    if (data.hasPosition()) mTracker.onSessionPositionSynced(position);
                    if (session.playbackState != null
                        && session.playbackState.getState() != PlaybackState.STATE_NONE) {
                        mTracker.onPlaybackStateChanged(session.playbackState);
                    }
                    frame = encode(Frame.full(lyric, buildStateLocked(session, index, position), packageName));
                }
            } else if (session.fullLyric && session.lyric != null) {
                if (data.hasLyricId() && !TextUtils.equals(data.getLyricId(), session.lyric.getId())) {
                    return;
                }
                lyric = session.lyric;
                session.positionMs = position;
                index = legacyIndex(lyric, data.hasCurrentLyricIndex()
                    ? data.getCurrentLyricIndex() : lyric.indexAt(position));
                fullSource = true;
                shouldBroadcast = claimActiveLocked(packageName);
                if (shouldBroadcast) {
                    if (data.hasPosition()) mTracker.onSessionPositionSynced(position);
                    frame = encode(Frame.state(buildStateLocked(session, index, position), packageName));
                }
            } else {
                session.lyric = LyricDocAdapter.withDuration(incoming, session.durationMs);
                session.fullLyric = false;
                session.positionMs = position;
                lyric = session.lyric;
                index = 0;
                fullSource = false;
                shouldBroadcast = claimActiveLocked(packageName);
                if (shouldBroadcast) {
                    mTracker.setLyrics(null);
                    frame = encode(Frame.full(lyric, buildStateLocked(session, 0, position), packageName));
                }
            }
        }

        if (!shouldBroadcast) return;
        mLastStopFrame = null;
        notifyLegacyLyric(packageName, lyric, index, position, fullSource);
        notifyFrames(packageName, frame);
    }

    void sendStop(int pid, @NonNull String packageName, @Nullable SuperLyricData data) {
        if (data == null || !isNativePublisherProcess(packageName, pid)) return;
        cancelPendingStop(packageName);
        byte[] stopFrame = null;
        boolean wasActive;
        synchronized (mLock) {
            wasActive = clearSessionLocked(packageName, StopReason.STOPPED);
            if (wasActive) {
                stopFrame = encode(Frame.stop(new Stop(lyricIdLocked(packageName), StopReason.STOPPED, packageName)));
                if (stopFrame != null) mLastStopFrame = stopFrame;
            }
        }
        if (wasActive) {
            notifyReceiver(packageName, "onStop", cap -> data,
                (receiver, publisher, payload) -> receiver.onStop(publisher, payload));
            notifyFrames(packageName, stopFrame);
        }
    }

    // ---- 4.0 inbound ----

    int publishFrame(int pid, @NonNull String packageName, int uid, @Nullable byte[] raw) {
        if (packageName.isEmpty()) return RESULT_REJECTED_NOT_REGISTERED;
        if (isPackageBlacklisted(packageName)) return RESULT_REJECTED;
        if (raw == null || raw.length == 0) return RESULT_REJECTED_MALFORMED;
        if (raw.length > Frame.MAX_SIZE) return RESULT_PAYLOAD_TOO_LARGE;

        Frame frame;
        try {
            frame = Frame.decode(raw);
        } catch (WireFormatException e) {
            return RESULT_REJECTED_MALFORMED;
        } catch (Throwable t) {
            return RESULT_REJECTED_MALFORMED;
        }
        if (frame.getKind() != Frame.Kind.FULL || frame.getDoc() == null) {
            return RESULT_REJECTED_MALFORMED;
        }

        int reg = ensureNativePublisher(pid, packageName, uid);
        if (reg != RESULT_OK) return reg;

        Lyric cleanLyric = LyricSanitizer.sanitizeLyric(frame.getDoc());
        if (cleanLyric == null || cleanLyric.getTitle().trim().isEmpty()) {
            return RESULT_REJECTED_MALFORMED;
        }

        mUniversalEngine.onNativePublisherActive(packageName, cleanLyric.getTitle(), cleanLyric.getArtist());
        cancelPendingStop(packageName);

        boolean shouldBroadcast;
        byte[] fullFrame;
        long position;
        int index;

        synchronized (mLock) {
            Session session = getOrCreateSessionLocked(packageName);
            if (!PublishGuard.matches(cleanLyric.getTitle(), cleanLyric.getDuration(),
                session.title, session.durationMs)) {
                return RESULT_REJECTED_TRACK_MISMATCH;
            }

            cleanLyric = LyricDocAdapter.withDuration(cleanLyric, session.durationMs);
            position = Math.max(0L, mTracker.positionNow());
            index = cleanLyric.indexAt(position);
            PlaybackState state = session.playbackState;
            State snapshot = new State(cleanLyric.getId(), index, position,
                mTracker.currentSpeed(),
                PlaybackStates.toV4(state != null ? state.getState() : PlaybackState.STATE_NONE),
                SystemClock.elapsedRealtime());
            fullFrame = encode(Frame.full(cleanLyric, snapshot, packageName));
            if (fullFrame == null) return RESULT_PAYLOAD_TOO_LARGE;

            session.publishingPid = pid;
            session.nativePublished = true;
            evidence(packageName).record();
            session.lyric = cleanLyric;
            session.fullLyric = true;
            session.positionMs = position;
            shouldBroadcast = claimActiveLocked(packageName);
            if (shouldBroadcast) {
                mTracker.setLyrics(cleanLyric);
                mTracker.setOffsetMs(0L);
                if (state != null && state.getState() != PlaybackState.STATE_NONE) {
                    mTracker.onPlaybackStateChanged(state);
                }
            }
        }

        if (!shouldBroadcast) return RESULT_OK;
        mLastStopFrame = null;
        notifyLegacyLyric(packageName, cleanLyric, index, position, true);
        notifyFrames(packageName, fullFrame);
        return RESULT_OK;
    }

    void clearFrame(int pid, @NonNull String packageName) {
        if (packageName.isEmpty() || !isNativePublisherProcess(packageName, pid)) return;
        cancelPendingStop(packageName);
        byte[] stopFrame = null;
        boolean wasActive;
        synchronized (mLock) {
            wasActive = clearSessionLocked(packageName, StopReason.CLEARED);
            if (wasActive) {
                stopFrame = encode(Frame.stop(new Stop(lyricIdLocked(packageName), StopReason.CLEARED, packageName)));
                if (stopFrame != null) mLastStopFrame = stopFrame;
            }
        }
        if (wasActive) {
            SuperLyricData empty = new SuperLyricData();
            notifyReceiver(packageName, "onStop", cap -> empty,
                (receiver, publisher, payload) -> receiver.onStop(publisher, payload));
            notifyFrames(packageName, stopFrame);
        }
    }

    // ---- Universal Engine publish path ----

    void clearEngineLyricOnTrackSwitch(@NonNull String packageName) {
        if (isNativePublisher(packageName)) return;
        byte[] stopFrame = null;
        boolean notifyCleared = false;
        synchronized (mLock) {
            Session session = mSessions.get(packageName);
            if (session == null || session.nativePublished || session.lyric == null) return;
            String oldId = session.lyric.getId();
            session.lyric = null;
            session.fullLyric = false;
            session.positionMs = 0L;
            if (TextUtils.equals(mActivePublisher, packageName)) {
                mTracker.stop();
                mTracker.setLyrics(null);
                stopFrame = encode(Frame.stop(new Stop(oldId, StopReason.CLEARED, packageName)));
                if (stopFrame != null) mLastStopFrame = stopFrame;
                notifyCleared = true;
            }
        }
        if (notifyCleared) {
            SlxLog.d(TAG, "Cleared stale lyric on track switch: pkg=" + packageName);
            SuperLyricData empty = new SuperLyricData();
            notifyReceiver(packageName, "onStop", cap -> empty,
                (receiver, publisher, payload) -> receiver.onStop(publisher, payload));
            notifyFrames(packageName, stopFrame);
        }
    }

    void applyEngineOffset(@NonNull String packageName, long offsetMs) {
        if (isPackageBlacklisted(packageName)) return;
        Lyric lyric = null;
        int index = -1;
        long position = 0L;
        byte[] stateFrame = null;
        synchronized (mLock) {
            if (!TextUtils.equals(mActivePublisher, packageName) || isNativePublisher(packageName)) return;
            Session session = mSessions.get(packageName);
            if (session == null || !session.fullLyric || session.lyric == null) return;
            session.offsetMs = offsetMs;
            mTracker.setOffsetMs(offsetMs);
            lyric = session.lyric;
            position = Math.max(0L, mTracker.positionNow());
            index = lyric.indexAt(position);
            session.positionMs = position;
            stateFrame = encode(Frame.state(buildStateLocked(session, index, position), packageName));
        }
        SlxLog.i(TAG, "Applied calibrated offset: pkg=" + packageName + " offsetMs=" + offsetMs
            + " pos=" + position + " index=" + index);
        if (lyric != null) {
            mLastStopFrame = null;
            notifyLegacyLyric(packageName, lyric, index, position, true);
            notifyFrames(packageName, stateFrame);
        }
    }

    void publishEngineLyric(@NonNull String packageName, @NonNull LyricDoc doc, long offsetMs) {
        if (isNativePublisher(packageName) || isPackageBlacklisted(packageName)) return;
        Lyric converted = LyricSanitizer.sanitizeLyric(LyricDocAdapter.toLyric(doc));
        if (converted == null) return;

        cancelPendingStop(packageName);
        mGenerations.putIfAbsent(packageName, mGenerationSeq.incrementAndGet());

        boolean shouldBroadcast;
        boolean syncPlayState = false;
        byte[] fullFrame;
        long position;
        int index;

        synchronized (mLock) {
            Session session = getOrCreateSessionLocked(packageName);
            converted = LyricDocAdapter.withDuration(converted, session.durationMs);
            // Handback already sent the retained document. Revalidating it in the
            // engine must not reset the line timer or send another full Binder frame.
            if (packageName.equals(mActivePublisher) && session.isPlaying() && session.fullLyric
                && !session.nativePublished && !session.replayOnPlay && session.offsetMs == offsetMs
                && converted.equals(session.lyric)) return;
            session.offsetMs = offsetMs;
            session.lyric = converted;
            session.fullLyric = true;
            session.nativePublished = false;
            evidence(packageName).record();

            shouldBroadcast = claimActiveLocked(packageName);
            if (shouldBroadcast) {
                mTracker.setLyrics(converted);
                mTracker.setOffsetMs(offsetMs);
                if (session.playbackState != null
                    && session.playbackState.getState() != PlaybackState.STATE_NONE) {
                    mTracker.onPlaybackStateChanged(session.playbackState);
                }
                syncPlayState = mPlayStateListener != null;
            }
            position = Math.max(0L, mTracker.positionNow());
            index = converted.indexAt(position);
            session.positionMs = position;
            fullFrame = encode(Frame.full(converted, buildStateLocked(session, index, position), packageName));
        }

        if (!shouldBroadcast) {
            SlxLog.d(TAG, "publishEngineLyric cached (inactive): pkg=" + packageName
                + " active=" + mActivePublisher);
            return;
        }
        boolean wordTimed = converted.getLines().stream()
            .anyMatch(l -> l.getWords() != null && !l.getWords().isEmpty());
        SlxLog.i(TAG, "Published engine lyric: pkg=" + packageName
            + " title=\"" + converted.getTitle() + "\" lines=" + converted.getLineCount()
            + " wordTimed=" + wordTimed + " pos=" + position + "ms index=" + index
            + " offsetMs=" + offsetMs);
        mLastStopFrame = null;
        notifyLegacyLyric(packageName, converted, index, position, true);
        notifyFrames(packageName, fullFrame);
        if (syncPlayState && mPlayStateListener != null) {
            mPlayStateListener.syncCurrentStateForPackage(packageName);
        }
    }

    // ---- System MediaSession & Notification ingestion ----

    public void onNotificationPosted(@NonNull String packageName, @Nullable String title,
                                     @Nullable String text, @Nullable String subText) {
        if (mRetired) return;
        if (packageName.isEmpty() || isPackageBlacklisted(packageName)) return;
        mNotificationCache.put(packageName, new NotifSnapshot(title, text, subText));
    }

    public void onSystemMetadataChanged(@NonNull String packageName, @Nullable MediaMetadata metadata) {
        if (mRetired) return;
        if (metadata == null || packageName.isEmpty()
            || isSystemPlayStateListenerDisabled(packageName)
            || isPackageBlacklisted(packageName)) return;

        String mediaId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        String title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE);
        String displayTitle = metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        String displaySubtitle = metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
        String artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST);
        String albumArtist = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
        String album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM);
        long duration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION);

        long positionMs;
        synchronized (mLock) {
            Session session = getOrCreateSessionLocked(packageName);
            // The universal engine handles one player at a time. Late metadata from
            // an idle session must not replace the playing session's lookup.
            String active = mActivePublisher;
            if (active != null && !active.equals(packageName) && !isNativePublisher(packageName)) {
                Session current = mSessions.get(active);
                if (current != null && current.holdsFocus()) {
                    // A different song must not be replayed from the background player's cache.
                    if (session.lyric != null && !session.nativePublished && (
                        !PublishGuard.matches(title, duration,
                            session.title != null ? session.title : session.lyric.getTitle(),
                            session.durationMs > 0 ? session.durationMs : session.lyric.getDuration())
                        || differs(artist, session.artist != null ? session.artist : session.lyric.getArtist())
                        || differs(album, session.album != null ? session.album : session.lyric.getAlbum())
                        || differs(mediaId, session.mediaId))) {
                        session.lyric = null;
                        session.fullLyric = false;
                        session.positionMs = 0L;
                    }
                    return;
                }
            }
            cancelPendingStop(packageName);
            session.artist = artist;
            session.album = album;
            session.mediaId = mediaId;
            session.title = title;
            session.durationMs = Math.max(0L, duration);
            evidence(packageName).record();
            if (session.lyric != null && session.lyric.getDuration() <= 0L && duration > 0L) {
                session.lyric = LyricDocAdapter.withDuration(session.lyric, duration);
            }
            positionMs = session.playbackState != null
                ? extrapolatePlaybackPositionMs(session.playbackState) : -1L;
        }

        if (isNativePublisher(packageName)) {
            // A native publisher may only send a full document at track start. Reuse it once,
            // only after fresh metadata confirms the same track and the original PID is alive.
            byte[] pending;
            int pid;
            synchronized (mLock) {
                if (mPendingNativeFrame == null || !packageName.equals(mPendingPublisher)) return;
                pending = mPendingNativeFrame;
                mPendingNativeFrame = null;
                pid = mPendingPid;
                Session current = mSessions.get(packageName);
                if (current == null || current.lyric != null || !packageName.equals(mActivePublisher)
                    || title == null || title.trim().isEmpty() || !isNativePublisherProcess(packageName, pid)) return;
            }
            // publishFrame checks the restored title and duration against this session.
            publishFrame(pid, packageName, resolveUidForPackage(packageName), pending);
            return;
        }

        long artHash = ArtHashExtractor.hashOf(metadata);
        NotifSnapshot notif = mNotificationCache.get(packageName);
        MediaSnapshot snap = new MediaSnapshot(
            packageName,
            mediaId,
            title,
            displayTitle,
            displaySubtitle,
            artist,
            albumArtist,
            album,
            Math.max(0L, duration),
            positionMs,
            artHash,
            notif != null ? notif.title : null,
            notif != null ? notif.text : null,
            notif != null ? notif.subText : null,
            SystemClock.elapsedRealtime()
        );
        SlxLog.d(TAG, "Metadata: pkg=" + packageName + " title=\"" + title
            + "\" artist=\"" + artist + "\" dur=" + duration + "ms pos=" + positionMs + "ms");
        mUniversalEngine.onMediaSnapshot(snap);
    }

    private static boolean differs(@Nullable String incoming, @Nullable String stored) {
        return incoming != null && !incoming.isBlank() && stored != null && !stored.isBlank()
            && !incoming.trim().equalsIgnoreCase(stored.trim());
    }

    // A controller read describes the current state. It is not a live stop event.
    void onSystemSessionSynced(@NonNull String packageName, @Nullable PlaybackState state,
                               @Nullable MediaMetadata metadata) {
        onSystemSessionSynced(packageName, state, metadata, false);
    }

    void onSystemSessionSynced(@NonNull String packageName, @Nullable PlaybackState state,
                               @Nullable MediaMetadata metadata, boolean joining) {
        if (state != null) applyPlaybackState(packageName, state, true, joining);
        // Re-reading the same metadata must not cancel a genuine stop confirmation.
        if (metadata == null || mPendingStopReasons.containsKey(packageName)) return;
        onSystemMetadataChanged(packageName, metadata);
    }

    public void onSystemPlaybackStateChanged(@NonNull String packageName, @NonNull PlaybackState state) {
        applyPlaybackState(packageName, state, false, false);
    }

    private static boolean terminal(int state) {
        return state == PlaybackState.STATE_STOPPED || state == PlaybackState.STATE_ERROR;
    }

    private void applyPlaybackState(@NonNull String packageName, @NonNull PlaybackState state,
                                    boolean snapshot, boolean joining) {
        if (mRetired) return;
        if (packageName.isEmpty()
            || isSystemPlayStateListenerDisabled(packageName)
            || isPackageBlacklisted(packageName)) return;

        SlxLog.d(TAG, "PlaybackState: pkg=" + packageName + " state=" + state.getState()
            + " pos=" + state.getPosition() + "ms speed=" + state.getPlaybackSpeed()
            + " updated=" + state.getLastPositionUpdateTime());

        Lyric lyricToNotify = null;
        boolean stopPrevious = false;
        String previousPublisher = null;
        boolean notifyResumed = false;
        boolean refreshMetadata = false;

        synchronized (mLock) {
            Session session = getOrCreateSessionLocked(packageName);
            int previous = session.playbackState == null ? PlaybackState.STATE_NONE : session.playbackState.getState();
            boolean wasInactive = previous == PlaybackState.STATE_NONE || terminal(previous);
            boolean statusOnly = terminal(state.getState()) && (snapshot || wasInactive);
            if (terminal(state.getState())) session.replayOnPlay = true;
            if (state.getState() == PlaybackState.STATE_PAUSED || terminal(state.getState())
                || state.getState() == PlaybackState.STATE_NONE) session.startedOrder = 0L;
            session.playbackState = state;
            if (!statusOnly) applyStopSignalLocked(packageName, state.getState());

            switch (state.getState()) {
                case PlaybackState.STATE_PLAYING -> {
                    boolean started = session.startedOrder == 0L;
                    if (started) session.startedOrder = ++mPlaySequence;
                    boolean switching = !packageName.equals(mActivePublisher);
                    // Clock ticks and passive controller reads must not compete with
                    // the latest real play transition. Keep their clocks for handback.
                    if (switching && mActivePublisher != null && ((snapshot && !joining) || !started)) {
                        Session current = mSessions.get(mActivePublisher);
                        if (current != null && current.holdsFocus()) return;
                    }
                    notifyResumed = previous != PlaybackState.STATE_PLAYING || switching;
                    refreshMetadata = !snapshot && started && (switching || session.lyric == null)
                        && !isNativePublisher(packageName);
                    if (switching) {
                        previousPublisher = mActivePublisher;
                        activateLocked(session);
                        lyricToNotify = session.lyric;
                        stopPrevious = lyricToNotify == null && previousPublisher != null;
                    } else {
                        if (session.fullLyric) mTracker.onPlaybackStateChanged(state);
                        // After a cold/stopped start the receiver may not have a document.
                        // Ordinary pause/resume only needs the clock update.
                        if ((wasInactive || session.replayOnPlay) && session.lyric != null) {
                            lyricToNotify = session.lyric;
                        }
                    }
                    session.replayOnPlay = false;
                }
                case PlaybackState.STATE_PAUSED -> {
                    if (TextUtils.equals(mActivePublisher, packageName) && session.fullLyric) {
                        mTracker.onPlaybackStateChanged(state);
                    }
                    mUniversalEngine.onPlaybackPausedOrStopped(packageName);
                }
                case PlaybackState.STATE_STOPPED, PlaybackState.STATE_ERROR -> {
                    if (TextUtils.equals(mActivePublisher, packageName) && session.fullLyric) {
                        mTracker.onPlaybackStateChanged(state);
                    }
                    if (!wasInactive) mUniversalEngine.onPlaybackPausedOrStopped(packageName);
                }
                case PlaybackState.STATE_NONE -> {
                }
                default -> {
                    if (TextUtils.equals(mActivePublisher, packageName) && session.fullLyric) {
                        mTracker.onPlaybackStateChanged(state);
                    }
                }
            }
        }

        if ((state.getState() == PlaybackState.STATE_PAUSED || terminal(state.getState()))
            && resumeRemainingPlayer(packageName)) return;
        if (stopPrevious && previousPublisher != null) {
            notifyStop(previousPublisher, StopReason.STOPPED);
        }
        if (lyricToNotify != null) {
            notifyFullActiveSnapshot(packageName, lyricToNotify);
        } else {
            broadcastStateFrame(packageName);
        }
        if (notifyResumed) mUniversalEngine.onPlaybackResumed(packageName);
        SystemPlayStateListener listener = mPlayStateListener;
        if (refreshMetadata && listener != null) listener.syncCurrentStateForPackage(packageName);
    }

    private void activateLocked(@NonNull Session session) {
        mActivePublisher = session.packageName;
        session.replayOnPlay = false;
        mTracker.stop();
        mTracker.setLyrics(session.fullLyric ? session.lyric : null);
        if (session.fullLyric && session.lyric != null) {
            mTracker.setOffsetMs(session.nativePublished ? 0L : session.offsetMs);
            mTracker.onPlaybackStateChanged(session.playbackState);
        }
    }

    // Called only on departure, never from a timer. A still-playing controller may
    // send no further event until the next seek, so restore its clock immediately.
    private boolean resumeRemainingPlayer(@Nullable String leaving) {
        Session next = null;
        Lyric lyric;
        synchronized (mLock) {
            if (mRetired || !TextUtils.equals(leaving, mActivePublisher)) return false;
            Session current = leaving == null ? null : mSessions.get(leaving);
            if (current != null && current.holdsFocus()) return false;
            for (Session candidate : mSessions.values()) {
                String pkg = candidate.packageName;
                if (!candidate.isPlaying() || mPendingStopReasons.containsKey(pkg)
                    || isSystemPlayStateListenerDisabled(pkg) || isPackageBlacklisted(pkg)) continue;
                if (next == null || candidate.startedOrder > next.startedOrder) next = candidate;
            }
            if (next == null) return false;
            activateLocked(next);
            lyric = next.lyric;
        }
        String pkg = next.packageName;
        if (lyric != null) notifyFullActiveSnapshot(pkg, lyric);
        else if (leaving != null) notifyStop(leaving, StopReason.STOPPED);
        mUniversalEngine.onPlaybackResumed(pkg);
        SystemPlayStateListener listener = mPlayStateListener;
        if (listener != null) listener.syncCurrentStateForPackage(pkg);
        return true;
    }

    public void onSystemSessionDestroyed(@NonNull String packageName) {
        if (mRetired) return;
        if (packageName.isEmpty()) return;
        mUniversalEngine.onPlaybackPausedOrStopped(packageName);
        synchronized (mLock) {
            Session session = mSessions.get(packageName);
            if (session != null) {
                session.playbackState = null;
                session.startedOrder = 0L;
            }
            if (gate(packageName).onSignal(PlaybackSignal.SESSION_GONE) == StopGate.Decision.ARMED) {
                mPendingStopReasons.put(packageName, StopReason.STOPPED);
                evidence(packageName).snapshot();
            }
        }
        resumeRemainingPlayer(packageName);
    }

    public void onProcessDied(@NonNull String packageName, int pid) {
        if (mRetired) return;
        if (packageName.isEmpty()) return;
        boolean wasNative = isNativePublisherProcess(packageName, pid);
        boolean lastNativePid = wasNative && removeNativePublisherProcess(packageName, pid);
        boolean hasOtherProcess = mAms != null && hasRunningProcessForPackage(packageName, pid);
        boolean wasActive = false;

        synchronized (mLock) {
            Session session = mSessions.get(packageName);
            boolean shouldClearSession;
            if (wasNative) {
                shouldClearSession = lastNativePid || (session != null && session.publishingPid == pid);
            } else {
                // Only tear down non-native media sessions when the package has no remaining live process
                // (avoids false stops when a secondary :push / :ui process is reclaimed by LMK).
                shouldClearSession = !hasOtherProcess && (session != null || TextUtils.equals(mActivePublisher, packageName));
            }
            if (!shouldClearSession) return;

            if (session != null) {
                session.publishingPid = 0;
                session.clear();
            }
            if (!hasOtherProcess || lastNativePid || !wasNative) {
                mSessions.remove(packageName);
                mNotificationCache.remove(packageName);
                mStopGates.remove(packageName);
                mStopEvidence.remove(packageName);
                mPendingStopReasons.remove(packageName);
                mUniversalEngine.onSessionCleared(packageName);
            }
            if (TextUtils.equals(mActivePublisher, packageName)) {
                mActivePublisher = null;
                mTracker.stop();
                mTracker.setLyrics(null);
                wasActive = true;
            }
        }

        if (wasActive) {
            mDeathNotifier.execute(() -> {
                if (mActivePublisher != null) return;
                notifyStop(packageName, StopReason.PROCESS_DIED);
                resumeRemainingPlayer(null);
            });
        }
    }

    // ---- Subscriber APIs (3.x & 4.0) ----

    int registerFrameListener(@NonNull ILyricFrameListener listener, int uid, int pid,
                              @NonNull String packageName) {
        int result = mFrames.register(listener, uid, pid, packageName);
        if (result != FrameBroadcaster.REGISTER_OK) return result;
        mFrameExecutor.execute(() -> {
            byte[] initial = latestFrame();
            if (initial != null) mFrames.deliver(listener, initial);
        });
        return FrameBroadcaster.REGISTER_OK;
    }

    void unregisterFrameListener(@NonNull ILyricFrameListener listener, int pid, @NonNull String packageName) {
        mFrames.unregister(listener, pid, packageName);
    }

    boolean isFrameListenerRegistered(@NonNull ILyricFrameListener listener) {
        return mFrames.isRegistered(listener);
    }

    @Nullable
    byte[] latestFrame() {
        String candidate = mActivePublisher;
        boolean candidateDead = candidate != null && mAms != null && !hasRunningProcessForPackage(candidate, -1);
        String deadPublisher = null;
        byte[] result;
        synchronized (mLock) {
            if (candidateDead && TextUtils.equals(mActivePublisher, candidate)) {
                deadPublisher = purgeDeadActivePublisherLocked(candidate);
            }
            String active = mActivePublisher;
            if (active == null) {
                result = mLastStopFrame;
            } else {
                Session session = mSessions.get(active);
                if (session == null || session.lyric == null) {
                    result = mLastStopFrame;
                } else {
                    int index = session.fullLyric ? mTracker.indexNow() : 0;
                    long position = session.fullLyric ? Math.max(0L, mTracker.positionNow()) : session.positionMs;
                    result = encode(Frame.full(session.lyric, buildStateLocked(session, index, position), active));
                }
            }
        }
        if (deadPublisher != null) {
            final String dead = deadPublisher;
            mDeathNotifier.execute(() -> notifyStop(dead, StopReason.PROCESS_DIED));
        }
        return result;
    }

    void registerReceiver(@NonNull ISuperLyricReceiver receiver, int uid, int pid, @NonNull String packageName) {
        mReceivers.register(receiver, uid, pid, packageName,
            AccessPolicy.supportsFullLegacyLyric(packageName, uid));
    }

    void unregisterReceiver(@NonNull ISuperLyricReceiver receiver, int pid, @NonNull String packageName) {
        mReceivers.unregister(receiver, pid, packageName);
    }

    boolean isReceiverRegistered(@Nullable ISuperLyricReceiver receiver) {
        return receiver != null && mReceivers.isRegistered(receiver);
    }

    @Nullable
    SuperLyricData latestLegacy(@NonNull String packageName, int uid) {
        boolean supportsFull = AccessPolicy.supportsFullLegacyLyric(packageName, uid);
        String candidate = mActivePublisher;
        boolean candidateDead = candidate != null && mAms != null && !hasRunningProcessForPackage(candidate, -1);
        String deadPublisher = null;
        SuperLyricData result = null;
        synchronized (mLock) {
            if (candidateDead && TextUtils.equals(mActivePublisher, candidate)) {
                deadPublisher = purgeDeadActivePublisherLocked(candidate);
            }
            String active = mActivePublisher;
            if (active != null) {
                Session session = mSessions.get(active);
                if (session != null && session.lyric != null) {
                    Lyric lyric = session.lyric;
                    int index = session.fullLyric ? legacyIndex(lyric, mTracker.indexNow()) : 0;
                    long position = session.fullLyric ? Math.max(0L, mTracker.positionNow()) : session.positionMs;
                    result = LyricDocAdapter.projectLegacy(lyric, index, position, session.fullLyric, supportsFull);
                }
            }
        }
        if (deadPublisher != null) {
            final String dead = deadPublisher;
            mDeathNotifier.execute(() -> notifyStop(dead, StopReason.PROCESS_DIED));
        }
        return result;
    }

    @NonNull
    private String purgeDeadActivePublisherLocked(@NonNull String active) {
        SlxLog.i(TAG, "Purging residual lyric for dead publisher on latest() pull: pkg=" + active);
        Session session = mSessions.remove(active);
        if (session != null) session.clear();
        mNotificationCache.remove(active);
        mStopGates.remove(active);
        mStopEvidence.remove(active);
        mPendingStopReasons.remove(active);
        mNativePublisherPids.remove(active);
        mDisabledPlayStatePackages.remove(active);
        mUniversalEngine.onSessionCleared(active);
        mActivePublisher = null;
        mTracker.stop();
        mTracker.setLyrics(null);
        byte[] stopFrame = encode(Frame.stop(new Stop(null, StopReason.PROCESS_DIED, active)));
        if (stopFrame != null) mLastStopFrame = stopFrame;
        return active;
    }

    private boolean hasRunningProcessForPackage(@NonNull String packageName, int excludePid) {
        if (mAms == null) return true;
        try {
            Object pidsLock = Reflect.getObjectFieldIfExists(mAms, "mPidsSelfLocked");
            if (pidsLock == null) return true;
            synchronized (pidsLock) {
                Object sizeObj = Reflect.callMethod(pidsLock, "size");
                if (!(sizeObj instanceof Integer size)) return true;
                for (int i = 0; i < size; i++) {
                    Object proc = Reflect.callMethod(pidsLock, "valueAt", i);
                    if (proc == null) continue;
                    ApplicationInfo info = (ApplicationInfo) Reflect.getObjectFieldIfExists(proc, "info");
                    if (info == null || !packageName.equals(info.packageName)) continue;
                    Object pidObj = Reflect.getObjectFieldIfExists(proc, "mPid");
                    int procPid = pidObj instanceof Number ? ((Number) pidObj).intValue() : 0;
                    if (procPid > 0 && procPid != excludePid) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Throwable ignored) {
            // Fail open on unexpected ROM/AMS structure so playback is never falsely stopped.
            return true;
        }
    }

    @NonNull
    String packageNameForPid(int pid) {
        if (mAms == null) return "";
        try {
            Object pidsLock = Reflect.getObjectFieldIfExists(mAms, "mPidsSelfLocked");
            if (pidsLock != null) {
                Object proc;
                synchronized (pidsLock) {
                    proc = Reflect.callMethod(pidsLock, "get", pid);
                }
                if (proc != null) {
                    ApplicationInfo info = (ApplicationInfo) Reflect.getObjectFieldIfExists(proc, "info");
                    if (info != null && info.packageName != null) return info.packageName;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    // ---- Internal helpers ----

    private void onLineAdvanced(int newIndex, long positionMs) {
        if (mRetired) return;
        String activePackage;
        Lyric lyric;
        int index = Math.max(0, newIndex);
        long position = Math.max(0L, positionMs);
        byte[] stateFrame;

        synchronized (mLock) {
            activePackage = mActivePublisher;
            Session session = activePackage != null ? mSessions.get(activePackage) : null;
            if (session == null || !session.fullLyric || session.lyric == null) return;
            lyric = session.lyric;
            if (index >= lyric.getLineCount()) return;
            session.positionMs = position;
            session.touch();
            stateFrame = encode(Frame.state(buildStateLocked(session, index, position), activePackage));
        }

        mLastStopFrame = null;
        notifyLegacyLyric(activePackage, lyric, index, position, true);
        notifyFrames(activePackage, stateFrame);
    }

    private void notifyFullActiveSnapshot(@NonNull String packageName, @NonNull Lyric lyric) {
        int index;
        long position;
        boolean fullSource;
        byte[] frame;
        synchronized (mLock) {
            Session session = mSessions.get(packageName);
            if (session == null || session.lyric != lyric || !packageName.equals(mActivePublisher)) return;
            fullSource = session.fullLyric;
            index = fullSource ? mTracker.indexNow() : 0;
            position = fullSource ? Math.max(0L, mTracker.positionNow()) : session.positionMs;
            frame = encode(Frame.full(lyric, buildStateLocked(session, index, position), packageName));
        }
        mLastStopFrame = null;
        notifyLegacyLyric(packageName, lyric, index, position, fullSource);
        notifyFrames(packageName, frame);
    }

    private void notifyStop(@NonNull String packageName, @NonNull StopReason reason) {
        byte[] frame;
        synchronized (mLock) {
            frame = encode(Frame.stop(new Stop(lyricIdLocked(packageName), reason, packageName)));
            if (frame != null) mLastStopFrame = frame;
        }
        SuperLyricData empty = new SuperLyricData();
        notifyReceiver(packageName, "onStop", cap -> empty,
            (receiver, publisher, payload) -> receiver.onStop(publisher, payload));
        notifyFrames(packageName, frame);
    }

    private void notifyLegacyLyric(@NonNull String packageName, @NonNull Lyric lyric,
                                   int index, long position, boolean fullSource) {
        int legacyIndex = legacyIndex(lyric, index);
        notifyReceiver(packageName, "onLyric",
            supportsFull -> LyricDocAdapter.projectLegacy(lyric, legacyIndex, position, fullSource, supportsFull),
            (receiver, publisher, payload) -> receiver.onLyric(publisher, payload));
    }

    private void notifyReceiver(@NonNull String publisher, @NonNull String action,
                                @NonNull LegacyPayloadProvider payloads,
                                @NonNull IReceiverCallback callback) {
        long gen = mGenerations.getOrDefault(publisher, 0L);
        mBroadcastExecutor.execute(() -> {
            if (mGenerations.getOrDefault(publisher, 0L) != gen) return;
            SuperLyricData[] cache = new SuperLyricData[2];
            boolean[] resolved = new boolean[2];
            mReceivers.broadcast(action, (receiver, supportsFull) -> {
                int slot = supportsFull ? 1 : 0;
                if (!resolved[slot]) {
                    resolved[slot] = true;
                    cache[slot] = payloads.payloadFor(supportsFull);
                }
                if (cache[slot] != null) callback.call(receiver, publisher, cache[slot]);
            });
        });
    }

    private void notifyFrames(@NonNull String publisher, @Nullable byte[] frame) {
        if (frame == null) return;
        long gen = mGenerations.getOrDefault(publisher, 0L);
        mFrameExecutor.execute(() -> {
            if (mGenerations.getOrDefault(publisher, 0L) != gen) return;
            mFrames.broadcast(frame);
        });
    }

    private void broadcastStateFrame(@NonNull String packageName) {
        byte[] frame;
        synchronized (mLock) {
            if (!TextUtils.equals(mActivePublisher, packageName)) return;
            Session session = mSessions.get(packageName);
            if (session == null || session.lyric == null) return;
            PlaybackState state = session.playbackState;
            if (state == null || PlaybackStates.toV4(state.getState()) == null) return;
            int index = session.fullLyric ? mTracker.indexNow() : 0;
            long position = session.fullLyric ? Math.max(0L, mTracker.positionNow()) : session.positionMs;
            frame = encode(Frame.state(buildStateLocked(session, index, position), packageName));
        }
        mLastStopFrame = null;
        notifyFrames(packageName, frame);
    }

    private void applyStopSignalLocked(@NonNull String packageName, int state) {
        PlaybackSignal signal = PlaybackStates.toSignal(state);
        if (signal != PlaybackSignal.STOPPED && signal != PlaybackSignal.ERROR
            && signal != PlaybackSignal.SESSION_GONE && signal != PlaybackSignal.UNKNOWN) {
            evidence(packageName).record();
        }
        StopReason reason = switch (signal) {
            case ERROR -> StopReason.ERROR;
            case STOPPED, SESSION_GONE -> StopReason.STOPPED;
            default -> null;
        };
        StopGate gate = gate(packageName);
        switch (gate.onSignal(signal)) {
            case ARMED -> {
                if (reason != null) mPendingStopReasons.put(packageName, reason);
                evidence(packageName).snapshot();
            }
            case CANCELLED -> mPendingStopReasons.remove(packageName);
            case IGNORED -> {
            }
        }
    }

    private void confirmStop(@NonNull String packageName) {
        boolean notify = false;
        StopReason reason = StopReason.STOPPED;
        synchronized (mLock) {
            Session session = mSessions.get(packageName);
            if (session == null || !evidence(packageName).isStillValid()) {
                mPendingStopReasons.remove(packageName);
                return;
            }
            reason = mPendingStopReasons.getOrDefault(packageName, StopReason.STOPPED);
            mPendingStopReasons.remove(packageName);
            session.clear();
            mUniversalEngine.onSessionCleared(packageName);
            if (TextUtils.equals(mActivePublisher, packageName)) {
                mActivePublisher = null;
                mTracker.stop();
                mTracker.setLyrics(null);
                notify = true;
            }
        }
        if (notify) {
            notifyStop(packageName, reason);
        }
    }

    private boolean cancelPendingStop(@NonNull String packageName) {
        StopGate gate = mStopGates.get(packageName);
        boolean cancelled = gate != null && gate.onEvidence() == StopGate.Decision.CANCELLED;
        if (cancelled) mPendingStopReasons.remove(packageName);
        return cancelled;
    }

    private StopGate gate(@NonNull String packageName) {
        return mStopGates.computeIfAbsent(packageName, pkg -> new StopGate(
            (delayMs, task) -> mStopConfirmer.schedule(task, delayMs, TimeUnit.MILLISECONDS),
            () -> confirmStop(pkg),
            StopGate.DEFAULT_CONFIRM_WINDOW_MS
        ));
    }

    private StopEvidence evidence(@NonNull String packageName) {
        return mStopEvidence.computeIfAbsent(packageName, ignored -> new StopEvidence());
    }

    private boolean claimActiveLocked(@NonNull String packageName) {
        if (TextUtils.equals(mActivePublisher, packageName)) return true;
        if (mActivePublisher == null) {
            mActivePublisher = packageName;
            return true;
        }
        Session current = mSessions.get(mActivePublisher);
        if (current != null && current.holdsFocus()) {
            return false;
        }
        mActivePublisher = packageName;
        return true;
    }

    private boolean clearSessionLocked(@NonNull String packageName, @NonNull StopReason reason) {
        Session session = mSessions.get(packageName);
        if (session != null) session.clear();
        mUniversalEngine.onSessionCleared(packageName);
        if (TextUtils.equals(mActivePublisher, packageName)) {
            mActivePublisher = null;
            mTracker.stop();
            mTracker.setLyrics(null);
            return true;
        }
        return false;
    }

    private Session getOrCreateSessionLocked(@NonNull String packageName) {
        Session session = mSessions.get(packageName);
        if (session != null) {
            session.touch();
            return session;
        }
        trimSessionsLocked();
        session = new Session(packageName);
        mSessions.put(packageName, session);
        return session;
    }

    private void trimSessionsLocked() {
        while (mSessions.size() >= MAX_CACHED_SESSIONS) {
            String oldest = null;
            long oldestTime = Long.MAX_VALUE;
            for (Session s : mSessions.values()) {
                if (s.packageName.equals(mActivePublisher) || s.isPlaying()) continue;
                if (s.lastActiveTime < oldestTime) {
                    oldestTime = s.lastActiveTime;
                    oldest = s.packageName;
                }
            }
            if (oldest == null) return;
            mSessions.remove(oldest);
        }
    }

    private boolean removeNativePublisherProcess(@NonNull String packageName, int pid) {
        Set<Integer> pids = mNativePublisherPids.get(packageName);
        if (pids == null || !pids.remove(pid)) return false;
        if (!pids.isEmpty()) return false;
        mNativePublisherPids.remove(packageName, pids);
        mDisabledPlayStatePackages.remove(packageName);
        return true;
    }

    private int resolveUidForPackage(@NonNull String packageName) {
        Context ctx = mContext;
        if (ctx == null) return -1;
        try {
            ApplicationInfo info = ctx.getPackageManager().getApplicationInfo(packageName, 0);
            return info.uid;
        } catch (PackageManager.NameNotFoundException ignored) {
            return -1;
        }
    }

    @Nullable
    static File resolveSystemCacheDir(@Nullable Context context) {
        if (context != null) {
            String pkg = null;
            try {
                pkg = context.getPackageName();
            } catch (Throwable ignored) {
            }
            // In system_server, package "android" has no app data directory and ContextImpl#getCacheDir() throws.
            if (pkg != null && !"android".equals(pkg)) {
                try {
                    File appCache = context.getCacheDir();
                    if (isWritableDir(appCache)) return appCache;
                } catch (Throwable t) {
                    SlxLog.w(TAG, "Context cacheDir unavailable for " + pkg, t);
                }
            }
        }
        // LyricCacheStore creates its own "superlyricx_cache" subdir under cacheRootDir.
        File[] candidates = new File[] {
            new File("/data/system"),
            new File("/data/cache"),
        };
        for (File base : candidates) {
            File probe = new File(base, "superlyricx_cache");
            if (isWritableDir(probe)) {
                return base;
            }
        }
        SlxLog.w(TAG, "No writable cache directory in system_server; running without disk cache");
        return null;
    }

    private static boolean isWritableDir(@Nullable File dir) {
        if (dir == null) return false;
        try {
            if (!dir.exists() && !dir.mkdirs()) return false;
            return dir.isDirectory() && dir.canWrite();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private State buildStateLocked(@NonNull Session session, int index, long position) {
        PlaybackState state = session.playbackState;
        float speed = session.fullLyric
            ? mTracker.currentSpeed()
            : (state != null ? state.getPlaybackSpeed() : 1f);
        return new State(
            session.lyric != null ? session.lyric.getId() : null,
            index,
            Math.max(0L, position),
            speed,
            PlaybackStates.toV4(state != null ? state.getState() : PlaybackState.STATE_NONE),
            SystemClock.elapsedRealtime()
        );
    }

    @Nullable
    private String lyricIdLocked(@NonNull String packageName) {
        Session s = mSessions.get(packageName);
        return (s != null && s.lyric != null) ? s.lyric.getId() : null;
    }

    static long extrapolatePlaybackPositionMs(@Nullable PlaybackState state) {
        if (state == null) return 0L;
        long basePos = Math.max(0L, state.getPosition());
        int st = state.getState();
        if (st == PlaybackState.STATE_PLAYING
            || st == PlaybackState.STATE_FAST_FORWARDING
            || st == PlaybackState.STATE_REWINDING) {
            long updateTime = state.getLastPositionUpdateTime();
            if (updateTime > 0L) {
                long elapsed = Math.max(0L, SystemClock.elapsedRealtime() - updateTime);
                float speed = state.getPlaybackSpeed();
                if (!Float.isFinite(speed) || speed <= 0f) speed = 1f;
                return Math.max(0L, basePos + (long) (elapsed * speed));
            }
        }
        return basePos;
    }

    static int legacyIndex(@NonNull Lyric lyric, int index) {
        if (index < 0) return -1;
        return Math.min(index, lyric.getLineCount() - 1);
    }

    @Nullable
    private static byte[] encode(@Nullable Frame frame) {
        if (frame == null) return null;
        try {
            byte[] bytes = frame.encode();
            return bytes.length <= Frame.MAX_SIZE ? bytes : null;
        } catch (Throwable t) {
            SlxLog.e(TAG, "Failed to encode frame", t);
            return null;
        }
    }

    private static ExecutorService boundedSingleThread(@NonNull String name, int capacity) {
        return new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(capacity),
            daemonFactory(name), new ThreadPoolExecutor.DiscardOldestPolicy()
        );
    }

    private static ThreadFactory daemonFactory(@NonNull String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    @FunctionalInterface
    interface LegacyPayloadProvider {
        @Nullable
        SuperLyricData payloadFor(boolean supportsFullLyric);
    }

    @FunctionalInterface
    interface IReceiverCallback {
        void call(@NonNull ISuperLyricReceiver receiver, @NonNull String publisher,
                  @NonNull SuperLyricData payload) throws RemoteException;
    }

    private record NotifSnapshot(@Nullable String title, @Nullable String text, @Nullable String subText) {
    }

    private static final class Session {
        @NonNull
        final String packageName;
        @Nullable
        volatile Lyric lyric;
        volatile boolean fullLyric;
        volatile long positionMs;
        @Nullable
        volatile PlaybackState playbackState;
        @Nullable
        volatile String title;
        @Nullable
        String mediaId;
        @Nullable
        String artist;
        @Nullable
        String album;
        volatile long durationMs;
        volatile long lastActiveTime;
        volatile int publishingPid;
        volatile boolean nativePublished;
        // A restart may pass through CONNECTING or BUFFERING before PLAYING.
        boolean replayOnPlay;
        long startedOrder;
        long offsetMs;

        Session(@NonNull String packageName) {
            this.packageName = packageName;
            this.lastActiveTime = SystemClock.elapsedRealtime();
        }

        boolean isPlaying() {
            PlaybackState s = playbackState;
            return s != null && s.getState() == PlaybackState.STATE_PLAYING;
        }

        boolean holdsFocus() {
            if (startedOrder == 0L || playbackState == null) return false;
            int state = playbackState.getState();
            return state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING
                || state == PlaybackState.STATE_CONNECTING;
        }

        void touch() {
            lastActiveTime = SystemClock.elapsedRealtime();
        }

        void clear() {
            lyric = null;
            fullLyric = false;
            positionMs = 0L;
            playbackState = null;
            nativePublished = false;
            replayOnPlay = false;
            startedOrder = 0L;
            offsetMs = 0L;
            mediaId = artist = album = null;
        }
    }
}
