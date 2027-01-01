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
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import io.github.libxposed.api.XposedInterface;

/** Only framework Binder objects and the lock cross the module class-loader boundary. */
final class ReloadEndpoints {
    private final Binder[] endpoints;
    private final ReentrantReadWriteLock lock;
    private IBinder[] targets;

    ReloadEndpoints(XposedInterface module, Map<String, Object> state) throws ReflectiveOperationException {
        if (state == null) {
            endpoints = new Binder[]{new Binder(), new Binder(), new Binder(), new Binder()};
            lock = new ReentrantReadWriteLock(true);
        } else {
            endpoints = (Binder[]) state.get("endpoints");
            lock = (ReentrantReadWriteLock) state.get("lock");
        }
        module.hook(Binder.class.getDeclaredMethod("onTransact", int.class, Parcel.class, Parcel.class, int.class))
            .setId("slx.reload.endpoints")
            .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
            .intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object binder = chain.getThisObject();
                    for (int i = 0; i < endpoints.length; i++) {
                        if (binder != endpoints[i]) continue;
                        lock.readLock().lock();
                        try {
                            if (targets == null) throw new RemoteException("SuperLyricX reloading");
                            return targets[i].transact((int) chain.getArg(0), (Parcel) chain.getArg(1),
                                (Parcel) chain.getArg(2), (int) chain.getArg(3));
                        } finally {
                            lock.readLock().unlock();
                        }
                    }
                    return chain.proceed();
                }
            });
    }

    void publish(Binder legacy, Binder v4, Binder status, Binder plugins) {
        lock.writeLock().lock();
        try {
            Binder[] next = {legacy, v4, status, plugins};
            for (int i = 0; i < next.length; i++) {
                String descriptor = next[i].getInterfaceDescriptor();
                if (descriptor != null) endpoints[i].attachInterface(null, descriptor);
            }
            targets = next;
        } finally {
            lock.writeLock().unlock();
        }
    }

    Binder legacy() { return endpoints[0]; }
    Binder v4() { return endpoints[1]; }
    Binder status() { return endpoints[2]; }
    Binder plugins() { return endpoints[3]; }

    Map<String, Object> retire() throws InterruptedException {
        if (!lock.writeLock().tryLock(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("SuperLyricX service transactions still active");
        }
        try {
            targets = null;
            Map<String, Object> saved = new HashMap<>();
            saved.put("endpoints", endpoints);
            saved.put("lock", lock);
            return saved;
        } finally {
            lock.writeLock().unlock();
        }
    }
}
