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

package com.hchen.superlyricx.network.cache

import com.hchen.superlyricx.kernel.decode.PayloadLimits
import com.hchen.superlyricx.network.http.NetworkDiag
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Versioned, length-verified, atomic disk cache isolated by provider namespace.
 *
 * Frame layout: `{"v":<version>,"n":<payloadByteLength>,"d":<rawPayloadBytes>}`.
 * Corrupt, truncated, expired, or version-mismatched entries are deleted and treated as misses.
 */
class LyricCacheStore @JvmOverloads constructor(
    private val cacheRootDir: File,
    private val cacheVersion: Int = CURRENT_CACHE_VERSION,
) {
    private val frameHeadBytes = "{\"v\":$cacheVersion,\"n\":".toByteArray(StandardCharsets.UTF_8)
    private val frameSepBytes = ",\"d\":".toByteArray(StandardCharsets.UTF_8)
    private val maxLengthDigits = PayloadLimits.MAX_PAYLOAD_BYTES.toString().length
    private val frameMinBytes = frameHeadBytes.size + 1L + frameSepBytes.size + 1L + 1L
    private val frameMaxBytes = frameHeadBytes.size + maxLengthDigits + frameSepBytes.size + PayloadLimits.MAX_PAYLOAD_BYTES + 1L

    private val writeLock = Any()
    private val writeCounter = AtomicInteger(0)

    fun closeForReload() {
        writeExecutor.shutdownNow()
    }

    private val writeExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32),
        { runnable -> Thread(runnable, "SLX-CacheWrite").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy(),
    )

    fun putAsync(namespace: String, key: String, text: String) {
        putAsync(namespace, key, text.toByteArray(StandardCharsets.UTF_8))
    }

    fun putAsync(namespace: String, key: String, data: ByteArray) {
        writeExecutor.execute { putSync(namespace, key, data) }
    }

    fun putSync(namespace: String, key: String, text: String): Boolean =
        putSync(namespace, key, text.toByteArray(StandardCharsets.UTF_8))

    fun putSync(namespace: String, key: String, data: ByteArray): Boolean {
        if (data.isEmpty() || data.size > PayloadLimits.MAX_PAYLOAD_BYTES) return false
        val target = resolveFile(namespace, key) ?: return false

        synchronized(writeLock) {
            var temp: File? = null
            return try {
                val parent = target.parentFile
                if (parent != null && !parent.exists() && !parent.mkdirs()) return false
                temp = File.createTempFile("${target.name}.", ".tmp", parent)
                Files.write(temp.toPath(), wrap(data))
                try {
                    Files.move(
                        temp.toPath(),
                        target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                if (writeCounter.incrementAndGet() % PRUNE_INTERVAL == 0) {
                    pruneNamespaceLocked(namespace)
                }
                true
            } catch (e: IOException) {
                NetworkDiag.w(TAG, "Cache write failed for $namespace/$key", e)
                false
            } finally {
                if (temp != null && temp.exists()) {
                    try {
                        Files.deleteIfExists(temp.toPath())
                    } catch (_: IOException) {
                    }
                }
            }
        }
    }

    fun getText(namespace: String, key: String): String? =
        getBytes(namespace, key)?.toString(StandardCharsets.UTF_8)

    data class TrackIndexEntry(
        val catalog: String,
        val providerKey: String,
    )

    fun getVerifiedOffset(trackKey: String): Long? {
        val hashed = hashKey(trackKey)
        return getText(NAMESPACE_VERIFIED_OFFSET, hashed)?.trim()?.toLongOrNull()
    }

    fun putVerifiedOffset(trackKey: String, offsetMs: Long) {
        val hashed = hashKey(trackKey)
        putAsync(NAMESPACE_VERIFIED_OFFSET, hashed, offsetMs.toString())
    }

    fun getTrackIndex(trackKey: String): TrackIndexEntry? {
        if (trackKey.isBlank()) return null
        val hashed = hashKey(trackKey)
        val raw = getText(NS_TRACK_INDEX, hashed) ?: return null
        val sep = raw.indexOf('\n')
        if (sep <= 0 || sep >= raw.lastIndex) {
            delete(NS_TRACK_INDEX, hashed)
            return null
        }
        val catalog = raw.substring(0, sep).trim()
        val providerKey = raw.substring(sep + 1).trim()
        if (catalog.isEmpty() || providerKey.isEmpty()) {
            delete(NS_TRACK_INDEX, hashed)
            return null
        }
        return TrackIndexEntry(catalog, providerKey)
    }

    fun putTrackIndex(trackKey: String, catalog: String, providerKey: String) {
        if (trackKey.isBlank() || catalog.isBlank() || providerKey.isBlank()) return
        putAsync(NS_TRACK_INDEX, hashKey(trackKey), "$catalog\n$providerKey")
    }

    fun deleteTrackIndex(trackKey: String) {
        if (trackKey.isBlank()) return
        delete(NS_TRACK_INDEX, hashKey(trackKey))
    }

    /** Blocks until all previously enqueued [putAsync] operations finish. */
    fun flushPendingWrites() {
        try {
            writeExecutor.submit {}.get(5L, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        }
    }

    fun getBytes(namespace: String, key: String, nowMs: Long = System.currentTimeMillis()): ByteArray? {
        val target = resolveFile(namespace, key) ?: return null
        if (!target.isFile) return null
        if (nowMs - target.lastModified() > MAX_CACHE_AGE_MS) {
            try {
                Files.deleteIfExists(target.toPath())
            } catch (_: IOException) {
            }
            return null
        }

        return try {
            val length = target.length()
            if (length < frameMinBytes || length > frameMaxBytes) {
                Files.deleteIfExists(target.toPath())
                return null
            }
            val payload = unpack(Files.readAllBytes(target.toPath()))
            if (payload == null) {
                Files.deleteIfExists(target.toPath())
                return null
            }
            payload
        } catch (e: IOException) {
            NetworkDiag.w(TAG, "Cache read failed for $namespace/$key", e)
            null
        }
    }

    fun delete(namespace: String, key: String) {
        val target = resolveFile(namespace, key) ?: return
        synchronized(writeLock) {
            try {
                Files.deleteIfExists(target.toPath())
            } catch (_: IOException) {
            }
        }
    }

    fun clearNamespace(namespace: String): Boolean {
        val safeNs = sanitizeSegment(namespace) ?: return false
        synchronized(writeLock) {
            val dir = File(File(cacheRootDir, ROOT_SUBDIR), safeNs)
            if (!dir.exists()) return true
            return deleteTree(dir, keepRoot = false)
        }
    }

    fun clearAll(): Boolean {
        synchronized(writeLock) {
            val root = File(cacheRootDir, ROOT_SUBDIR)
            if (!root.exists()) return true
            return deleteTree(root, keepRoot = true)
        }
    }

    private fun wrap(data: ByteArray): ByteArray {
        val head = "{\"v\":$cacheVersion,\"n\":${data.size},\"d\":".toByteArray(StandardCharsets.UTF_8)
        val out = ByteArray(head.size + data.size + 1)
        System.arraycopy(head, 0, out, 0, head.size)
        System.arraycopy(data, 0, out, head.size, data.size)
        out[out.lastIndex] = '}'.code.toByte()
        return out
    }

    private fun unpack(framed: ByteArray): ByteArray? {
        var cursor = frameHeadBytes.size
        if (framed.size <= cursor) return null
        for (i in frameHeadBytes.indices) {
            if (framed[i] != frameHeadBytes[i]) return null
        }

        var declared = 0L
        var digits = 0
        while (cursor < framed.size && framed[cursor] in '0'.code.toByte()..'9'.code.toByte()) {
            declared = declared * 10L + (framed[cursor] - '0'.code.toByte())
            if (declared > PayloadLimits.MAX_PAYLOAD_BYTES) return null
            cursor++
            digits++
        }
        if (digits == 0) return null

        if (framed.size - cursor < frameSepBytes.size) return null
        for (i in frameSepBytes.indices) {
            if (framed[cursor + i] != frameSepBytes[i]) return null
        }
        cursor += frameSepBytes.size

        if (declared <= 0L || (framed.size - cursor - 1).toLong() != declared) return null
        if (framed[framed.lastIndex] != '}'.code.toByte()) return null
        return framed.copyOfRange(cursor, cursor + declared.toInt())
    }

    private fun pruneNamespaceLocked(namespace: String) {
        val safeNs = sanitizeSegment(namespace) ?: return
        val dir = File(File(cacheRootDir, ROOT_SUBDIR), safeNs)
        if (!dir.isDirectory) return
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        val now = System.currentTimeMillis()
        var totalBytes = 0L
        val kept = ArrayList<File>(files.size)
        for (f in files) {
            if (now - f.lastModified() > MAX_CACHE_AGE_MS || f.name.endsWith(".tmp")) {
                try {
                    Files.deleteIfExists(f.toPath())
                } catch (_: IOException) {
                }
            } else {
                kept += f
                totalBytes += f.length().coerceAtLeast(0L)
            }
        }
        var idx = 0
        var remaining = kept.size
        while ((remaining > MAX_NAMESPACE_FILES || totalBytes > MAX_NAMESPACE_BYTES) && idx < kept.size) {
            val f = kept[idx++]
            val len = f.length().coerceAtLeast(0L)
            if (runCatching { Files.deleteIfExists(f.toPath()) }.getOrDefault(false)) {
                remaining--
                totalBytes = (totalBytes - len).coerceAtLeast(0L)
            }
        }
    }

    private fun resolveFile(namespace: String, key: String): File? {
        val safeNs = sanitizeSegment(namespace) ?: return null
        val safeKey = sanitizeKey(key) ?: return null
        val nsDir = File(File(cacheRootDir, ROOT_SUBDIR), safeNs)
        val file = File(nsDir, "$safeKey.cache")
        return try {
            val canonicalNs = nsDir.canonicalFile.path + File.separator
            val canonicalTarget = file.canonicalFile.path
            if (canonicalTarget.startsWith(canonicalNs)) file else null
        } catch (_: IOException) {
            null
        }
    }

    private fun deleteTree(file: File, keepRoot: Boolean): Boolean {
        if (Files.isSymbolicLink(file.toPath())) {
            return runCatching { Files.deleteIfExists(file.toPath()) }.getOrDefault(false)
        }
        var ok = true
        if (file.isDirectory) {
            val children = file.listFiles() ?: return false
            for (child in children) {
                if (!deleteTree(child, keepRoot = false)) ok = false
            }
        }
        if (!keepRoot) {
            if (!runCatching { Files.deleteIfExists(file.toPath()) }.getOrDefault(false)) ok = false
        }
        return ok
    }

    private fun sanitizeSegment(segment: String): String? {
        if (segment == "." || segment == "..") return null
        return if (SAFE_SEGMENT.matches(segment)) segment else null
    }

    private fun sanitizeKey(key: String): String? {
        if (!SAFE_KEY.matches(key)) return null
        if (key.split('/').any { it == "." || it == ".." }) return null
        return key.replace('/', File.separatorChar)
    }

    companion object {
        private const val TAG = "LyricCacheStore"
        const val CURRENT_CACHE_VERSION = 1
        private const val ROOT_SUBDIR = "superlyricx_cache"
        private const val MAX_CACHE_AGE_MS = 30L * 24L * 60L * 60L * 1000L
        private const val MAX_NAMESPACE_BYTES = 32L * 1024L * 1024L
        private const val MAX_NAMESPACE_FILES = 1000
        private const val PRUNE_INTERVAL = 30

        const val NS_NETEASE = "Netease"
        const val NS_KUGOU = "Kugou"
        const val NS_QQ = "QQ"
        const val NS_LRCLIB = "LrcLib"
        const val NS_RECOGNITION = "Recognition"
        const val NS_TRACK_INDEX = "TrackIndex"
        const val NAMESPACE_VERIFIED_OFFSET = "VerifiedOffset"
        const val NS_PLUGIN_PREFIX = "plugin_"

        private val SAFE_SEGMENT = Regex("^[A-Za-z0-9._-]+$")
        private val SAFE_KEY = Regex("^[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*$")

        @JvmStatic
        fun hashKey(raw: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        @JvmStatic
        fun pluginNamespace(pluginId: String): String {
            val safe = pluginId.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
            val suffix = if (safe.isEmpty() || safe == "." || safe == "..") hashKey(pluginId) else safe
            return "$NS_PLUGIN_PREFIX$suffix"
        }
    }
}
