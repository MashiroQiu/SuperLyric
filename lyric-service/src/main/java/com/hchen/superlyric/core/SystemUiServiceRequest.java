/*
 * This file is part of SuperLyric. Licensed under the GNU General Public License, version 3.
 * Copyright (C) 2026 HChenX
 */
package com.hchen.superlyric.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;

/** SystemUI 可能先于 systemReady 绑定，启动时的服务表不会收到后续新增的 Binder。 */
public final class SystemUiServiceRequest extends BroadcastReceiver {
    public static final String ACTION = "com.hchen.superlyric.REQUEST_SYSTEMUI_SERVICE";
    private static final String PERMISSION = "android.permission.STATUS_BAR_SERVICE";
    private final IBinder endpoint;

    SystemUiServiceRequest(IBinder endpoint) {
        this.endpoint = endpoint;
    }

    void register(Context context) {
        IntentFilter filter = new IntentFilter(ACTION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(this, filter, PERMISSION, null, Context.RECEIVER_EXPORTED);
        } else {
            context.registerReceiver(this, filter, PERMISSION, null);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!isOrderedBroadcast() || !ACTION.equals(intent.getAction())
            || !"android".equals(intent.getPackage())) return;
        // 只在受限的有序广播结果中返回稳定端点。调用方仍须通过每次事务的 V4 权限检查。
        Bundle extras = new Bundle();
        extras.putBinder(AccessPolicy.V4_SERVICE, endpoint);
        setResultExtras(extras);
    }
}
