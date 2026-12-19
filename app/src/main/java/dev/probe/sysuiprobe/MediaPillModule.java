package dev.probe.sysuiprobe;

import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Lockscreen media as a pill between the flashlight and camera shortcuts.
 *
 * Hook 1: KeyguardMediaViewModel.isMediaVisible() -> false while the pill is showing
 *         and the user has not expanded it, so the stock media card is hidden.
 * Hook 2: OplusKeyguardBottomAreaController.bindKeyguardBottomAreaView(...) -> adds the pill
 *         to the bottom area, positioned between the start/end shortcut buttons.
 *
 * Every hook body is wrapped in try/catch: if anything fails, the stock UI is left alone.
 * Kill switch (no reboot needed after SystemUI restart):  setprop debug.mediapill.off 1
 */
public class MediaPillModule implements IXposedHookLoadPackage {

    static final String TAG = "[MediaPill] ";
    private static final String TARGET = "com.android.systemui";

    /** True when the stock card should be shown instead of the pill. */
    static volatile boolean expanded = false;
    /** True only while the pill is installed AND there is an active media session. */
    static volatile boolean pillShown = false;

    // Compose "tick" state: read inside isMediaVisible() so Compose recomposes when we bump it.
    private static Object composeState;
    private static Method composeGet;
    private static Method composeSet;
    private static boolean composeTried = false;
    private static int tick = 0;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!TARGET.equals(lp.packageName)) return;
        if (killed()) {
            XposedBridge.log(TAG + "kill switch on (debug.mediapill.off=1), not hooking");
            return;
        }
        final ClassLoader cl = lp.classLoader;
        try {
            hookMediaVisible(cl);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hookMediaVisible failed: " + t);
        }
        try {
            hookBottomArea(cl);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hookBottomArea failed: " + t);
        }
    }

    private static boolean killed() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = sp.getMethod("get", String.class, String.class)
                    .invoke(null, "debug.mediapill.off", "0");
            return "1".equals(v);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void hookMediaVisible(final ClassLoader cl) throws Exception {
        Class<?> c = cl.loadClass("com.android.systemui.keyguard.ui.viewmodel.KeyguardMediaViewModel");
        Method m = c.getDeclaredMethod("isMediaVisible");
        XposedBridge.hookMethod(m, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    initCompose(cl);
                    readCompose();
                    if (pillShown && !expanded) param.setResult(Boolean.FALSE);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "isMediaVisible hook error: " + t);
                }
            }
        });
        XposedBridge.log(TAG + "hooked KeyguardMediaViewModel.isMediaVisible");
    }

    private static void hookBottomArea(final ClassLoader cl) throws Exception {
        Class<?> c = cl.loadClass("com.oplus.systemui.keyguard.OplusKeyguardBottomAreaController");
        Method bind = null;
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals("bindKeyguardBottomAreaView")) {
                bind = m;
                break;
            }
        }
        if (bind == null) {
            XposedBridge.log(TAG + "bindKeyguardBottomAreaView not found");
            return;
        }
        XposedBridge.hookMethod(bind, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    ViewGroup root = (ViewGroup) param.args[0];
                    Object ctrl = param.thisObject;
                    View start = (View) callNoArg(ctrl, "findStartButton");
                    View end = (View) callNoArg(ctrl, "findEndButton");
                    XposedBridge.log(TAG + "bind: root=" + root.getClass().getName()
                            + " start=" + (start == null ? "null" : start.getClass().getName())
                            + " end=" + (end == null ? "null" : end.getClass().getName()));
                    if (start == null || end == null) return;
                    initCompose(cl);
                    Pill.install(root, start, end);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "bind hook error: " + t);
                }
            }
        });
        XposedBridge.log(TAG + "hooked OplusKeyguardBottomAreaController.bindKeyguardBottomAreaView");
    }

    private static Object callNoArg(Object o, String name) throws Exception {
        Method m = o.getClass().getDeclaredMethod(name);
        m.setAccessible(true);
        return m.invoke(o);
    }

    // ---- Compose recomposition trigger -------------------------------------------------

    static synchronized void initCompose(ClassLoader cl) {
        if (composeTried) return;
        composeTried = true;
        try {
            Class<?> kt = cl.loadClass("androidx.compose.runtime.SnapshotStateKt");
            Class<?> policyC = cl.loadClass("androidx.compose.runtime.SnapshotMutationPolicy");
            Object policy = kt.getMethod("neverEqualPolicy").invoke(null);
            composeState = kt.getMethod("mutableStateOf", Object.class, policyC)
                    .invoke(null, Integer.valueOf(0), policy);
            composeGet = cl.loadClass("androidx.compose.runtime.State").getMethod("getValue");
            composeSet = cl.loadClass("androidx.compose.runtime.MutableState")
                    .getMethod("setValue", Object.class);
            XposedBridge.log(TAG + "compose tick state ready");
        } catch (Throwable t) {
            composeState = null;
            XposedBridge.log(TAG + "compose tick state unavailable: " + t);
        }
    }

    private static void readCompose() {
        try {
            if (composeState != null) composeGet.invoke(composeState);
        } catch (Throwable ignored) {
        }
    }

    /** Make Compose re-evaluate isMediaVisible(). Call from the main thread. */
    static void bumpCompose() {
        try {
            if (composeState != null) composeSet.invoke(composeState, Integer.valueOf(++tick));
        } catch (Throwable t) {
            XposedBridge.log(TAG + "bumpCompose failed: " + t);
        }
    }
}
