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

import androidx.annotation.NonNull;

import com.hchen.superlyricapi.v4.ILyricFrameListener;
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
 * 4.0 frame listener registry and timeout-protected broadcaster.
 */
final class FrameBroadcaster {
    private static final String TAG = "SLX-Frames";

    static final int REGISTER_OK = 0;
    static final int REGISTER_REJECTED = 2;
    static final int REGISTER_QUOTA = 3;

    private static final class Entry {
        final int uid;
        final int pid;
        final String pkg;
        final ILyricFrameListener listener;
        final IBinder.DeathRecipient deathRecipient;

        Entry(ILyricFrameListener listener, IBinder.DeathRecipient deathRecipient, int uid, int pid, String pkg) {
            this.uid = uid;
            this.pid = pid;
            this.pkg = pkg;
            this.listener = listener;
            this.deathRecipient = deathRecipient;
        }
    }

    private final SubscriberBudget budget = new SubscriberBudget();
    private final Object registrationLock = new Object();
    private final ConcurrentHashMap<IBinder, Entry> listeners = new ConcurrentHashMap<>();

    private final ExecutorService callExecutor = new ThreadPoolExecutor(
        4, 4, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32), runnable -> {
        Thread thread = new Thread(runnable, "SLX-FrameCall");
        thread.setDaemon(true);
        return thread;
    }, new ThreadPoolExecutor.CallerRunsPolicy());

    int register(@NonNull ILyricFrameListener listener, int uid, int pid, @NonNull String pkg) {
        IBinder binder = listener.asBinder();
        Entry entry;
        synchronized (registrationLock) {
            SubscriberBudget.Admission admission = budget.admit(binder, uid);
            if (admission == SubscriberBudget.Admission.AT_GLOBAL_LIMIT
                || admission == SubscriberBudget.Admission.AT_UID_LIMIT) {
                SlxLog.w(TAG, "Refusing v4 listener by quota: uid=" + uid + ", pkg=" + pkg);
                return REGISTER_QUOTA;
            }
            if (admission == SubscriberBudget.Admission.DUPLICATE) {
                return REGISTER_OK;
            }
            IBinder.DeathRecipient deathRecipient = () -> {
                synchronized (registrationLock) {
                    if (listeners.remove(binder) != null) budget.release(binder);
                }
                SlxLog.i(TAG, "v4 listener died: " + binder);
            };
            entry = new Entry(listener, deathRecipient, uid, pid, pkg);
            listeners.put(binder, entry);
        }

        try {
            binder.linkToDeath(entry.deathRecipient, 0);
        } catch (Throwable t) {
            synchronized (registrationLock) {
                if (listeners.remove(binder, entry)) budget.release(binder);
            }
            return REGISTER_REJECTED;
        }

        boolean registered;
        synchronized (registrationLock) {
            registered = listeners.get(binder) == entry;
        }
        if (!registered) {
            try {
                binder.unlinkToDeath(entry.deathRecipient, 0);
            } catch (Throwable ignored) {
            }
            return REGISTER_REJECTED;
        }
        SlxLog.i(TAG, "Registered v4 listener: pkg=" + pkg + ", pid=" + pid);
        return REGISTER_OK;
    }

    void unregister(@NonNull ILyricFrameListener listener, int pid, @NonNull String pkg) {
        IBinder binder = listener.asBinder();
        Entry entry;
        synchronized (registrationLock) {
            entry = listeners.remove(binder);
            if (entry == null) return;
            budget.release(binder);
        }
        try {
            binder.unlinkToDeath(entry.deathRecipient, 0);
        } catch (Throwable ignored) {
        }
        SlxLog.i(TAG, "Unregistered v4 listener: pkg=" + pkg + ", pid=" + pid);
    }

    boolean isRegistered(@NonNull ILyricFrameListener listener) {
        return listeners.containsKey(listener.asBinder());
    }

    void broadcast(@NonNull byte[] frame) {
        if (listeners.isEmpty()) return;
        List<Entry> snapshot = new ArrayList<>(listeners.values());
        List<IBinder> dead = null;
        for (Entry entry : snapshot) {
            IBinder binder = entry.listener.asBinder();
            if (!listeners.containsKey(binder)) continue;
            if (!call(entry, frame)) {
                if (dead == null) dead = new ArrayList<>();
                dead.add(binder);
            }
        }
        if (dead != null) {
            for (IBinder binder : dead) {
                Entry removed;
                synchronized (registrationLock) {
                    removed = listeners.remove(binder);
                    if (removed != null) budget.release(binder);
                }
                if (removed != null) {
                    try {
                        binder.unlinkToDeath(removed.deathRecipient, 0);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    void deliver(@NonNull ILyricFrameListener listener, @NonNull byte[] frame) {
        IBinder binder = listener.asBinder();
        Entry entry = listeners.get(binder);
        if (entry == null) return;
        if (!call(entry, frame)) {
            boolean removed;
            synchronized (registrationLock) {
                removed = listeners.remove(binder, entry);
                if (removed) budget.release(binder);
            }
            if (removed) {
                try {
                    binder.unlinkToDeath(entry.deathRecipient, 0);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private boolean call(@NonNull Entry entry, @NonNull byte[] frame) {
        IBinder binder = entry.listener.asBinder();
        try {
            Future<?> future = callExecutor.submit(() -> {
                try {
                    entry.listener.onFrame(frame);
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
                return null;
            });
            try {
                future.get(SubscriberBudget.CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                budget.recordSuccess(binder);
                return true;
            } catch (TimeoutException e) {
                future.cancel(true);
                int timeouts = budget.recordTimeout(binder);
                return timeouts < SubscriberBudget.MAX_CONSECUTIVE_TIMEOUTS;
            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                return true;
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException && cause.getCause() != null) {
                    cause = cause.getCause();
                }
                boolean isDead = (cause instanceof DeadObjectException)
                    || !binder.isBinderAlive()
                    || (cause != null && cause.getMessage() != null
                    && cause.getMessage().contains("remote process probably died"));
                return !isDead;
            }
        } catch (Throwable t) {
            return true;
        }
    }
    Bundle retire() {
        Bundle saved = new Bundle();
        int index = 0;
        for (Entry entry : listeners.values()) {
            Bundle record = new Bundle();
            record.putBinder("binder", entry.listener.asBinder());
            record.putInt("uid", entry.uid);
            record.putInt("pid", entry.pid);
            record.putString("package", entry.pkg);
            saved.putBundle(Integer.toString(index++), record);
            unregister(entry.listener, entry.pid, entry.pkg);
        }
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
            if (binder == null || !binder.isBinderAlive() || pkg == null || !AccessPolicy.allowsV4(uid)) continue;
            register(ILyricFrameListener.Stub.asInterface(binder), uid, record.getInt("pid"), pkg);
        }
    }
}
