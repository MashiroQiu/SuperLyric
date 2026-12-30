package com.hchen.superlyric.core

import android.media.session.PlaybackState
import com.hchen.superlyric.publisher.PlaybackTracker
import com.hchen.superlyricapi.model.Line
import com.hchen.superlyricapi.model.Lyric
import com.hchen.superlyricapi.wire.Frame
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.`when`

class StoppedSnapshotRetentionTest {
    private fun state(code: Int): PlaybackState = mock(PlaybackState::class.java).also {
        `when`(it.state).thenReturn(code)
        `when`(it.position).thenReturn(0L)
        `when`(it.playbackSpeed).thenReturn(if (code == PlaybackState.STATE_PLAYING) 1f else 0f)
    }

    @Test
    fun `synced stopped snapshot retains lyric across stop window and player switching`() {
        mockConstruction(PlaybackTracker::class.java).use {
            val runtime = LyricRuntime(Any())
            val registryField = LyricRuntime::class.java.getDeclaredField("publishers").apply {
                isAccessible = true
            }
            val registry = registryField.get(runtime) as PublisherRegistry
            val playbackField = LyricRuntime::class.java.getDeclaredField("playback").apply {
                isAccessible = true
            }
            val playback = playbackField.get(runtime) as SystemPlaybackCoordinator
            val netease = "com.netease.cloudmusic"
            val kugou = "com.kugou.android.lite"

            PublisherRegistry.register(netease, 21438)
            PublisherRegistry.register(kugou, 27087)
            try {
                val neteaseLyric = Lyric(
                    "netease:1347488728", "初见", "余昭源/叶里", "", 269791L,
                    listOf(Line("初见", 9120L, 12000L)),
                )
                val kugouLyric = Lyric(
                    "kugou:abc", "Nevada", "Vicetone", "", 208000L,
                    listOf(Line("Nevada", 0L, 4000L)),
                )

                assertEquals(
                    LyricRuntime.RESULT_OK,
                    runtime.publishFrame(21438, netease, 10430, Frame.full(neteaseLyric, null, netease).encode()),
                )

                runtime.onSystemPlaybackStateSynced(netease, state(PlaybackState.STATE_STOPPED))
                assertFalse(playback.gate(netease).isPending)

                Thread.sleep(500L)

                assertEquals(netease, registry.activePublisher)
                assertEquals("netease:1347488728", registry.sessions[netease]?.lyric?.id)
                val latestBeforeSwitch = runtime.latestFrame()
                assertNotNull(latestBeforeSwitch)
                assertEquals("初见", Frame.decode(latestBeforeSwitch!!).doc?.title)

                // Switch to KuGou playing, then back to NetEase playing.
                assertEquals(
                    LyricRuntime.RESULT_OK,
                    runtime.publishFrame(27087, kugou, 10422, Frame.full(kugouLyric, null, kugou).encode()),
                )
                runtime.onSystemPlaybackStateChanged(kugou, state(PlaybackState.STATE_PLAYING))
                assertEquals(kugou, registry.activePublisher)

                runtime.onSystemPlaybackStateChanged(netease, state(PlaybackState.STATE_PLAYING))
                assertEquals(netease, registry.activePublisher)
                assertEquals("netease:1347488728", registry.sessions[netease]?.lyric?.id)
                val latestAfterReturn = runtime.latestFrame()
                assertNotNull(latestAfterReturn)
                assertEquals("初见", Frame.decode(latestAfterReturn!!).doc?.title)
            } finally {
                PublisherRegistry.removeProcess(netease, 21438)
                PublisherRegistry.removeProcess(kugou, 27087)
            }
        }
    }
}
