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

package com.hchen.superlyricx.service.publisher

import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.hchen.superlyricapi.model.Lyric
import com.hchen.superlyricx.kernel.clock.PlaybackClock
import com.hchen.superlyricx.kernel.clock.PlaybackStatus

/**
 * System-side playback progress clock & line advance scheduler with offsetMs compensation.
 */
class PlaybackTracker @JvmOverloads constructor(
    threadName: String,
    private val timeSource: () -> Long = { SystemClock.elapsedRealtime() },
) {
    fun interface OnProgressAdvanceListener {
        fun onProgressAdvance(index: Int, positionMs: Long)
    }

    private val thread = HandlerThread(threadName).apply {
        isDaemon = true
        start()
    }
    private val handler = Handler(thread.looper)
    private val clock = PlaybackClock { timeSource() }

    @Volatile
    private var listener: OnProgressAdvanceListener? = null

    @Volatile
    private var lyric: Lyric? = null

    private var shownIndex = -1
    private val advance = Runnable { updateLoop() }

    fun setOnProgressAdvanceListener(listener: OnProgressAdvanceListener?) {
        this.listener = listener
    }

    fun setLyrics(lyric: Lyric?) {
        val converted = lyric?.takeIf { it.lineCount > 0 }
        this.lyric = converted
        if (converted == null) {
            clock.reset()
            clock.lyricsEndMs = 0L
        } else {
            clock.durationMs = converted.duration
            clock.lyricsEndMs = converted.lines.last().end
        }
        handler.post {
            shownIndex = -1
            updateLoop()
        }
    }

    fun setOffsetMs(offsetMs: Long) {
        if (clock.offsetMs == offsetMs) return
        clock.setOffsetMs(offsetMs)
        handler.post {
            shownIndex = -1
            updateLoop()
        }
    }

    fun offsetMs(): Long = clock.offsetMs

    fun rawPositionNow(): Long = clock.rawPositionAt(timeSource())

    fun positionNow(): Long = clock.positionAt(timeSource())

    fun currentSpeed(): Float = clock.currentSpeed

    fun indexNow(): Int {
        val current = lyric ?: return -1
        if (current.lineCount == 0) return -1
        return current.indexAt(positionNow())
    }

    fun onPlaybackStateChanged(state: PlaybackState?) {
        if (state == null) return
        val position = state.position
        val speed = state.playbackSpeed
        val updateTime = state.lastPositionUpdateTime
        val status = toStatus(state.state)

        val now = timeSource()
        val previous = clock.rawPositionAt(now)
        val jumpedBackwards = position < previous - JUMP_BACK_TOLERANCE_MS

        val anchorTime = when {
            updateTime <= 0L -> now
            updateTime > now -> now
            now - updateTime > MAX_ANCHOR_AGE_MS -> now - MAX_ANCHOR_AGE_MS
            else -> updateTime
        }
        clock.sync(status, position, speed, anchorTime)

        handler.post {
            if (jumpedBackwards) shownIndex = -1
            updateLoop()
        }
    }

    fun onSessionPositionSynced(positionMs: Long) {
        val now = timeSource()
        val jumpedBackwards = positionMs < clock.rawPositionAt(now) - JUMP_BACK_TOLERANCE_MS
        clock.seekTo(positionMs, now)
        handler.post {
            if (jumpedBackwards) shownIndex = -1
            updateLoop()
        }
    }

    fun closeForReload() {
        stop()
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }

    fun stop() {
        lyric = null
        clock.reset()
        handler.post {
            handler.removeCallbacks(advance)
            shownIndex = -1
        }
    }

    // Schedule a single line boundary. Pause, seek, speed, offset and document
    // changes all re-arm it. No timer is needed after the last (or only) line.
    private fun updateLoop() {
        handler.removeCallbacks(advance)
        val current = lyric ?: return
        val now = timeSource()
        val position = clock.positionAt(now)
        dispatchIfNeeded(position)
        if (clock.currentStatus != PlaybackStatus.PLAYING) return
        val speed = clock.currentSpeed
        if (speed <= 0f) return
        val next = current.lines.getOrNull(current.indexAt(position) + 1) ?: return
        val target = next.start - clock.offsetMs
        if (target > maxOf(clock.durationMs, clock.lyricsEndMs)) return
        val remaining = (target - clock.rawPositionAt(now)).coerceAtLeast(0L)
        val delay = kotlin.math.ceil(remaining / speed.toDouble()).toLong().coerceIn(1L, MAX_DELAY_MS)
        handler.postDelayed(advance, delay)
    }

    private fun dispatchIfNeeded(positionMs: Long) {
        val current = lyric ?: return
        if (current.lineCount == 0) return
        val index = current.indexAt(positionMs)
        if (index < 0 || index == shownIndex) return
        shownIndex = index
        listener?.onProgressAdvance(index, positionMs)
    }

    private fun toStatus(state: Int): PlaybackStatus = when (state) {
        PlaybackState.STATE_PLAYING,
        PlaybackState.STATE_FAST_FORWARDING,
        PlaybackState.STATE_REWINDING,
        PlaybackState.STATE_SKIPPING_TO_NEXT,
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS -> PlaybackStatus.PLAYING

        PlaybackState.STATE_PAUSED -> PlaybackStatus.PAUSED
        PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> PlaybackStatus.BUFFERING
        else -> PlaybackStatus.STOPPED
    }

    private companion object {
        const val MAX_DELAY_MS = 60L * 60L * 1000L
        const val JUMP_BACK_TOLERANCE_MS = 1_000L
        const val MAX_ANCHOR_AGE_MS = 5 * 60 * 1000L
    }
}
