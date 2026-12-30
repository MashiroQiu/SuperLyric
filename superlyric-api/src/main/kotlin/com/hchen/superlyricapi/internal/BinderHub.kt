/*
 * This file is part of SuperLyricApi.
 *
 * SuperLyricApi is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Copyright (C) 2025–2026 HChenX
 */
package com.hchen.superlyricapi.internal

import android.annotation.SuppressLint
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.hchen.superlyricapi.BuildConfig
import com.hchen.superlyricapi.v4.ISuperLyricService

/**
 * 服务定位。binder 死亡后清空缓存，下一次调用重新探测。
 */
@SuppressLint("SoonBlockedPrivateApi", "DiscouragedPrivateApi", "PrivateApi")
internal object BinderHub {
    private const val TAG = "SuperLyric"
    private const val SERVICE_V4 = "super_lyric.v4"
    private const val SERVICE_LEGACY = "super_lyric"

    @Volatile
    private var cached: Transport? = null
    private var watched: Pair<IBinder, IBinder.DeathRecipient>? = null

    @Volatile
    private var injected: Transport? = null

    /**
     * 获取传输实现，结果会缓存。
     *
     * @return 传输实现；服务不存在时为 null
     */
    fun transport(): Transport? {
        injected?.let { return it }
        cached?.let { return it }

        return synchronized(this) {
            cached ?: probe().also { cached = it }
        }
    }

    fun reset() {
        synchronized(this) {
            cached = null
            watched?.let { (binder, recipient) ->
                try {
                    binder.unlinkToDeath(recipient, 0)
                } catch (ignored: NoSuchElementException) {
                    // Binder may already be dead or unlinked on hot reload.
                }
            }
            watched = null
        }
    }

    /** 仅补齐进程启动时缺失的 V4 服务，不替换已恢复的连接。 */
    fun recoverV4(binder: IBinder): Boolean {
        if (cached != null || binder.interfaceDescriptor != ISuperLyricService.DESCRIPTOR) return false
        val transport = V4Transport.probe(binder) ?: return false
        if (transport.apiVersion() < BuildConfig.API_VERSION) return false
        return synchronized(this) {
            if (cached != null || !watch(binder, transport)) return@synchronized false
            cached = transport
            true
        }
    }

    /**
     * 测试用：覆盖探测结果。
     */
    fun injectForTest(transport: Transport?) {
        injected = transport
        cached = null
    }

    private fun probe(): Transport? {
        probeService(SERVICE_V4) { binder ->
            V4Transport.probe(binder)?.takeIf { watch(binder, it) }
        }?.let { return it }

        probeService(SERVICE_LEGACY) { binder ->
            LegacyTransport.probe(binder)?.takeIf { watch(binder, it) }?.also {
                Log.i(TAG, "Falling back to the legacy 3.x service")
            }
        }?.let { return it }

        return null
    }

    private inline fun probeService(name: String, create: (IBinder) -> Transport?): Transport? = try {
        (Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, name) as? IBinder)?.let(create)
    } catch (t: Throwable) {
        Log.w(TAG, "Service probe failed for $name: ${t.message}")
        null
    }

    private fun watch(binder: IBinder, transport: Transport): Boolean = try {
        val recipient = IBinder.DeathRecipient {
            synchronized(this) {
                if (cached === transport) {
                    cached = null
                    watched = null
                }
            }
        }
        binder.linkToDeath(recipient, 0)
        watched = binder to recipient
        true
    } catch (ignored: RemoteException) {
        false
    }
}
