package dev.probe.sysuiprobe;

import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Lockscreen media as a pill between the flashlight and camera shortcuts.
 *
 * Card hiding: MediaHierarchyManager.allowMediaPlayerOnLockScreen (the stock "show media on
 *   lock screen" switch) is forced to false while the pill is showing and not expanded,
 *   then updateDesiredLocation() makes the stock UI re-evaluate.
 * Pill: added to OplusKeyguardBottomAreaView, between the start/end shortcut buttons.
 *
 * Every hook body is wrapped in try/catch. Kill switch:  setprop debug.mediapill.off 1
 */
public class MediaPillModule implements IXposedHookLoadPackage {

    static final String TAG = "[MediaPill] ";
    private static final String TARGET = "com.android.systemui";

    /** True when the stock card should be shown instead of the pill. */
    static volatile boolean expanded = false;
    /** True only while the pill is installed, positioned and there is an active media session. */
    static volatile boolean pillShown = false;

    // MediaHierarchyManager location constants (QQS = 1, lockscreen = 2)
    private static final int LOCATION_QQS = 1;
    private static final int LOCATION_LOCKSCREEN = 2;

    /** True while the notification list is open (set by Pill). */
    static volatile boolean listOpen = false;

    private static String lastCalcLog = "";
    private static Method mgrFrame;

    private static Object mgr;
    private static Method mgrSet;
    private static Method mgrUpdate;
    private static Method mgrCancel;
    private static boolean origAllow = true;
    private static boolean selfSet = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!TARGET.equals(lp.packageName)) return;
        if (killed()) {
            XposedBridge.log(TAG + "kill switch on (debug.mediapill.off=1), not hooking");
            return;
        }
        final ClassLoader cl = lp.classLoader;
        try {
            hookHierarchy(cl);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hookHierarchy failed: " + t);
        }
        try {
            hookBottomArea(cl);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hookBottomArea failed: " + t);
        }
    }

    private static String prop(String name) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            return String.valueOf(sp.getMethod("get", String.class, String.class)
                    .invoke(null, name, "0"));
        } catch (Throwable t) {
            return "0";
        }
    }

    private static boolean killed() {
        return "1".equals(prop("debug.mediapill.off"));
    }

    private static void hookHierarchy(ClassLoader cl) throws Exception {
        Class<?> c = cl.loadClass("com.android.systemui.media.controls.ui.controller.MediaHierarchyManager");
        mgrSet = c.getDeclaredMethod("setAllowMediaPlayerOnLockScreen", boolean.class);
        mgrSet.setAccessible(true);
        try {
            mgrUpdate = c.getDeclaredMethod("updateDesiredLocation", boolean.class, boolean.class);
            mgrUpdate.setAccessible(true);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "updateDesiredLocation(boolean,boolean) not found: " + t);
        }

        try {
            mgrCancel = c.getDeclaredMethod("cancelAnimationAndApplyDesiredState");
            mgrCancel.setAccessible(true);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "cancelAnimationAndApplyDesiredState not found: " + t);
        }

        XC_MethodHook capture = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (mgr == null && param.thisObject != null) {
                    mgr = param.thisObject;
                    XposedBridge.log(TAG + "captured MediaHierarchyManager");
                }
            }
        };
        for (Constructor<?> k : c.getDeclaredConstructors()) {
            XposedBridge.hookMethod(k, capture);
        }
        if (mgrUpdate != null) XposedBridge.hookMethod(mgrUpdate, capture);

        // The system's own settings observer calls this setter; remember its value and
        // keep it false while the pill owns the lockscreen.
        XposedBridge.hookMethod(mgrSet, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (!selfSet) {
                        origAllow = ((Boolean) param.args[0]).booleanValue();
                        if (pillShown && !expanded) param.args[0] = Boolean.FALSE;
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "setter hook error: " + t);
                }
            }
        });
        // Whenever the system works out where the card should live (including right when the
        // screen turns on), answer "not on the lockscreen" while the pill owns it.
        try {
            Method calc = c.getDeclaredMethod("calculateLocation");
            calc.setAccessible(true);
            XposedBridge.hookMethod(calc, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object r = param.getResult();
                        int stock = (r instanceof Integer) ? ((Integer) r).intValue() : -1;
                        int out = stock;
                        if (pillShown && !expanded) {
                            // pill mode: card must not live on the lockscreen
                            if (stock == LOCATION_LOCKSCREEN) out = LOCATION_QQS;
                        } else if ((listOpen || expanded) && stock != -1
                                && stock != LOCATION_LOCKSCREEN) {
                            // list open / manually expanded: card belongs on the lockscreen
                            String st = fieldStr(param.thisObject, "statusbarState");
                            if ("1".equals(st) || "2".equals(st)) out = LOCATION_LOCKSCREEN;
                        }
                        if (out != stock) param.setResult(Integer.valueOf(out));
                        String line = "calc stock=" + stock + " returned=" + out
                                + " pillShown=" + pillShown + " expanded=" + expanded
                                + " listOpen=" + listOpen;
                        if (!line.equals(lastCalcLog)) {
                            lastCalcLog = line;
                            XposedBridge.log(TAG + line);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "calculateLocation hook error: " + t);
                    }
                }
            });
            XposedBridge.log(TAG + "hooked MediaHierarchyManager.calculateLocation");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "calculateLocation hook failed: " + t);
        }
        try {
            Method get = c.getDeclaredMethod("getAllowMediaPlayerOnLockScreen");
            XposedBridge.hookMethod(get, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (pillShown && !expanded) param.setResult(Boolean.FALSE);
                }
            });
        } catch (Throwable ignored) {
        }
        XposedBridge.log(TAG + "hooked MediaHierarchyManager");
    }

    /** The view that holds the media card (re-parented by the system between locations). */
    static ViewGroup mediaFrame() {
        try {
            Object m = mgr;
            if (m == null) return null;
            if (mgrFrame == null) {
                mgrFrame = m.getClass().getDeclaredMethod("getMediaFrame");
                mgrFrame.setAccessible(true);
            }
            return (ViewGroup) mgrFrame.invoke(m);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Re-evaluate whether the stock card should show. Call from the main thread. */
    static void applyMode() {
        final Object m = mgr;
        if (m == null || mgrSet == null) {
            XposedBridge.log(TAG + "applyMode: manager not captured yet");
            return;
        }
        try {
            boolean want = origAllow && !(pillShown && !expanded);
            selfSet = true;
            try {
                mgrSet.invoke(m, Boolean.valueOf(want));
            } finally {
                selfSet = false;
            }
            if (mgrUpdate != null) mgrUpdate.invoke(m, Boolean.TRUE, Boolean.TRUE);
            // Skip the move/fade animation so the card appears/disappears right away.
            if (mgrCancel != null && !"1".equals(prop("debug.mediapill.nocancel"))) {
                mgrCancel.invoke(m);
            }
            XposedBridge.log(TAG + "applyMode: allowOnLockscreen=" + want
                    + " (pillShown=" + pillShown + " expanded=" + expanded + ")"
                    + " mgr[desired=" + fieldStr(m, "desiredLocation")
                    + " attached=" + fieldStr(m, "currentAttachmentLocation")
                    + " allow=" + fieldStr(m, "allowMediaPlayerOnLockScreen") + "]");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "applyMode failed: " + t);
        }
    }

    private static String fieldStr(Object o, String name) {
        try {
            java.lang.reflect.Field f = o.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return String.valueOf(f.get(o));
        } catch (Throwable t) {
            return "?";
        }
    }

    private static void hookBottomArea(ClassLoader cl) throws Exception {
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
                    Pill.install(root, start, end);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "bind hook error: " + t);
                }
            }
        });
        try {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals("setNotificationCapsuleViewVisibility")) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            XposedBridge.log(TAG + "capsule visibility requested="
                                    + param.args[0]);
                        }
                    });
                    break;
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "capsule visibility hook failed: " + t);
        }
        XposedBridge.log(TAG + "hooked OplusKeyguardBottomAreaController.bindKeyguardBottomAreaView");
    }

    private static Object callNoArg(Object o, String name) throws Exception {
        Method m = o.getClass().getDeclaredMethod(name);
        m.setAccessible(true);
        return m.invoke(o);
    }
}
