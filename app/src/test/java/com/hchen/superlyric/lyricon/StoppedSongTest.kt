/*
 * This file is part of SuperLyric.
 *
 * SuperLyric is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (C) 2025-2026 HChenX
 */
package com.hchen.superlyric.lyricon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.session.PlaybackState
import android.os.Handler
import com.hchen.superlyric.reload.ProviderWorkers
import com.hchen.superlyricapi.LyricListener
import com.hchen.superlyricapi.Receiver
import com.hchen.superlyricapi.SuperLyric
import com.hchen.superlyricapi.model.Line
import com.hchen.superlyricapi.model.Lyric
import com.hchen.superlyricapi.model.Stop
import com.hchen.superlyricapi.model.StopReason
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.provider.LyriconProvider
import io.github.proify.lyricon.provider.RemotePlayer
import io.github.proify.lyricon.provider.service.RemoteService
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

class StoppedSongTest {
    private fun field(name: String) = LyriconBridge::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun immediateHandler(): Handler = mock(Handler::class.java).also { mockHandler ->
        doAnswer { it.getArgument<Runnable>(0).run(); true }.`when`(mockHandler).post(any(Runnable::class.java))
    }

    @Test fun `cleared lyrics cannot be revived by native playback callbacks`() {
        val bridge = LyriconBridge
        val prevHandler = bridge.handler
        val player = mock(RemotePlayer::class.java)
        val provider = mock(LyriconProvider::class.java)
        `when`(provider.player).thenReturn(player)
        try {
            bridge.handler = immediateHandler()
            field("provider").set(null, provider)
            field("publisher").set(null, "com.kugou.android.lite")
            field("cachedSong").set(null, Song(id = "old"))
            field("cachedLyric").set(null, Lyric("old", "Old", "", "", 1000, listOf(Line("old", 0, 1000))))
            val listener = field("listener").get(null) as LyricListener
            listener.onStop(Stop("old", StopReason.STOPPED, "different.player"))
            assertNotNull(field("cachedSong").get(null))
            verifyNoInteractions(player)
            listener.onStop(Stop("old", StopReason.STOPPED, "com.kugou.android.lite"))
            assertNull(field("cachedSong").get(null))
            assertNull(field("cachedLyric").get(null))
            assertNull(field("lastPlayback").get(null))
            verify(player).setSong(null)
            verify(player).setPlaybackState(false)
            clearInvocations(player)
            val state = mock(PlaybackState::class.java)
            LyriconBridge::class.java.getDeclaredMethod("syncPlayback", PlaybackState::class.java)
                .apply { isAccessible = true }.invoke(bridge, state)
            verifyNoInteractions(player)
        } finally {
            bridge.handler = prevHandler
            field("provider").set(null, null)
            field("publisher").set(null, null)
            field("cachedSong").set(null, null)
            field("cachedLyric").set(null, null)
            field("lastPlayback").set(null, null)
        }
    }

    @Test fun `selectPlaybackState prefers playing view state over stale non-playing native state`() {
        val pausedNative = mock(PlaybackState::class.java)
        `when`(pausedNative.state).thenReturn(PlaybackState.STATE_PAUSED)
        val stoppedNative = mock(PlaybackState::class.java)
        `when`(stoppedNative.state).thenReturn(PlaybackState.STATE_STOPPED)
        val noneNative = mock(PlaybackState::class.java)
        `when`(noneNative.state).thenReturn(PlaybackState.STATE_NONE)
        val playingNative = mock(PlaybackState::class.java)
        `when`(playingNative.state).thenReturn(PlaybackState.STATE_PLAYING)

        val built = mock(PlaybackState::class.java)
        mockConstruction(PlaybackState.Builder::class.java) { builder, _ ->
            `when`(builder.setState(anyInt(), anyLong(), anyFloat(), anyLong())).thenReturn(builder)
            `when`(builder.build()).thenReturn(built)
        }.use { construction ->
            // Native PLAYING wins over view state.
            assertSame(playingNative, LyriconBridge.selectPlaybackState(playingNative, "PAUSED", 123L, 1f, 999L))
            // View PLAYING overrides stale PAUSED/STOPPED/NONE native states.
            assertSame(built, LyriconBridge.selectPlaybackState(pausedNative, "PLAYING", 100L, 1.5f, 999L))
            assertSame(built, LyriconBridge.selectPlaybackState(stoppedNative, "PLAYING", 200L, 0f, 999L))
            assertSame(built, LyriconBridge.selectPlaybackState(noneNative, "PLAYING", 300L, 1f, 999L))
            // When both are paused, native PAUSED is kept.
            assertSame(pausedNative, LyriconBridge.selectPlaybackState(pausedNative, "PAUSED", 400L, 1f, 999L))
            // Verify Builder received safe speed (1f when 0f).
            verify(construction.constructed()[0]).setState(PlaybackState.STATE_PLAYING, 100L, 1.5f, 999L)
            verify(construction.constructed()[1]).setState(PlaybackState.STATE_PLAYING, 200L, 1f, 999L)
        }
    }

