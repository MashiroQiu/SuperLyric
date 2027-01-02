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

import com.hchen.superlyricx.kernel.metadata.CleanedMetadata
import com.hchen.superlyricx.kernel.model.LyricDoc
import com.hchen.superlyricx.plugin.api.SubmitOptions
import kotlin.math.abs

/** Session-local successful submissions. All access is under pluginArbitrationLock. */
internal class RecentPluginLyrics {
    data class Entry(
        val track: CleanedMetadata,
        val pluginId: String,
        val doc: LyricDoc,
        var options: SubmitOptions,
    )

    private val entries = ArrayDeque<Entry>()

    private fun String.same(other: String) = trim().equals(other.trim(), ignoreCase = true)

    private fun CleanedMetadata.usable() =
        !pollutionDetected && title.isNotBlank() && artist.isNotBlank() && durationMs > 0L

    private fun CleanedMetadata.matches(other: CleanedMetadata): Boolean {
        if (packageName != other.packageName || !title.same(other.title) || !artist.same(other.artist)) return false
        if (album.isNotBlank() && other.album.isNotBlank() && !album.same(other.album)) return false
        if (identity.stableId != null && other.identity.stableId != null && identity.stableId != other.identity.stableId) return false
        // Some players alternate between millisecond and whole-second durations.
        return abs(durationMs - other.durationMs) < 1000L
    }

    fun find(track: CleanedMetadata, id: String): Entry? =
        if (track.usable()) entries.firstOrNull { it.pluginId == id && it.track.matches(track) } else null

    fun remember(track: CleanedMetadata, id: String, doc: LyricDoc, options: SubmitOptions) {
        if (!track.usable()) return
        entries.removeAll { it.track.matches(track) }
        if (doc.title.isNotBlank() && !doc.title.same(track.title)) return
        if (doc.artist.isNotBlank() && !doc.artist.same(track.artist)) return
        if (doc.album.isNotBlank() && track.album.isNotBlank() && !doc.album.same(track.album)) return
        if (doc.durationMs > 0L && abs(doc.durationMs - track.durationMs) >= 1000L) return
        entries.addFirst(Entry(track, id, doc, options))
        if (entries.size > 6) entries.removeLast()
    }

    fun forget(pkg: String, id: String? = null) {
        entries.removeAll { it.track.packageName == pkg && (id == null || it.pluginId == id) }
    }

    fun clear() = entries.clear()
}
