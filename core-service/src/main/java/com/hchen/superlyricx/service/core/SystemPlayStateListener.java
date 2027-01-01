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

import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hchen.superlyricx.service.config.SlxLog;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Global system_server MediaSession observer dispatching all active media sessions
 * (both native API publishers and generic music players) into {@link LyricRuntime}.
 */
public final class SystemPlayStateListener {
    private static final String TAG = "SLX-MediaSession";

    @NonNull
    private final LyricRuntime mRuntime;
    @Nullable
    private final MediaSessionManager mMediaSessionManager;
    @NonNull
    private final ConcurrentHashMap<MediaController, MediaControllerCallback> mCallbacks = new ConcurrentHashMap<>();
    @NonNull
    private final Handler mCallbackHandler;

    private final MediaSessionManager.OnActiveSessionsChangedListener mListener = this::onActiveSessionsChanged;

    private void onActiveSessionsChanged(@Nullable List<MediaController> controllers) {
        if (retired || controllers == null) return;
        long token = Binder.clearCallingIdentity();
        try {
            List<Map.Entry<MediaController, MediaControllerCallback>> toUnregister;
            List<MediaController> toRegister;
            Set<String> previousPackages = new HashSet<>();
            Set<String> currentPackages = new HashSet<>();
            synchronized (mCallbacks) {
                toUnregister = new ArrayList<>(mCallbacks.entrySet());
                for (MediaController oldController : mCallbacks.keySet()) {
                    String pkg = oldController.getPackageName();
                    if (!TextUtils.isEmpty(pkg)) previousPackages.add(pkg);
                }
                mCallbacks.clear();
                toRegister = new ArrayList<>(controllers);
                for (MediaController controller : toRegister) {
                    String pkg = controller.getPackageName();
                    if (!TextUtils.isEmpty(pkg)) currentPackages.add(pkg);
                }
            }
            for (Map.Entry<MediaController, MediaControllerCallback> entry : toUnregister) {
                try {
                    entry.getKey().unregisterCallback(entry.getValue());
                } catch (Throwable ignored) {
                }
            }
            for (String disappeared : previousPackages) {
                if (!currentPackages.contains(disappeared)
                    && !mRuntime.isSystemPlayStateListenerDisabled(disappeared)) {
                    mRuntime.onSystemSessionDestroyed(disappeared);
                }
            }
            for (MediaController controller : toRegister) {
                registerMediaControllerCallback(controller);
            }
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    public SystemPlayStateListener(@NonNull Context context, @NonNull LyricRuntime runtime) {
        mRuntime = runtime;
        mMediaSessionManager = (MediaSessionManager) context.getSystemService(Context.MEDIA_SESSION_SERVICE);
        HandlerThread callbackThread = new HandlerThread("SLX-MediaSession");
        callbackThread.setDaemon(true);
        callbackThread.start();
        mCallbackHandler = new Handler(callbackThread.getLooper());
    }

    public boolean register() {
        if (mMediaSessionManager == null) {
            SlxLog.e(TAG, "MediaSessionManager unavailable in system_server", null);
            return false;
        }
        long token = Binder.clearCallingIdentity();
        try {
            for (MediaController controller : mMediaSessionManager.getActiveSessions(null)) {
                registerMediaControllerCallback(controller);
            }
            mMediaSessionManager.addOnActiveSessionsChangedListener(mListener, null, mCallbackHandler);
            return true;
        } catch (Throwable t) {
            SlxLog.e(TAG, "Failed to register MediaSession listener", t);
            return false;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    public void syncCurrentStateForPackage(@NonNull String packageName) {
        if (mMediaSessionManager == null || mRuntime.isSystemPlayStateListenerDisabled(packageName)) return;
        long token = Binder.clearCallingIdentity();
        try {
            for (Map.Entry<MediaController, MediaControllerCallback> entry : mCallbacks.entrySet()) {
                MediaController controller = entry.getKey();
                if (TextUtils.equals(controller.getPackageName(), packageName)) {
                    MediaControllerCallback callback = entry.getValue();
                    mCallbackHandler.post(() -> {
                        if (mCallbacks.get(controller) != callback) return;
                        if (mRuntime.isSystemPlayStateListenerDisabled(packageName)) return;
                        try {
                            PlaybackState state = controller.getPlaybackState();
                            if (state != null) mRuntime.onSystemPlaybackStateChanged(packageName, state);
                            MediaMetadata meta = controller.getMetadata();
                            if (meta != null) mRuntime.onSystemMetadataChanged(packageName, meta);
                        } catch (Throwable t) {
                            SlxLog.w(TAG, "Failed to sync state for " + packageName, t);
                        }
                    });
                    return;
                }
            }
            for (MediaController controller : mMediaSessionManager.getActiveSessions(null)) {
                if (TextUtils.equals(controller.getPackageName(), packageName)) {
                    registerMediaControllerCallback(controller);
                    return;
                }
            }
        } catch (Throwable t) {
            SlxLog.w(TAG, "syncCurrentStateForPackage failed for " + packageName, t);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private void registerMediaControllerCallback(@NonNull MediaController controller) {
        long token = Binder.clearCallingIdentity();
        try {
            MediaControllerCallback callback = new MediaControllerCallback(controller);
            synchronized (mCallbacks) {
                if (mCallbacks.containsKey(controller)) return;
            }
            controller.registerCallback(callback, mCallbackHandler);
            MediaControllerCallback previous;
            synchronized (mCallbacks) {
                previous = retired ? callback : mCallbacks.putIfAbsent(controller, callback);
            }
            if (previous != null) {
                try {
                    controller.unregisterCallback(callback);
                } catch (Throwable ignored) {
                }
                return;
            }
            mCallbackHandler.post(() -> {
                if (mCallbacks.get(controller) != callback) return;
                try {
                    PlaybackState state = controller.getPlaybackState();
                    if (state != null) callback.onPlaybackStateChanged(state);
                    MediaMetadata meta = controller.getMetadata();
                    if (meta != null) callback.onMetadataChanged(meta);
                } catch (Throwable t) {
                    SlxLog.w(TAG, "Initial sync failed for " + controller.getPackageName(), t);
                }
            });
        } catch (Throwable t) {
            SlxLog.w(TAG, "Failed to register controller callback for " + controller.getPackageName(), t);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private final class MediaControllerCallback extends MediaController.Callback {
        @NonNull
        private final MediaController mController;

        private MediaControllerCallback(@NonNull MediaController controller) {
            mController = controller;
        }

        @Override
        public void onPlaybackStateChanged(@Nullable PlaybackState state) {
            if (state == null) return;
            String pkg = mController.getPackageName();
            if (pkg == null || mRuntime.isSystemPlayStateListenerDisabled(pkg)) return;
            mRuntime.onSystemPlaybackStateChanged(pkg, state);
        }

        @Override
        public void onMetadataChanged(@Nullable MediaMetadata metadata) {
            if (metadata == null) return;
            String pkg = mController.getPackageName();
            if (pkg == null || mRuntime.isSystemPlayStateListenerDisabled(pkg)) return;
            mRuntime.onSystemMetadataChanged(pkg, metadata);
        }

        @Override
        public void onSessionDestroyed() {
            String pkg = mController.getPackageName();
            if (pkg == null || mRuntime.isSystemPlayStateListenerDisabled(pkg)) return;
            mRuntime.onSystemSessionDestroyed(pkg);
        }
    }

    private volatile boolean retired;

    void closeForReload() {
        retired = true;
        if (mMediaSessionManager != null) {
            try {
                mMediaSessionManager.removeOnActiveSessionsChangedListener(mListener);
            } catch (RuntimeException ignored) { }
        }
        Map<MediaController, MediaControllerCallback> callbacks;
        synchronized (mCallbacks) {
            callbacks = new java.util.HashMap<>(mCallbacks);
            mCallbacks.clear();
        }
        callbacks.forEach((controller, callback) -> {
            try {
                controller.unregisterCallback(callback);
            } catch (RuntimeException ignored) { }
        });
        mCallbackHandler.removeCallbacksAndMessages(null);
        mCallbackHandler.getLooper().quitSafely();
    }
}