    @Test fun `central boot preserves cachedLyric so subsequent playback sync continues`() {
        val bridge = LyriconBridge
        val oldPlayer = mock(RemotePlayer::class.java)
        val oldProvider = mock(LyriconProvider::class.java)
        `when`(oldProvider.player).thenReturn(oldPlayer)
        val oldService = mock(RemoteService::class.java)
        `when`(oldProvider.service).thenReturn(oldService)

        val newPlayer = mock(RemotePlayer::class.java)
        val newProvider = mock(LyriconProvider::class.java)
        `when`(newProvider.player).thenReturn(newPlayer)
        val newService = mock(RemoteService::class.java)
        `when`(newProvider.service).thenReturn(newService)

        val lyric = Lyric("track-1", "Title", "Artist", "", 1000, listOf(Line("line", 0, 1000)))
        val song = Song(id = "track-1", name = "Title")
        val playback = mock(PlaybackState::class.java)
        `when`(playback.state).thenReturn(PlaybackState.STATE_PLAYING)

        val intent = mock(Intent::class.java)
        `when`(intent.action).thenReturn("io.github.proify.lyricon.lyric.bridge.CENTRAL_BOOT_COMPLETED")
        val receiver = field("broadcasts").get(null) as BroadcastReceiver
        val listener = field("listener").get(null) as LyricListener
        val worker = field("worker").get(null) as ExecutorService

        val prevHandler = bridge.handler
        val prevFactory = bridge.providerFactory
        val prevScreenOn = field("screenOn").getBoolean(null)
        val prevApp = field("app").get(null)
        val prevObserving = field("observingSessions").getBoolean(null)
        val prevManager = field("manager").get(null)
        try {
            bridge.handler = immediateHandler()
            bridge.providerFactory = { _, _ -> newProvider }
            field("screenOn").setBoolean(null, true)
            field("app").set(null, mock(Context::class.java))
            field("observingSessions").setBoolean(null, false)
            field("manager").set(null, null)
            field("provider").set(null, oldProvider)
            field("publisher").set(null, "com.tencent.qqmusic")
            field("cachedSong").set(null, song)
            field("cachedLyric").set(null, lyric)
            field("lastPlayback").set(null, playback)

            mockStatic(ProviderWorkers::class.java).use {
                mockStatic(SuperLyric::class.java).use { superLyric ->
                    val apiReceiver = mock(Receiver::class.java)
                    `when`(apiReceiver.register(listener)).thenReturn(Receiver.RegisterResult.SERVICE_UNAVAILABLE)
                    superLyric.`when`<Receiver> { SuperLyric.receiver() }.thenReturn(apiReceiver)

                    receiver.onReceive(mock(Context::class.java), intent)
                    worker.submit {}.get(5, TimeUnit.SECONDS)
                }
            }

            assertSame(lyric, field("cachedLyric").get(null))
            assertSame(song, field("cachedSong").get(null))
            verify(newPlayer).setSong(song)
            verify(newPlayer).setDisplayTranslation(true)
            verify(newPlayer).setPlaybackState(playback)

            clearInvocations(newPlayer)
            val later = mock(PlaybackState::class.java)
            LyriconBridge::class.java.getDeclaredMethod("syncPlayback", PlaybackState::class.java)
                .apply { isAccessible = true }.invoke(bridge, later)
            verify(newPlayer).setPlaybackState(later)
        } finally {
            bridge.handler = prevHandler
            bridge.providerFactory = prevFactory
            field("screenOn").setBoolean(null, prevScreenOn)
            field("app").set(null, prevApp)
            field("observingSessions").setBoolean(null, prevObserving)
            field("manager").set(null, prevManager)
            field("provider").set(null, null)
            field("publisher").set(null, null)
            field("cachedSong").set(null, null)
            field("cachedLyric").set(null, null)
            field("lastPlayback").set(null, null)
        }
    }
}
