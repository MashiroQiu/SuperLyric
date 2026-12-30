/*
 * This file is part of SuperLyric. Licensed under the GNU General Public License, version 3.
 * Copyright (C) 2026 HChenX
 */
package com.hchen.superlyric.lyricon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import com.hchen.superlyric.core.AccessPolicy
import com.hchen.superlyric.reload.SdkWorkers
import com.hchen.superlyricapi.LyricListener
import com.hchen.superlyricapi.Receiver
import com.hchen.superlyricapi.SuperLyric
import com.hchen.superlyricapi.model.Line
import com.hchen.superlyricapi.model.Lyric
import com.hchen.superlyricapi.v4.ISuperLyricService
import com.hchen.superlyricapi.wire.Frame
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

class ServiceRecoveryTest {
    private val service = mock(ISuperLyricService::class.java)
    private val binder = mock(IBinder::class.java).also {
        `when`(it.interfaceDescriptor).thenReturn(ISuperLyricService.DESCRIPTOR)
        `when`(it.queryLocalInterface(ISuperLyricService.DESCRIPTOR)).thenReturn(service)
    }

    @AfterEach
    fun cleanup() {
        SuperLyric.receiver().unregisterAll()
        SdkWorkers.resetTransport()
    }

    @Test
    fun `an early SystemUI can subscribe and replay the current song without a new track event`() {
        val receiver = SuperLyric.receiver()
        val listener = mock(LyricListener::class.java)
        assertEquals(Receiver.RegisterResult.SERVICE_UNAVAILABLE, receiver.register(listener))
        `when`(service.apiVersion).thenReturn(40)
        val lyric = Lyric("current", "Title", "Artist", "", 1_000L, listOf(Line("line", 0, 1_000)))
        `when`(service.latest()).thenReturn(Frame.full(lyric, null, "com.kugou.android.lite").encode())
        assertTrue(SdkWorkers.recoverTransport(binder))
        assertEquals(Receiver.RegisterResult.OK, receiver.register(listener))
        verify(service).registerListener(any())
        assertEquals("com.kugou.android.lite", receiver.latest()?.publisher)
        assertFalse(SdkWorkers.recoverTransport(binder))
        verify(binder).linkToDeath(any(), eq(0))
    }

    @Test
    fun `a denied or unrelated endpoint cannot become the lyric service`() {
        assertFalse(SdkWorkers.recoverTransport(mock(IBinder::class.java)))
        `when`(service.apiVersion).thenReturn(0)
        assertFalse(SdkWorkers.recoverTransport(binder))
        verify(binder, never()).linkToDeath(any(), eq(0))
    }

    @Test
    fun `the bridge discards a screen-off reply and subscribes on the next screen-on`() {
        fun field(name: String) = LyriconBridge::class.java.getDeclaredField(name).apply { isAccessible = true }
        val context = mock(Context::class.java)
        val bridge = LyriconBridge
        val events = field("broadcasts").get(null) as BroadcastReceiver
        val worker = field("worker").get(null) as ExecutorService
        val handler = mock(Handler::class.java)
        doAnswer { it.getArgument<Runnable>(0).run(); true }.`when`(handler).post(any(Runnable::class.java))
        val extras = mock(Bundle::class.java)
        `when`(extras.getBinder(AccessPolicy.V4_SERVICE)).thenReturn(binder)
        `when`(service.apiVersion).thenReturn(40)
        val saved = listOf("app", "handler", "screenOn", "retryCount", "registrationId", "providerRetryCount")
            .map(::field).associateWith { it.get(null) }
        fun screen(action: String) {
            val intent = mock(Intent::class.java)
            `when`(intent.action).thenReturn(action)
            events.onReceive(context, intent)
            worker.submit {}.get(5, TimeUnit.SECONDS)
        }
        fun request(): BroadcastReceiver {
            val call = mockingDetails(context).invocations.last { it.method.name == "sendOrderedBroadcast" }
            val reply = spy(call.arguments[2] as BroadcastReceiver)
            doReturn(extras).`when`(reply).getResultExtras(false)
            return reply
        }
        try {
            bridge.handler = handler
            field("app").set(null, context)
            screen(Intent.ACTION_SCREEN_ON)
            val stale = request()
            screen(Intent.ACTION_SCREEN_OFF)
            stale.onReceive(context, null)
            worker.submit {}.get(5, TimeUnit.SECONDS)
            verifyNoInteractions(service)
            clearInvocations(context)
            screen(Intent.ACTION_SCREEN_ON)
            request().onReceive(context, null)
            worker.submit {}.get(5, TimeUnit.SECONDS)
            verify(service).registerListener(any())
            verify(service).latest()
            assertEquals(0, field("retryCount").getInt(null))
        } finally {
            saved.forEach { (field, value) -> field.set(null, value) }
        }
    }

    @Test
    fun `death of an old endpoint cannot disconnect its replacement`() {
        `when`(service.apiVersion).thenReturn(40)
        assertTrue(SdkWorkers.recoverTransport(binder))
        val old = ArgumentCaptor.forClass(IBinder.DeathRecipient::class.java)
        verify(binder).linkToDeath(old.capture(), eq(0))
        SdkWorkers.resetTransport()
        verify(binder).unlinkToDeath(old.value, 0)
        assertTrue(SdkWorkers.recoverTransport(binder))
        old.value.binderDied()
        assertEquals(40, SuperLyric.serverApiVersion())
    }

    @Test
    fun `resetTransport ignores missing death link during hot reload`() {
        `when`(service.apiVersion).thenReturn(40)
        assertTrue(SdkWorkers.recoverTransport(binder))
        `when`(binder.unlinkToDeath(any(), eq(0)))
            .thenThrow(NoSuchElementException("Death link does not exist (NAME_NOT_FOUND)"))
        assertDoesNotThrow { SdkWorkers.resetTransport() }
    }
}
