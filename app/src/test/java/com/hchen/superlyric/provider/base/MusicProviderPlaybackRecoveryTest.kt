package com.hchen.superlyric.provider.base

import android.media.session.PlaybackState
import com.hchen.superlyric.kernel.identity.TrackIdentity
import com.hchen.superlyric.kernel.model.LyricDoc
import com.hchen.superlyric.kernel.model.LyricLine
import com.hchen.superlyric.kernel.orchestrate.LyricOrchestrator
import com.hchen.superlyric.kernel.orchestrate.LyricSource
import com.hchen.superlyric.kernel.orchestrate.Scheduler
import com.hchen.superlyric.kernel.outcome.LyricOutcome
import com.hchen.superlyric.publisher.AbsPublisher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.`when`
import java.lang.reflect.Method

class MusicProviderPlaybackRecoveryTest {
    private class FakeProvider : MusicProvider() {
        override val providerTag: String = "NeteaseProvider"
    }

    private fun playbackState(code: Int): PlaybackState = mock(PlaybackState::class.java).also {
        `when`(it.state).thenReturn(code)
    }

    private fun newProviderWithOrchestrator(
        source: LyricSource,
        identity: TrackIdentity? = null,
    ): Pair<FakeProvider, LyricOrchestrator> {
        val provider = FakeProvider()
        val orch = LyricOrchestrator(
            hookSource = null,
            apiSource = source,
            scheduler = object : Scheduler {
                override fun schedule(delayMs: Long, task: () -> Unit) =
                    com.hchen.superlyric.kernel.orchestrate.Cancellable {}
            },
            listener = object : LyricOrchestrator.Listener {
                override fun onLyricResolved(outcome: LyricOutcome.Success) = Unit
                override fun onNoLyrics(identity: TrackIdentity?) = Unit
                override fun onUnavailable(identity: TrackIdentity?) = Unit
                override fun onIdle() = Unit
            },
        )
        MusicProvider::class.java.getDeclaredField("orchestrator").apply {
            isAccessible = true
            set(provider, orch)
        }
        if (identity != null) {
            MusicProvider::class.java.getDeclaredField("lastSeenIdentity").apply {
                isAccessible = true
                set(provider, identity)
            }
        }
        return provider to orch
    }

    private fun invokeState(provider: MusicProvider, state: PlaybackState) {
        val method: Method = MusicProvider::class.java.getDeclaredMethod(
            "onPlaybackStateChanged",
            PlaybackState::class.java,
        ).apply { isAccessible = true }
        method.invoke(provider, state)
    }

    @Test
    fun `initial and redundant stopped do not cancel in-flight fetch while live stop confirms`() {
        var cancelCount = 0
        val source = object : LyricSource {
            override val sourceName: String = "FakeApi"
            override fun start(identity: TrackIdentity, session: LyricSource.Session) = Unit
            override fun cancel() { cancelCount++ }
        }
        val identity = TrackIdentity("NeteaseProvider", "netease:1347488728", "初见", "余昭源", 269791L)
        val (provider, orch) = newProviderWithOrchestrator(source, identity)
        orch.onTrackChanged(identity)
        assertEquals(LyricOrchestrator.State.FETCHING_API, orch.state)

        // Initial STATE_STOPPED and repeated STATE_STOPPED must not arm StopGate or cancel fetch.
        invokeState(provider, playbackState(PlaybackState.STATE_STOPPED))
        invokeState(provider, playbackState(PlaybackState.STATE_STOPPED))
        Thread.sleep(500L)
        assertEquals(LyricOrchestrator.State.FETCHING_API, orch.state)
        assertEquals(0, cancelCount)

        // Real PLAYING -> STOPPED transition must still confirm stop after window.
        invokeState(provider, playbackState(PlaybackState.STATE_PLAYING))
        invokeState(provider, playbackState(PlaybackState.STATE_STOPPED))
        Thread.sleep(600L)
        assertEquals(LyricOrchestrator.State.IDLE, orch.state)
        assertEquals(1, cancelCount)
    }

    @Test
    fun `stopped to playing republishes cached doc while paused to playing does not`() {
        val identity = TrackIdentity("NeteaseProvider", "netease:1347488728", "初见", "余昭源", 269791L)
        val doc = LyricDoc(
            title = "初见",
            artist = "余昭源",
            album = "",
            durationMs = 269791L,
            lyricId = "netease:1347488728",
            lines = listOf(LyricLine(text = "初见", startMs = 9120L, endMs = 12000L)),
        )
        val source = object : LyricSource {
            override val sourceName: String = "FakeApi"
            override fun start(identity: TrackIdentity, session: LyricSource.Session) {
                session.deliver(LyricOutcome.Success(doc))
            }
            override fun cancel() = Unit
        }
        val (provider, orch) = newProviderWithOrchestrator(source, identity)
        orch.onTrackChanged(identity)
        assertEquals(LyricOrchestrator.State.ACTIVE, orch.state)

        val published = mutableListOf<LyricDoc>()
        mockStatic(AbsPublisher::class.java).use { abs ->
            abs.`when`<LyricDoc?> { AbsPublisher.lastPublishedDoc() }.thenReturn(doc)
            abs.`when`<Unit> { AbsPublisher.publishFullLyric(doc) }.thenAnswer {
                published += it.getArgument<LyricDoc>(0)
                Unit
            }

            // Cold start STOPPED -> PLAYING while ACTIVE must republish cached lyric.
            invokeState(provider, playbackState(PlaybackState.STATE_STOPPED))
            invokeState(provider, playbackState(PlaybackState.STATE_PLAYING))
            assertEquals(1, published.size)
            assertSame(doc, published.single())

            // PAUSED -> PLAYING must NOT republish cached lyric.
            invokeState(provider, playbackState(PlaybackState.STATE_PAUSED))
            invokeState(provider, playbackState(PlaybackState.STATE_PLAYING))
            assertEquals(1, published.size)
        }
    }
}
