package dev.probe.sysuiprobe;

import android.os.Build;

import java.io.File;
import java.io.FileWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

import dalvik.system.DexFile;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Read-only probe: hooks nothing. When SystemUI loads, it writes
 *   /data/data/com.android.systemui/cache/probe_classes.txt  (filtered class names)
 *   /data/data/com.android.systemui/cache/probe_dump.txt     (fields/methods of key classes)
 */
public class Probe implements IXposedHookLoadPackage {

    private static final String TAG = "[SysUIProbe] ";
    private static final String TARGET = "com.android.systemui";
    private static final String SYSUI_APK = "/system_ext/priv-app/SystemUI/SystemUI.apk";
    private static final String[] FALLBACK_DIRS = {
            "/data/local/tmp/",
            "/sdcard/Download/",
    };
    private static final String[] KEY_CLASSES = {
            "KeyguardMediaViewModel", "MediaCarouselSection"
    };

    private static final String[] FIXED = {
            "com.android.systemui.keyguard.ui.viewmodel.KeyguardMediaViewModel",
            "com.android.systemui.keyguard.ui.composable.section.MediaCarouselSection",
            "com.android.systemui.media.controls.ui.controller.MediaCarouselController",
            "com.android.systemui.media.controls.ui.controller.MediaHierarchyManager",
            "com.android.systemui.media.controls.ui.controller.MediaViewController",
            "com.android.systemui.media.controls.ui.controller.MediaControlPanel",
            "com.android.systemui.media.controls.ui.composable.MediaCarouselKt",
            "com.android.systemui.media.controls.ui.viewmodel.MediaCarouselViewModel",
            "com.oplus.media.MediaCarouselControllerExImp",
            "com.oplus.systemui.qs.media.OplusQsMediaCarouselController",
            "com.oplus.systemui.media.controls.ui.OplusMediaCarouselView",
    };

    private static final String[] DUMP_KEYWORDS = {
            "KeyguardMediaViewModel", "MediaCarouselSection", "Shortcut",
            "QuickAffordance", "BottomArea", "LockscreenContent", "KeyguardRootView",
            "AmbientIndicationSection"
    };

