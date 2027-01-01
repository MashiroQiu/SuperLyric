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

import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.Bundle;
import android.os.RemoteCallbackList;

import androidx.annotation.NonNull;

import com.hchen.superlyricapi.ISuperLyricReceiver;
import com.hchen.superlyricx.service.config.SlxLog;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 3.x receiver registry with RemoteCallbackList death cleanup, `<35` vs `>=35` capability
 * tracking, quota enforcement, and timeout-protected broadcast.
 */
final class ReceiverBroadcaster {
    private static final String TAG = "SLX-Receiver";

    private static final class Entry {
        final int uid;
        final int pid;
        final String pkg;
        final ISuperLyricReceiver receiver;
        final boolean supportsFullLyric;

        Entry(@NonNull ISuperLyricReceiver receiver, boolean supportsFullLyric, int uid, int pid, String pkg) {
            this.uid = uid;
            this.pid = pid;
            this.pkg = pkg;
            this.receiver = receiver;
            this.supportsFullLyric = supportsFullLyric;
        }
    }

    private final SubscriberBudget budget = new SubscriberBudget();
    private final Object registrationLock = new Object();
    private final ConcurrentHashMap<IBinder, Entry> entries = new ConcurrentHashMap<>();
    private final RemoteCallbackList<ISuperLyricReceiver> callbacks;

    ReceiverBroadcaster() {
        this.callbacks = new RemoteCallbackList<>() {
            @Override
            public void onCallbackDied(ISuperLyricReceiver callback) {
                super.onCallbackDied(callback);
                IBinder binder = callback.asBinder();
                synchronized (registrationLock) {
                    entries.remove(binder);
                    budget.release(binder);
                }
                SlxLog.i(TAG, "3.x receiver died: " + binder);
            }
        };
    }

    private final ExecutorService callExecutor = new ThreadPoolExecutor(
        4, 4, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32), runnable -> {
        Thread thread = new Thread(runnable, "SLX-ReceiverCall");
        thread.setDaemon(true);
        return thread;
    }, new ThreadPoolExecutor.CallerRunsPolicy());

    @FunctionalInterface
    interface Invocation {
        void invoke(@NonNull ISuperLyricReceiver receiver, boolean supportsFullLyric) throws Throwable;
    }

    void register(@NonNull ISuperLyricReceiver receiver, int uid, int pid, @NonNull String pkg,
                  boolean supportsFullLyric) {
        synchronized (registrationLock) {
            IBinder binder = receiver.asBinder();
            SubscriberBudget.Admission admission = budget.admit(binder, uid);
            if (admission == SubscriberBudget.Admission.AT_GLOBAL_LIMIT
                || admission == SubscriberBudget.Admission.AT_UID_LIMIT) {
                SlxLog.w(TAG, "Refusing 3.x receiver by quota: uid=" + uid + ", pkg=" + pkg);
                return;
            }
            Entry entry = new Entry(receiver, supportsFullLyric, uid, pid, pkg);
            if (admission == SubscriberBudget.Admission.DUPLICATE) {
                entries.put(binder, entry);
                return;
            }
            entries.put(binder, entry);
            if (!callbacks.register(receiver)) {
                entries.remove(binder, entry);
                budget.release(binder);
                return;
            }
            SlxLog.i(TAG, "Registered 3.x receiver: pkg=" + pkg + ", pid=" + pid + ", full=" + supportsFullLyric);
        }
    }

    void unregister(@NonNull ISuperLyricReceiver receiver, int pid, @NonNull String pkg) {
        synchronized (registrationLock) {
            IBinder binder = receiver.asBinder();
            if (callbacks.unregister(receiver)) {
                entries.remove(binder);
                budget.release(binder);
                SlxLog.i(TAG, "Unregistered 3.x receiver: pkg=" + pkg + ", pid=" + pid);
            }
        }
    }

    boolean isRegistered(@NonNull ISuperLyricReceiver receiver) {
        return entries.containsKey(receiver.asBinder());
    }

    void broadcast(@NonNull String action, @NonNull Invocation invocation) {
        int itemCount = callbacks.beginBroadcast();
        List<ISuperLyricReceiver> dead = null;
        try {
            for (int i = 0; i < itemCount; i++) {
                ISuperLyricReceiver receiver = callbacks.getBroadcastItem(i);
                if (receiver == null) continue;
                IBinder binder = receiver.asBinder();
                Entry entry = entries.get(binder);
                boolean supportsFullLyric = entry != null && entry.supportsFullLyric;
                try {
                    Future<?> future = callExecutor.submit(() -> {
                        try {
                            invocation.invoke(receiver, supportsFullLyric);
                        } catch (Throwable t) {
                            throw new RuntimeException(t);
                        }
                        return null;
                    });
                    try {
                        future.get(SubscriberBudget.CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                        budget.recordSuccess(binder);
                    } catch (TimeoutException e) {
                        future.cancel(true);
                        int timeouts = budget.recordTimeout(binder);
                        if (timeouts >= SubscriberBudget.MAX_CONSECUTIVE_TIMEOUTS) {
                            if (dead == null) dead = new ArrayList<>();
                            dead.add(receiver);
                        }
                    } catch (InterruptedException e) {
                        future.cancel(true);
                        Thread.currentThread().interrupt();
                        break;
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause();
                        if (cause instanceof RuntimeException && cause.getCause() != null) {
                            cause = cause.getCause();
                        }
                        throw cause;
                    }
                } catch (Throwable t) {
                    boolean isDead = (t instanceof DeadObjectException)
                        || !binder.isBinderAlive()
                        || (t.getMessage() != null && t.getMessage().contains("remote process probably died"));
                    if (isDead) {
                        if (dead == null) dead = new ArrayList<>();
                        dead.add(receiver);
                    }
                }
            }
        } finally {
            try {
                callbacks.finishBroadcast();
            } catch (Throwable t) {
                SlxLog.e(TAG, "finishBroadcast failed during " + action, t);
            }
            if (dead != null) {
                for (ISuperLyricReceiver receiver : dead) {
                    IBinder binder = receiver.asBinder();
                    synchronized (registrationLock) {
                        callbacks.unregister(receiver);
                        entries.remove(binder);
                        budget.release(binder);
                    }
                }
            }
        }
    }
    Bundle retire() {
        Bundle saved = new Bundle();
        int index = 0;
        for (Entry entry : entries.values()) {
            Bundle record = new Bundle();
            record.putBinder("binder", entry.receiver.asBinder());
            record.putInt("uid", entry.uid);
            record.putInt("pid", entry.pid);
            record.putString("package", entry.pkg);
            saved.putBundle(Integer.toString(index++), record);
            unregister(entry.receiver, entry.pid, entry.pkg);
        }
        callbacks.kill();
        callExecutor.shutdownNow();
        return saved;
    }

    void restore(Bundle saved) {
        if (saved == null) return;
        for (String key : saved.keySet()) {
            Bundle record = saved.getBundle(key);
            if (record == null) continue;
            IBinder binder = record.getBinder("binder");
            int uid = record.getInt("uid");
            String pkg = record.getString("package");
            if (binder == null || !binder.isBinderAlive() || pkg == null || !AccessPolicy.allowsLegacy(uid)) continue;
            register(ISuperLyricReceiver.Stub.asInterface(binder), uid, record.getInt("pid"), pkg, AccessPolicy.supportsFullLegacyLyric(pkg, uid));
        }
    }
}
