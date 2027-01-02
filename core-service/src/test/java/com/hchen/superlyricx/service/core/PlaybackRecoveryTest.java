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
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import com.hchen.superlyricapi.wire.Frame;
import com.hchen.superlyricx.kernel.model.PureMusicDoc;
import com.hchen.superlyricx.service.engine.UniversalLyricEngine;
import com.hchen.superlyricx.service.publisher.PlaybackTracker;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static android.media.session.PlaybackState.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlaybackRecoveryTest {
    private static final String PLAYER = "com.netease.cloudmusic";
    private static final String OTHER = "com.kugou.android.lite";
    private final LinkedBlockingQueue<byte[]> frames = new LinkedBlockingQueue<>();
    private final MockedStatic<TextUtils> text = mockStatic(TextUtils.class);
    private final MockedConstruction<PlaybackTracker> trackers = mockConstruction(PlaybackTracker.class);
    private final MockedConstruction<UniversalLyricEngine> engines = mockConstruction(UniversalLyricEngine.class);
    private final MockedConstruction<FrameBroadcaster> broadcasters = mockConstruction(
        FrameBroadcaster.class, (mock, context) -> doAnswer(invocation -> {
            frames.add(invocation.getArgument(0));
            return null;
        }).when(mock).broadcast(any()));
    private LyricRuntime runtime;
    private UniversalLyricEngine engine;

    @BeforeEach
    void setup() {
        text.when(() -> TextUtils.equals(any(), any())).thenAnswer(call ->
            Objects.equals(call.getArgument(0), call.getArgument(1)));
        runtime = new LyricRuntime(null, null);
        engine = engines.constructed().get(0);
    }

    @AfterEach
    void close() {
        try {
            if (runtime != null) runtime.retireAndSave();
        } finally {
            broadcasters.close();
            engines.close();
            trackers.close();
            text.close();
        }
    }

    private static PlaybackState state(int code) {
        PlaybackState result = mock(PlaybackState.class);
        when(result.getState()).thenReturn(code);
        return result;
    }

    private void publish() throws Exception {
        runtime.publishEngineLyric(PLAYER, PureMusicDoc.INSTANCE.create(
            "Track", "Artist", "", 60000L, "track-1", "Line"), 0L);
        assertEquals(Frame.Kind.FULL, nextFrame().getKind());
    }

    private Frame nextFrame() throws Exception {
        byte[] bytes = frames.poll(2, TimeUnit.SECONDS);
        assertNotNull(bytes, "Expected a frame from the actual broadcast queue");
        return Frame.decode(bytes);
    }

    @Test
    void stoppedOnInitialSyncAndResyncKeepsLyricsAcrossPlayerSwitch() throws Exception {
        Context context = mock(Context.class);
        MediaSessionManager manager = mock(MediaSessionManager.class);
        MediaController controller = mock(MediaController.class);
        when(context.getSystemService(Context.MEDIA_SESSION_SERVICE)).thenReturn(manager);
        when(manager.getActiveSessions(null)).thenReturn(List.of(controller));
        when(controller.getPackageName()).thenReturn(PLAYER);
        MediaSession.Token token = mock(MediaSession.Token.class);
        when(controller.getSessionToken()).thenReturn(token);
        PlaybackState stopped = state(STATE_STOPPED);
        when(controller.getPlaybackState()).thenReturn(stopped);
        Looper looper = mock(Looper.class);
        try (MockedConstruction<Handler> handlers = mockConstruction(Handler.class, (mock, ctx) -> {
            when(mock.getLooper()).thenReturn(looper);
            when(mock.post(any())).thenAnswer(call -> {
                call.<Runnable>getArgument(0).run();
                return true;
            });
        })) {
            SystemPlayStateListener listener = new SystemPlayStateListener(context, runtime);
            assertFalse(handlers.constructed().isEmpty());
            runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
            publish();
            assertTrue(listener.register());
            MediaController wrapper = mock(MediaController.class);
            when(wrapper.getSessionToken()).thenReturn(token);
            when(wrapper.getPackageName()).thenReturn(PLAYER);
            ArgumentCaptor<MediaSessionManager.OnActiveSessionsChangedListener> changes =
                ArgumentCaptor.forClass(MediaSessionManager.OnActiveSessionsChangedListener.class);
            verify(manager).addOnActiveSessionsChangedListener(changes.capture(), isNull(), any());
            for (int i = 0; i < 100; i++) changes.getValue().onActiveSessionsChanged(List.of(wrapper));
            verify(wrapper, never()).registerCallback(any(), any());
            verify(controller, never()).unregisterCallback(any());
            verify(controller, times(1)).getMetadata();
            listener.syncCurrentStateForPackage(PLAYER);
            ArgumentCaptor<MediaController.Callback> callback = ArgumentCaptor.forClass(MediaController.Callback.class);
            verify(controller).registerCallback(callback.capture(), any());
            callback.getValue().onPlaybackStateChanged(state(STATE_ERROR));
            verify(engine, after(550).never()).onSessionCleared(PLAYER);
            runtime.onSystemPlaybackStateChanged(OTHER, state(STATE_PLAYING));
            runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
            assertEquals("track-1", Frame.decode(runtime.latestFrame()).getDoc().getId());
            listener.closeForReload();
        }
    }

    @Test
    void stoppedRestartReplaysFullDocumentButPauseResumeOnlySendsState() throws Exception {
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_STOPPED));
        publish();
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
        assertEquals(Frame.Kind.FULL, nextFrame().getKind());
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PAUSED));
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
        assertEquals(Frame.Kind.STATE, nextFrame().getKind());
        assertEquals(Frame.Kind.STATE, nextFrame().getKind());
        assertTrue(frames.isEmpty());
    }

    @Test
    void bufferingDoesNotConsumeRestartReplay() throws Exception {
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
        publish();
        runtime.onSystemSessionSynced(PLAYER, state(STATE_ERROR), null);
        assertEquals(Frame.Kind.STATE, nextFrame().getKind());
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_BUFFERING));
        assertEquals(Frame.Kind.STATE, nextFrame().getKind());
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
        assertEquals(Frame.Kind.FULL, nextFrame().getKind());
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
        assertEquals(Frame.Kind.STATE, nextFrame().getKind());
    }

    @Test
    void lateIdleMetadataDoesNotReplacePlayingTrackOrReplayWrongSong() throws Exception {
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
        publish();
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PAUSED));
        runtime.onSystemPlaybackStateChanged(OTHER, state(STATE_PLAYING));
        MediaMetadata changed = mock(MediaMetadata.class);
        when(changed.getString(MediaMetadata.METADATA_KEY_TITLE)).thenReturn("Another song");
        runtime.onSystemSessionSynced(PLAYER, state(STATE_STOPPED), changed);
        runtime.onSystemMetadataChanged(PLAYER, changed);
        verify(engine, never()).onMediaSnapshot(any());
        SystemPlayStateListener listener = mock(SystemPlayStateListener.class);
        runtime.setSystemPlayStateListener(listener);
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
        verify(listener).syncCurrentStateForPackage(PLAYER);
        byte[] latest = runtime.latestFrame();
        assertTrue(latest == null || Frame.decode(latest).getDoc() == null);
    }

    private void startBoth() throws Exception {
        runtime.onSystemPlaybackStateChanged(OTHER, state(STATE_PLAYING));
        runtime.publishEngineLyric(OTHER, PureMusicDoc.INSTANCE.create(
            "Daylight", "Artist A", "", 287085L, "first-track", "Line"), 0L);
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
        runtime.publishEngineLyric(PLAYER, PureMusicDoc.INSTANCE.create(
            "Track C", "Artist C", "", 137000L, "second-track", "Line"), 0L);
        assertEquals("second-track", Frame.decode(runtime.latestFrame()).getDoc().getId());
    }

    @Test
    void concurrentPlaybackProgressAndPassiveSyncDoNotStealFocus() throws Exception {
        startBoth();
        runtime.onSystemSessionSynced(OTHER, state(STATE_PLAYING), null);
        runtime.onSystemPlaybackStateChanged(OTHER, state(STATE_PLAYING));
        assertEquals("second-track", Frame.decode(runtime.latestFrame()).getDoc().getId());
    }

    @Test
    void pauseHandsBackToStillPlayingSessionWithoutAnotherCallback() throws Exception {
        startBoth();
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PAUSED));
        Frame latest = Frame.decode(runtime.latestFrame());
        assertEquals(OTHER, latest.getPublisher());
        assertEquals("first-track", latest.getDoc().getId());
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
        assertEquals("second-track", Frame.decode(runtime.latestFrame()).getDoc().getId());
    }

    @Test
    void handbackDoesNotResendAnIdenticalValidatedDocument() throws Exception {
        startBoth();
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PAUSED));
        PlaybackTracker tracker = trackers.constructed().get(0);
        clearInvocations(tracker);
        runtime.publishEngineLyric(OTHER, PureMusicDoc.INSTANCE.create(
            "Daylight", "Artist A", "", 287085L, "first-track", "Line"), 0L);
        verify(tracker, never()).setLyrics(any());
        runtime.publishEngineLyric(OTHER, PureMusicDoc.INSTANCE.create(
            "Daylight", "Artist A", "", 287085L, "first-track", "Changed"), 0L);
        verify(tracker).setLyrics(any());
    }

    @Test
    void backgroundArtistChangeInvalidatesAnOtherwiseIdenticalTrack() throws Exception {
        startBoth();
        MediaMetadata changed = mock(MediaMetadata.class);
        when(changed.getString(MediaMetadata.METADATA_KEY_TITLE)).thenReturn("Daylight");
        when(changed.getString(MediaMetadata.METADATA_KEY_ARTIST)).thenReturn("Different artist");
        when(changed.getLong(MediaMetadata.METADATA_KEY_DURATION)).thenReturn(287085L);
        runtime.onSystemMetadataChanged(OTHER, changed);
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PAUSED));
        byte[] latest = runtime.latestFrame();
        assertTrue(latest == null || Frame.decode(latest).getDoc() == null);
    }

    @Test
    void bufferingAndLateDocumentsDoNotStealFocus() throws Exception {
        startBoth();
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_BUFFERING));
        runtime.onSystemPlaybackStateChanged(OTHER, state(STATE_PLAYING));
        runtime.publishEngineLyric(OTHER, PureMusicDoc.INSTANCE.create(
            "Updated", "Artist A", "", 120000L, "updated", "Line"), 0L);
        assertEquals(PLAYER, Frame.decode(runtime.latestFrame()).getPublisher());
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
        runtime.onSystemPlaybackStateChanged(OTHER, state(STATE_BUFFERING));
        runtime.onSystemPlaybackStateChanged(OTHER, state(STATE_PLAYING));
        assertEquals(PLAYER, Frame.decode(runtime.latestFrame()).getPublisher());
        runtime.onSystemSessionDestroyed(PLAYER);
        assertEquals("updated", Frame.decode(runtime.latestFrame()).getDoc().getId());
    }

    @Test
    void joiningWhileAlreadyPlayingAndThreePlayerHandback() throws Exception {
        startBoth();
        String third = "org.example.third";
        runtime.onSystemSessionSynced(third, state(STATE_PLAYING), null, true);
        runtime.publishEngineLyric(third, PureMusicDoc.INSTANCE.create(
            "New", "Artist D", "", 120000L, "third", "Line"), 0L);
        assertEquals(third, Frame.decode(runtime.latestFrame()).getPublisher());
        runtime.onSystemPlaybackStateChanged(OTHER, state(STATE_PLAYING));
        runtime.onSystemPlaybackStateChanged(third, state(STATE_STOPPED));
        assertEquals(PLAYER, Frame.decode(runtime.latestFrame()).getPublisher());
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PAUSED));
        assertEquals(OTHER, Frame.decode(runtime.latestFrame()).getPublisher());
    }

    @Test
    void destroyedPlayerDoesNotWinHandback() throws Exception {
        startBoth();
        runtime.onSystemSessionDestroyed(OTHER);
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PAUSED));
        assertEquals("second-track", Frame.decode(runtime.latestFrame()).getDoc().getId());
    }

    @Test
    void genuineTerminalTransitionsStillConfirmOnce() {
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_PLAYING));
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_STOPPED));
        runtime.onSystemPlaybackStateChanged(PLAYER, state(STATE_STOPPED));
        runtime.onSystemSessionSynced(PLAYER, state(STATE_STOPPED), mock(MediaMetadata.class));
        runtime.onSystemPlaybackStateChanged(OTHER, state(STATE_PAUSED));
        runtime.onSystemPlaybackStateChanged(OTHER, state(STATE_ERROR));
        verify(engine, timeout(1800)).onSessionCleared(PLAYER);
        verify(engine, timeout(1800)).onSessionCleared(OTHER);
    }
}