    private static boolean started = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!TARGET.equals(lp.packageName)) return;
        synchronized (Probe.class) {
            if (started) return;
            started = true;
        }
        final ClassLoader cl = lp.classLoader;
        Thread t = new Thread(() -> {
            try {
                run(cl);
            } catch (Throwable e) {
                XposedBridge.log(TAG + "failed: " + e);
            }
        }, "sysui-probe");
        t.start();
    }

    private static void run(ClassLoader cl) throws Exception {
        XposedBridge.log(TAG + "start, sdk=" + Build.VERSION.SDK_INT + " display=" + Build.DISPLAY);

        List<String> all = listClasses();
        List<String> filtered = new ArrayList<>();
        for (String n : all) {
            if (isInteresting(n)) filtered.add(n);
        }
        Collections.sort(filtered);

        StringBuilder cls = new StringBuilder();
        cls.append("sdk=").append(Build.VERSION.SDK_INT)
                .append(" display=").append(Build.DISPLAY).append('\n');
        cls.append("total classes scanned=").append(all.size())
                .append(" filtered=").append(filtered.size()).append('\n');
        for (String n : filtered) cls.append(n).append('\n');
        write("probe_classes.txt", cls.toString());

        List<String> targets = new ArrayList<>();
        Collections.addAll(targets, FIXED);
        for (String n : filtered) {
            if (n.indexOf('$') >= 0) continue;
            String simple = n.substring(n.lastIndexOf('.') + 1);
            for (String k : DUMP_KEYWORDS) {
                if (simple.contains(k) && !targets.contains(n)) {
                    targets.add(n);
                    break;
                }
            }
            if (targets.size() >= 80) break;
        }

        StringBuilder dump = new StringBuilder();
        for (String t : targets) dump(dump, cl, t);
        write("probe_dump.txt", dump.toString());

        // Compact summary straight into the framework log (readable in Vector > Logs)
        StringBuilder key = new StringBuilder();
        for (String t : targets) {
            String simple = t.substring(t.lastIndexOf('.') + 1);
            for (String k : KEY_CLASSES) {
                if (simple.equals(k)) dump(key, cl, t);
            }
        }
        key.append("\n=== SHORTCUT/AFFORDANCE/BOTTOM CLASS NAMES\n");
        for (String n : filtered) {
            String l = n.toLowerCase(Locale.ROOT);
            if (n.indexOf('$') < 0 && (l.contains("shortcut") || l.contains("affordance")
                    || l.contains("bottomarea"))) {
                key.append(n).append('\n');
            }
        }
        logChunks(key.toString());
        XposedBridge.log(TAG + "done, classes=" + filtered.size() + ", dumped=" + targets.size());
    }

    private static List<String> listClasses() {
        List<String> out = new ArrayList<>();
        try {
            DexFile df = new DexFile(SYSUI_APK);
            try {
                Enumeration<String> e = df.entries();
                while (e.hasMoreElements()) out.add(e.nextElement());
            } finally {
                df.close();
            }
        } catch (Throwable e) {
            XposedBridge.log(TAG + "DexFile scan failed: " + e);
        }
        return out;
    }

    private static boolean isInteresting(String n) {
        if (n.contains("ExternalSyntheticLambda") || n.contains("$Lambda")
                || n.contains("ComposableSingletons") || n.contains("$$inlined")) {
            return false;
        }
        String l = n.toLowerCase(Locale.ROOT);
        boolean kg = l.contains("keyguard") || l.contains("lockscreen");
        boolean media = l.contains("media");
        boolean shortcut = l.contains("shortcut") || l.contains("affordance")
                || l.contains("bottomarea") || l.contains("lockicon");
        if (media && (kg || l.contains("carousel") || l.contains("oplus"))) return true;
        return kg && shortcut;
    }

    private static void dump(StringBuilder sb, ClassLoader cl, String name) {
        sb.append("\n=== ").append(name).append('\n');
        try {
            Class<?> c = Class.forName(name, false, cl);
            sb.append("super: ").append(c.getSuperclass()).append('\n');
            for (Class<?> i : c.getInterfaces()) {
                sb.append("implements: ").append(i.getName()).append('\n');
            }
            List<String> lines = new ArrayList<>();
            for (Field f : c.getDeclaredFields()) lines.add("F " + f);
            for (Constructor<?> k : c.getDeclaredConstructors()) lines.add("C " + k);
            for (Method m : c.getDeclaredMethods()) {
                String n = m.getName();
                if (n.startsWith("access$") || n.contains("lambda$")) continue;
                lines.add("M " + m);
            }
            Collections.sort(lines);
            for (String s : lines) sb.append(s).append('\n');
        } catch (Throwable e) {
            sb.append("ERR ").append(e).append('\n');
        }
    }

    private static void logChunks(String text) {
        final int max = 3000;
        int n = 0;
        for (int i = 0; i < text.length(); i += max) {
            XposedBridge.log(TAG + "KEY[" + (n++) + "]\n"
                    + text.substring(i, Math.min(text.length(), i + max)));
        }
    }

    private static File findCacheDir() {
        for (int i = 0; i < 20; i++) {
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                Object app = at.getMethod("currentApplication").invoke(null);
                if (app instanceof android.content.Context) {
                    File d = ((android.content.Context) app).getCacheDir();
                    if (d != null) return d;
                }
            } catch (Throwable ignored) {
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                break;
            }
        }
        return null;
    }

    private static void write(String file, String content) {
        List<File> dirs = new ArrayList<>();
        File cache = findCacheDir();
        if (cache != null) dirs.add(cache);
        for (String d : FALLBACK_DIRS) dirs.add(new File(d));
        for (File dir : dirs) {
            try {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File out = new File(dir, file);
                try (FileWriter w = new FileWriter(out, false)) {
                    w.write(content);
                }
                XposedBridge.log(TAG + "wrote " + out.getAbsolutePath());
            } catch (Throwable e) {
                XposedBridge.log(TAG + "write failed " + dir + file + ": " + e);
            }
        }
    }
}
