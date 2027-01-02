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

import android.os.Binder;
import android.os.RemoteException;
import android.os.Bundle;
import android.os.IBinder;

import com.hchen.superlyricapi.v4.ILyricFrameListener;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReloadEndpointsTest {
    private static final class Generation {
        final ReloadEndpoints endpoints;
        final XposedInterface.Hooker hook;

        Generation(Map<String, Object> state) throws ReflectiveOperationException {
            XposedInterface module = mock(XposedInterface.class);
            XposedInterface.HookBuilder builder = mock(XposedInterface.HookBuilder.class, RETURNS_SELF);
            when(module.hook(any())).thenReturn(builder);
            endpoints = new ReloadEndpoints(module, state);
            ArgumentCaptor<XposedInterface.Hooker> captor = ArgumentCaptor.forClass(XposedInterface.Hooker.class);
            verify(builder).intercept(captor.capture());
            hook = captor.getValue();
        }
    }

    @Test
    void cachedBindersRouteToReplacementOnly() throws Throwable {
        Generation first = new Generation(null);
        Binder old = mock(Binder.class);
        first.endpoints.publish(mock(Binder.class), old, mock(Binder.class), mock(Binder.class));
        XposedInterface.Chain call = mock(XposedInterface.Chain.class);
        when(call.getThisObject()).thenReturn(first.endpoints.v4());
        when(call.getArg(0)).thenReturn(7);
        when(call.getArg(3)).thenReturn(0);
        first.hook.intercept(call);
        Map<String, Object> state = first.endpoints.retire();
        assertThrows(RemoteException.class, () -> first.hook.intercept(call));
        Generation second = new Generation(state);
        Binder current = mock(Binder.class);
        second.endpoints.publish(mock(Binder.class), current, mock(Binder.class), mock(Binder.class));
        assertSame(first.endpoints.legacy(), second.endpoints.legacy());
        assertSame(first.endpoints.v4(), second.endpoints.v4());
        assertSame(first.endpoints.status(), second.endpoints.status());
        assertSame(first.endpoints.plugins(), second.endpoints.plugins());
        second.hook.intercept(call);
        verify(old, times(1)).transact(7, null, null, 0);
        verify(current, times(1)).transact(7, null, null, 0);
        verify(call, never()).proceed();
    }

    @Test
    void unrelatedBinderIsUntouched() throws Throwable {
        Generation generation = new Generation(null);
        XposedInterface.Chain call = mock(XposedInterface.Chain.class);
        Binder unrelated = mock(Binder.class);
        when(call.getThisObject()).thenReturn(unrelated);
        when(call.proceed()).thenReturn(true);
        assertEquals(true, generation.hook.intercept(call));
        verify(call).proceed();
        verifyNoInteractions(unrelated);
    }
    @Test
    void liveFrameListenerIsRelinkedAfterReload() throws Exception {
        FrameBroadcaster first = new FrameBroadcaster();
        ILyricFrameListener listener = mock(ILyricFrameListener.class);
        IBinder binder = mock(IBinder.class);
        when(listener.asBinder()).thenReturn(binder);
        when(binder.isBinderAlive()).thenReturn(true);
        when(binder.queryLocalInterface(anyString())).thenReturn(listener);
        // A dying listener can lose its link before the old service detaches.
        when(binder.unlinkToDeath(any(), eq(0))).thenThrow(new java.util.NoSuchElementException());
        assertEquals(FrameBroadcaster.REGISTER_OK, first.register(listener, 1000, 42, "com.android.systemui"));
        try (var bundles = mockConstruction(Bundle.class)) {
            Bundle state = first.retire();
            assertEquals(2, bundles.constructed().size());
            assertFalse(first.isRegistered(listener));
            ArgumentCaptor<Bundle> record = ArgumentCaptor.forClass(Bundle.class);
            verify(state).putBundle(eq("0"), record.capture());
            Bundle saved = record.getValue();
            verify(saved).putBinder("binder", binder);
            verify(saved).putString("package", "com.android.systemui");
            verify(saved).putInt("uid", 1000);
            verify(saved).putInt("pid", 42);
            when(state.keySet()).thenReturn(Set.of("0"));
            when(state.getBundle("0")).thenReturn(saved);
            when(saved.getBinder("binder")).thenReturn(binder);
            when(saved.getString("package")).thenReturn("com.android.systemui");
            when(saved.getInt("uid")).thenReturn(1000);
            when(saved.getInt("pid")).thenReturn(42);
            FrameBroadcaster second = new FrameBroadcaster();
            second.restore(state);
            assertTrue(second.isRegistered(listener));
            verify(binder).unlinkToDeath(any(), eq(0));
            verify(binder, times(2)).linkToDeath(any(), eq(0));
            second.retire();
            when(binder.isBinderAlive()).thenReturn(false);
            FrameBroadcaster third = new FrameBroadcaster();
            third.restore(state);
            assertFalse(third.isRegistered(listener));
            third.retire();
        }
    }
}
