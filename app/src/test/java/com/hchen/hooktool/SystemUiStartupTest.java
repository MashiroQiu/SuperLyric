/*
 * This file is part of HookTool.
 *
 * HookTool is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation; either version 2.1 of the License, or
 * (at your option) any later version.
 *
 * HookTool is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with HookTool. If not, see <https://www.gnu.org/licenses/lgpl-2.1>.
 *
 * Copyright (C) 2024–2026 HChenX
 */
package com.hchen.hooktool;

import android.app.Application;
import android.app.Instrumentation;

import com.hchen.hooktool.core.CoreTool;
import com.hchen.hooktool.hook.AbsHook;
import com.hchen.hooktool.log.XposedLog;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import io.github.libxposed.api.XposedModuleInterface;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class SystemUiStartupTest {
    @Test
    void installsSystemUiStartupEvenWhenPackageIsNotFirst() {
        ReloadModuleEntrance entrance = new ReloadModuleEntrance() {
            @Override public void initModuleConfig() { }
            @Override public String[] ignorePackages() { return new String[]{"android"}; }
        };
        XposedModuleInterface.ModuleLoadedParam loaded = mock(XposedModuleInterface.ModuleLoadedParam.class);
        when(loaded.getProcessName()).thenReturn("com.android.systemui");
        XposedModuleInterface.PackageLoadedParam ignored = mock(XposedModuleInterface.PackageLoadedParam.class);
        when(ignored.getPackageName()).thenReturn("android");
        XposedModuleInterface.PackageReadyParam systemUi = mock(XposedModuleInterface.PackageReadyParam.class);
        when(systemUi.getPackageName()).thenReturn("com.android.systemui");
        when(systemUi.isFirstPackage()).thenReturn(false);

        try (MockedStatic<CoreTool> hooks = mockStatic(CoreTool.class);
             MockedStatic<XposedLog> logs = mockStatic(XposedLog.class);
             MockedStatic<ModuleData> moduleData = mockStatic(ModuleData.class)) {
            entrance.onModuleLoaded(loaded);
            entrance.onPackageLoaded(ignored);
            entrance.onPackageReady(systemUi);
            hooks.verify(() -> CoreTool.hookMethod(eq(Instrumentation.class), eq("callApplicationOnCreate"),
                eq(Application.class), any(AbsHook.class)));
            logs.verify(() -> XposedLog.logI("SuperLyric-Lyricon", "Waiting for SystemUI Application.onCreate"));
            moduleData.verify(() -> ModuleData.setWrapper(entrance));
        }
    }
}
