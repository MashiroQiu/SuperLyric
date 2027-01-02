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

package com.hchen.superlyricx.service.publisher;

import android.media.session.PlaybackState;
import android.os.Handler;

import com.hchen.superlyricapi.model.Line;
import com.hchen.superlyricapi.model.Lyric;

import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlaybackSchedulingTest {
    private long now = 1000L;
    private Runnable pending;
    private long delay;
    private int posts;

    private PlaybackState state(int state, long pos, float speed) {
        PlaybackState result = mock(PlaybackState.class);
        when(result.getState()).thenReturn(state);
        when(result.getPosition()).thenReturn(pos);
        when(result.getPlaybackSpeed()).thenReturn(speed);
        when(result.getLastPositionUpdateTime()).thenReturn(now);
        return result;
    }

    private MockedConstruction<Handler> queue() {
        return mockConstruction(Handler.class, (mock, ctx) -> {
            when(mock.post(any())).thenAnswer(call -> {
                call.<Runnable>getArgument(0).run();
                return true;
            });
            doAnswer(call -> {
                if (pending == call.getArgument(0)) pending = null;
                return null;
            }).when(mock).removeCallbacks(any());
            when(mock.postDelayed(any(), anyLong())).thenAnswer(call -> {
                assertNull(pending);
                pending = call.getArgument(0);
                delay = call.getArgument(1);
                posts++;
                return true;
            });
        });
    }

    @Test
    void longGapWakesOnceAndLastLineHasNoTimer() {
        try (MockedConstruction<Handler> handlers = queue()) {
            PlaybackTracker tracker = new PlaybackTracker("test", () -> now);
            assertFalse(handlers.constructed().isEmpty());
            List<Integer> lines = new ArrayList<>();
            tracker.setOnProgressAdvanceListener((index, position) -> lines.add(index));
            tracker.setLyrics(new Lyric("song", "Title", "Artist", "", 300000L, List.of(
                new Line("first", 0L, 5000L), new Line("last", 90000L, 95000L))));
            tracker.onPlaybackStateChanged(state(PlaybackState.STATE_PLAYING, 0L, 1f));
            assertEquals(90000L, delay);
            now += delay;
            Runnable tick = pending;
            pending = null;
            tick.run();
            assertEquals(List.of(0, 1), lines);
            assertNull(pending);
            assertEquals(1, posts);
            tracker.closeForReload();
        }
    }

    @Test
    void seekSpeedPauseOffsetAndStopReplaceOrRemoveTheOnlyTimer() {
        try (MockedConstruction<Handler> handlers = queue()) {
            PlaybackTracker tracker = new PlaybackTracker("test", () -> now);
            assertFalse(handlers.constructed().isEmpty());
            tracker.setLyrics(new Lyric("song", "Title", "Artist", "", 180000L,
                List.of(new Line("only", 10000L, 14000L))));
            tracker.onPlaybackStateChanged(state(PlaybackState.STATE_PLAYING, 0L, 2f));
            assertEquals(5000L, delay);
            tracker.setOffsetMs(-2000L);
            assertEquals(6000L, delay);
            tracker.onSessionPositionSynced(8000L);
            assertEquals(2000L, delay);
            tracker.onPlaybackStateChanged(state(PlaybackState.STATE_PAUSED, 8000L, 2f));
            assertNull(pending);
            tracker.onPlaybackStateChanged(state(PlaybackState.STATE_PLAYING, 13000L, 1f));
            assertNull(pending);
            tracker.onSessionPositionSynced(0L);
            assertNotNull(pending);
            assertEquals(12000L, delay);
            tracker.stop();
            assertNull(pending);
            tracker.closeForReload();
        }
    }
}
