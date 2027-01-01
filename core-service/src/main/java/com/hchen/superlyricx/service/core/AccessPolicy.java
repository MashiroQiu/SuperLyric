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

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hchen.superlyricx.service.config.SlxLog;

import java.io.Serializable;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves SuperLyric 3.x / 4.0 Binder service visibility per calling UID.
 *
 * System apps and SuperLyricX receive both services; third-party apps receive the service
 * matching their manifest `superlyricapi` + `superlyricapi_version_code` declaration.
 */
public final class AccessPolicy {
    private static final String TAG = "SLX-Access";

    public static final String LEGACY_SERVICE = "super_lyric";
    public static final String V4_SERVICE = "super_lyric.v4";
    public static final String MODULE_PACKAGE = "com.hchen.superlyricx";

    private static final String META_API = "superlyricapi";
    private static final String META_API_VERSION = "superlyricapi_version_code";
    private static final int API_LEGACY = 31;
    private static final int API_V4 = 40;
    public static final int LEGACY_FULL_API = 35;

    private static final ConcurrentHashMap<Integer, Level> sLevels = new ConcurrentHashMap<>();
    private static volatile Context sContext;
    private static volatile boolean sReceiverRegistered;

    private static final BroadcastReceiver sPackageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            invalidateAll();
        }
    };

    private AccessPolicy() {
    }

    public enum Level {
        DENY(false, false),
        LEGACY(true, false),
        V4(false, true),
        BOTH(true, true);

        private final boolean legacy;
        private final boolean v4;

        Level(boolean legacy, boolean v4) {
            this.legacy = legacy;
            this.v4 = v4;
        }

        public boolean allowsLegacy() {
            return legacy;
        }

        public boolean allowsV4() {
            return v4;
        }
    }

    public static void initialize(@Nullable Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Context target = app != null ? app : context;
        synchronized (AccessPolicy.class) {
            sContext = target;
            if (sReceiverRegistered) return;
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_PACKAGE_ADDED);
            filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
            filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
            filter.addDataScheme("package");
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    target.registerReceiver(sPackageReceiver, filter, Context.RECEIVER_EXPORTED);
                } else {
                    target.registerReceiver(sPackageReceiver, filter);
                }
                sReceiverRegistered = true;
            } catch (Throwable t) {
                SlxLog.w(TAG, "Failed to register package observer", t);
            }
        }
    }

    public static Level levelForUid(int uid) {
        if (uid <= 0) return Level.DENY;
        // System UIDs (e.g. system_server / com.android.systemui) attach during systemReady
        // before AccessPolicy#initialize may have completed; always grant BOTH immediately.
        if (uid < Process.FIRST_APPLICATION_UID) return Level.BOTH;
        Level cached = sLevels.get(uid);
        if (cached != null) return cached;
        Context context = sContext;
        if (context == null) return Level.DENY;

        Level resolved;
        try {
            resolved = resolveUid(context, uid);
        } catch (Throwable t) {
            SlxLog.w(TAG, "Failed to resolve access for uid=" + uid, t);
            return Level.DENY;
        }
        if (resolved == null) return Level.DENY;
        Level prev = sLevels.putIfAbsent(uid, resolved);
        return prev != null ? prev : resolved;
    }

    public static boolean isModuleUid(int uid) {
        if (uid < Process.FIRST_APPLICATION_UID) return true;
        Context context = sContext;
        if (context == null) return false;
        try {
            String[] pkgs = context.getPackageManager().getPackagesForUid(uid);
            if (pkgs == null) return false;
            for (String pkg : pkgs) {
                if (MODULE_PACKAGE.equals(pkg)) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static boolean allowsLegacy(int uid) {
        return levelForUid(uid).allowsLegacy();
    }

    public static boolean allowsV4(int uid) {
        return levelForUid(uid).allowsV4();
    }

    public static boolean supportsFullLegacy(int versionCode) {
        return versionCode >= LEGACY_FULL_API;
    }

    public static int apiVersionOf(@Nullable String packageName) {
        Context context = sContext;
        if (context == null || packageName == null || packageName.isEmpty()) return 0;
        try {
            ApplicationInfo info = context.getPackageManager()
                .getApplicationInfo(packageName, PackageManager.GET_META_DATA);
            return info.metaData == null ? 0 : readInt(info.metaData, META_API_VERSION);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static int apiVersionOfUid(int uid) {
        Context context = sContext;
        if (context == null || uid <= 0) return 0;
        try {
            String[] pkgs = context.getPackageManager().getPackagesForUid(uid);
            if (pkgs == null) return 0;
            int max = 0;
            for (String pkg : pkgs) {
                max = Math.max(max, apiVersionOf(pkg));
            }
            return max;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static boolean supportsFullLegacyLyric(@Nullable String packageName, int uid) {
        int version = apiVersionOf(packageName);
        if (version <= 0) version = apiVersionOfUid(uid);
        return supportsFullLegacy(version);
    }

    public static void invalidateAll() {
        sLevels.clear();
    }

    public static void invalidateUid(int uid) {
        if (uid > 0) sLevels.remove(uid);
    }

    public static Level resolve(boolean system, boolean isModule, boolean marked, int versionCode) {
        if (system || isModule) return Level.BOTH;
        if (!marked) return Level.DENY;
        if (versionCode >= API_V4) return Level.V4;
        if (versionCode >= API_LEGACY) return Level.LEGACY;
        return Level.DENY;
    }

    @Nullable
    private static Level resolveUid(@NonNull Context context, int uid) {
        if (uid < Process.FIRST_APPLICATION_UID) return Level.BOTH;
        PackageManager pm = context.getPackageManager();
        String[] pkgs;
        try {
            pkgs = pm.getPackagesForUid(uid);
        } catch (Throwable t) {
            return null;
        }
        if (pkgs == null || pkgs.length == 0) return Level.DENY;

        boolean sawPackage = false;
        boolean sawLegacy = false;
        boolean sawV4 = false;

        for (String pkg : pkgs) {
            if (pkg == null || pkg.isEmpty()) continue;
            ApplicationInfo info;
            try {
                info = pm.getApplicationInfo(pkg, PackageManager.GET_META_DATA);
            } catch (PackageManager.NameNotFoundException e) {
                continue;
            } catch (Throwable t) {
                return null;
            }
            sawPackage = true;
            Level level = resolvePackage(info, pkg);
            if (level == Level.BOTH) return Level.BOTH;
            if (level == Level.V4) sawV4 = true;
            if (level == Level.LEGACY) sawLegacy = true;
        }

        if (!sawPackage) return null;
        if (sawLegacy && sawV4) return Level.BOTH;
        if (sawV4) return Level.V4;
        if (sawLegacy) return Level.LEGACY;
        return Level.DENY;
    }

    @NonNull
    private static Level resolvePackage(@NonNull ApplicationInfo info, @NonNull String pkg) {
        boolean system = (info.flags
            & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        if (system || MODULE_PACKAGE.equals(pkg)) return Level.BOTH;
        Bundle meta = info.metaData;
        if (meta == null) return Level.DENY;
        boolean marked = readBoolean(meta, META_API);
        int versionCode = readInt(meta, META_API_VERSION);
        return resolve(false, false, marked, versionCode);
    }

    private static boolean readBoolean(@NonNull Bundle meta, @NonNull String key) {
        Object raw = rawMetadata(meta, key);
        if (raw instanceof Boolean b) return b;
        if (raw instanceof String s) return Boolean.parseBoolean(s.trim());
        if (raw instanceof Number n) return n.intValue() != 0;
        return false;
    }

    private static int readInt(@NonNull Bundle meta, @NonNull String key) {
        Object raw = rawMetadata(meta, key);
        if (raw instanceof Number n) return n.intValue();
        if (raw instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    @Nullable
    private static Object rawMetadata(@NonNull Bundle meta, @NonNull String key) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return meta.getSerializable(key, Serializable.class);
        }
        return legacyRawMetadata(meta, key);
    }

    @SuppressWarnings("deprecation") // API < 33 fallback for untyped Bundle meta-data read
    @Nullable
    private static Object legacyRawMetadata(@NonNull Bundle meta, @NonNull String key) {
        return meta.get(key);
    }

    static synchronized void closeForReload() {
        if (sReceiverRegistered && sContext != null) {
            try {
                sContext.unregisterReceiver(sPackageReceiver);
            } catch (RuntimeException e) {
                SlxLog.w(TAG, "Could not remove package observer", e);
            }
        }
        sReceiverRegistered = false;
        sContext = null;
        sLevels.clear();
    }
}
