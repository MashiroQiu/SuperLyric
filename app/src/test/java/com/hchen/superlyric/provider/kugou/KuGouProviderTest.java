/*
 * This file is part of SuperLyric.
 *
 * SuperLyric is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (C) 2025-2026 HChenX
 */
package com.hchen.superlyric.provider.kugou;

import android.app.Application;

import com.hchen.superlyric.provider.base.LyricPlan;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mockStatic;

class KuGouProviderTest {
    @Test
    void missingCallbackFallsBackOnlyInThePlaybackProcess() {
        try (MockedStatic<Application> app = mockStatic(Application.class)) {
            app.when(Application::getProcessName).thenReturn("com.kugou.android:support");
            assertApiOnly(new KuGouProvider().createLyricPlan());
            app.when(Application::getProcessName).thenReturn("com.kugou.android.lite.support");
            assertApiOnly(new KuGouLiteProvider().createLyricPlan());
            app.when(Application::getProcessName).thenReturn("com.kugou.android.lite");
            assertNull(new KuGouLiteProvider().createLyricPlan().getGeneric());
        }
    }

    @Test
    void nativePathNeverRacesAnOnlineSearch() {
        try (MockedStatic<KuGouAnchors> anchors = mockStatic(KuGouAnchors.class)) {
            anchors.when(KuGouAnchors::getNeedsApiFallback).thenReturn(false);
            LyricPlan plan = new KuGouProvider().createLyricPlan();
            assertInstanceOf(KuGouHookSource.class, plan.getNative());
            assertNull(plan.getGeneric());
        }
    }

    private static void assertApiOnly(LyricPlan plan) {
        assertNull(plan.getNative());
        assertInstanceOf(KuGouApiSource.class, plan.getGeneric());
    }
}
