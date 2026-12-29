/*
 * This file is part of SuperLyric. Licensed under the GNU General Public License, version 3.
 * Copyright (C) 2026 HChenX
 */
package com.hchen.superlyric.core;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.IBinder;

import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SystemUiServiceRequestTest {
    @Test
    void requiresStatusBarPermission() {
        Context context = mock(Context.class);
        SystemUiServiceRequest receiver = new SystemUiServiceRequest(mock(IBinder.class));
        receiver.register(context);
        verify(context).registerReceiver(same(receiver), any(IntentFilter.class),
            eq("android.permission.STATUS_BAR_SERVICE"), isNull());
    }

    @Test
    void onlyAnOrderedRequestTargetedAtAndroidGetsTheEndpoint() {
        IBinder endpoint = mock(IBinder.class);
        SystemUiServiceRequest receiver = spy(new SystemUiServiceRequest(endpoint));
        Intent intent = mock(Intent.class);
        when(intent.getAction()).thenReturn(SystemUiServiceRequest.ACTION);
        when(intent.getPackage()).thenReturn("android");
        receiver.onReceive(null, intent);
        doReturn(true).when(receiver).isOrderedBroadcast();
        when(intent.getPackage()).thenReturn(null);
        receiver.onReceive(null, intent);
        verify(receiver, never()).setResultExtras(any());
        when(intent.getPackage()).thenReturn("android");
        try (MockedConstruction<Bundle> bundles = mockConstruction(Bundle.class)) {
            receiver.onReceive(null, intent);
            Bundle extras = bundles.constructed().get(0);
            verify(extras).putBinder(AccessPolicy.V4_SERVICE, endpoint);
            verify(receiver).setResultExtras(extras);
        }
    }
}
