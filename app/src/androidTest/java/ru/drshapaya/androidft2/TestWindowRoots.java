package ru.drshapaya.androidft2;

import android.os.Build;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Provides dialog roots on the platform runner, including Android 7. */
final class TestWindowRoots {
    private TestWindowRoots() {}

    static List<View> views() {
        if (Build.VERSION.SDK_INT >= 29) return android.view.inspector.WindowInspector.getGlobalWindowViews();
        try {
            Class<?> type = Class.forName("android.view.WindowManagerGlobal");
            Method instance = type.getDeclaredMethod("getInstance");
            instance.setAccessible(true);
            Object manager = instance.invoke(null);
            Field lock = type.getDeclaredField("mLock");
            lock.setAccessible(true);
            Field views = type.getDeclaredField("mViews");
            views.setAccessible(true);
            synchronized (lock.get(manager)) {
                List<?> source = (List<?>) views.get(manager);
                List<View> result = new ArrayList<>();
                for (Object value : source) {
                    if (!(value instanceof View)) continue;
                    View view = (View) value;
                    android.view.ViewGroup.LayoutParams params = view.getLayoutParams();
                    // Before Android 11 a toast can be an application-owned
                    // window. It must not be mistaken for the active dialog.
                    if (params instanceof android.view.WindowManager.LayoutParams
                        && ((android.view.WindowManager.LayoutParams) params).type
                            == android.view.WindowManager.LayoutParams.TYPE_TOAST) continue;
                    result.add(view);
                }
                return result;
            }
        } catch (Exception error) {
            throw new AssertionError("Cannot inspect test windows on this Android version", error);
        }
    }

    static void pressBack(android.app.Instrumentation instrumentation) {
        try {
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
        } catch (SecurityException systemWindow) {
            // The Android 7 chooser belongs to another package. UI automation
            // has the shell privileges needed to dismiss that test window.
            try (java.io.InputStream shell = new android.os.ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.getUiAutomation().executeShellCommand("input keyevent 4"))) {
                while (shell.read() != -1) { }
            } catch (java.io.IOException error) {
                throw new AssertionError("Cannot dismiss system test window", error);
            }
        }
    }
}
