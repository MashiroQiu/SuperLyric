package com.hchen.superlyric.reload;

import android.os.IBinder;

import com.hchen.superlyricapi.internal.BinderHub;

import java.util.concurrent.ExecutorService;

/** The pinned SuperLyricApi 4.0 background executor has no public retirement method. */
public final class SdkWorkers {
    private SdkWorkers() {}
    public static void close() {
        resetTransport();
        try {
            Class<?> background = Class.forName("com.hchen.superlyricapi.internal.Background");
            java.lang.reflect.Field field = background.getDeclaredField("executor");
            field.setAccessible(true);
            ReloadResources.stop((ExecutorService) field.get(null));
        } catch (ReflectiveOperationException error) { throw new IllegalStateException("SDK worker retirement failed", error); }
    }
    public static void resetTransport() {
        BinderHub.INSTANCE.reset();
    }
    public static boolean recoverTransport(IBinder endpoint) {
        return BinderHub.INSTANCE.recoverV4(endpoint);
    }
}
