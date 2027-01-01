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

package com.hchen.superlyricx;

import static com.hchen.hooktool.config.HookConfig.LOG_D;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import androidx.annotation.Nullable;
import java.util.HashMap;
import java.util.Map;

import androidx.annotation.NonNull;

import com.hchen.hooktool.config.HookConfig;
import com.hchen.hooktool.entry.ModuleData;
import com.hchen.hooktool.entry.ModuleEntrance;
import com.hchen.hooktool.util.prefs.PrefsTool;
import com.hchen.superlyricx.plugin.app.AppHookPluginLoader;
import com.hchen.superlyricx.service.config.SlxPrefs;
import com.hchen.superlyricx.service.core.SuperLyricSystemService;

import java.util.Set;

/**
 * LSPosed module entrance for SuperLyricX.
 *
 * Core module hooks live exclusively in `system_server` (`system` scope).
 * Third-party music app processes are entered strictly on demand when the user installs and
 * enables an `APP_HOOK` / `HYBRID` `.slxp` plugin targeting that package.
 */
public final class HookEntrance extends ModuleEntrance {
    private static final String TAG = "SuperLyricX";

    private boolean systemServer;
    private final Map<String, ApplicationInfo> packages = new HashMap<>();
    private final Map<String, ClassLoader> loaders = new HashMap<>();

    @Override
    public void loadConfig() {
        HookConfig.setLogTag(TAG);
        HookConfig.setPrefsName(SlxPrefs.PREFS_NAME);
        int level = BuildConfig.DEBUG ? LOG_D : readRemoteLogLevel();
        HookConfig.setLogLevel(level);
        HookConfig.setHookSuccessLogEnabled(BuildConfig.DEBUG || level == LOG_D);
    }

    @NonNull
    @Override
    public Set<String> skipPackages() {
        return Set.of(
            "com.miui.contentcatcher",
            "com.android.providers.settings",
            "com.android.server.telecom",
            "com.google.android.webview"
        );
    }

    @Override
    public void handleSystemServerStarting(@NonNull SystemServerStartingParam param) {
        super.handleSystemServerStarting(param);
        ModuleData.setClassLoader(param.getClassLoader());
        systemServer = true;
        new SuperLyricSystemService(BuildConfig.DEBUG).install(param.getClassLoader(), this, null);
    }

    @Override
    public void handlePackageReady(@NonNull PackageReadyParam param) {
        super.handlePackageReady(param);
        String pkg = param.getPackageName();
        if ("android".equals(pkg) || BuildConfig.APPLICATION_ID.equals(pkg)) return;

        ApplicationInfo info = param.getApplicationInfo();
        if (info != null) loadPlugins(pkg, info, param.getClassLoader());
    }

    private void loadPlugins(String pkg, ApplicationInfo info, ClassLoader loader) {
        packages.put(pkg, info);
        loaders.put(pkg, loader);
        ModuleData.setClassLoader(loader);
        ClassLoader host = HookEntrance.class.getClassLoader();
        if (host != null) AppHookPluginLoader.loadForPackage(this, pkg,
            info.processName != null ? info.processName : pkg, loader, info, host, BuildConfig.VERSION_CODE);
    }

    @Override
    public boolean isHotReloadingAllowed(@NonNull String packageName) {
        return android.os.Looper.myLooper() != android.os.Looper.getMainLooper();
    }

    @NonNull
    @Override
    public Map<String, Object> handleHotReloading(@Nullable Bundle extras) {
        Map<String, Object> state = new HashMap<>();
        if (systemServer) {
            state.put("slx.system", SuperLyricSystemService.retire());
        } else {
            state.put("slx.apps", new HashMap<>(packages));
            state.put("slx.loaders", new HashMap<>(loaders));
        }
        return state;
    }

    @Override
    @SuppressWarnings("unchecked")
    public void handleHotReloaded(@NonNull HotReloadedParam param, @NonNull ClassLoader loader) {
        Map<String, Object> state = (Map<String, Object>) param.getSavedInstanceState();
        if (state.get("slx.system") instanceof Map<?, ?> system) {
            systemServer = true;
            new SuperLyricSystemService(BuildConfig.DEBUG).install(loader, this, (Map<String, Object>) system);
        } else {
            Map<String, ClassLoader> saved = (Map<String, ClassLoader>) state.get("slx.loaders");
            Map<String, ApplicationInfo> apps = (Map<String, ApplicationInfo>) state.get("slx.apps");
            apps.forEach((pkg, info) -> loadPlugins(pkg, info, saved.get(pkg)));
        }
    }

    private static int readRemoteLogLevel() {
        SharedPreferences prefs = safeRemotePrefs();
        int idx = prefs != null ? prefs.getInt(SlxPrefs.KEY_LOG_LEVEL, 0) : 0;
        return mapLogLevel(idx);
    }

    public static int mapLogLevel(int index) {
        return SlxPrefs.mapLogLevel(index);
    }

    private static SharedPreferences safeRemotePrefs() {
        try {
            return PrefsTool.prefs(SlxPrefs.PREFS_NAME);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
