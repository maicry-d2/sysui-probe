package dev.probe.sysuiprobe;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import de.robv.android.xposed.XposedBridge;

/**
 * The pill: a small view added to the keyguard bottom area, in the row of the flashlight and
 * camera shortcuts. The "N notifications" capsule is nudged up above it. When the capsule
 * disappears (the user tapped it and the notification list opened), the pill hides and the
 * stock media card comes back at the top. Main thread only.
 */
final class Pill {

    private static Pill current;

    private final Context ctx;
    private final ViewGroup root;
    private final LinearLayout pill;
    private final TextView title;
    private final ImageView playBtn;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final MediaSessionManager msm;

    private MediaController controller;
    private int lastMaxTitle = -1;
    private boolean ready = false;
    private boolean loggedReady = false;
    private String lastPickLog = "";

    // notification capsule tracking
    private View capsule;
    private boolean seenCapsule = false;
    private boolean lastCapsuleVisible = false;
    /** True while the notification list is open (capsule was seen, now gone). */
    private boolean autoExpanded = false;
    private float capsuleBaseTy = 0f;
    private boolean capsuleShifted = false;

    private final MediaController.Callback controllerCb = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            refresh();
        }

        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            updateUi();
        }

        @Override
        public void onSessionDestroyed() {
            refresh();
        }
    };

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsCb =
            new MediaSessionManager.OnActiveSessionsChangedListener() {
                @Override
                public void onActiveSessionsChanged(List<MediaController> controllers) {
                    refresh();
                }
            };

    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            XposedBridge.log(MediaPillModule.TAG + "screen event: " + intent.getAction()
                    + " (pillShown=" + MediaPillModule.pillShown + ")");
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                startWakeWindow("SCREEN_ON");
                MediaPillModule.applyMode();
                return;
            }
            seenCapsule = false;
            lastCapsuleVisible = false;
            autoExpanded = false;
            MediaPillModule.listOpen = false;
            MediaPillModule.expanded = false;
            updateUi();
            MediaPillModule.applyMode();
        }
    };

    private final ViewTreeObserver.OnPreDrawListener preDraw = () -> {
        try {
            checkCapsule();
        } catch (Throwable t) {
            XposedBridge.log(MediaPillModule.TAG + "preDraw error: " + t);
        }
        return true;
    };

    static void install(ViewGroup root, View start, View end) {
        if (current != null) current.destroy(true);
        current = new Pill(root);
    }

    private Pill(ViewGroup root) {
        this.root = root;
        this.ctx = root.getContext();

        pill = new LinearLayout(ctx);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(16), 0, dp(6), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x80000000);
        bg.setCornerRadius(dp(24));
        pill.setBackground(bg);
        pill.setElevation(dp(2));
        pill.setVisibility(View.GONE);

        title = new TextView(ctx);
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        pill.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        playBtn = new ImageView(ctx);
        playBtn.setColorFilter(Color.WHITE);
        playBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(40), dp(40));
        plp.leftMargin = dp(6);
        pill.addView(playBtn, plp);

        // Tapping the pill itself still toggles the stock card manually.
        pill.setOnClickListener(v -> {
            MediaPillModule.expanded = !MediaPillModule.expanded;
            applyExpandedLook();
            MediaPillModule.applyMode();
        });
        playBtn.setOnClickListener(v -> {
            MediaController c = controller;
            if (c == null) return;
            PlaybackState s = c.getPlaybackState();
            if (s != null && s.getState() == PlaybackState.STATE_PLAYING) {
                c.getTransportControls().pause();
            } else {
                c.getTransportControls().play();
            }
        });

        View.OnLayoutChangeListener ll = (v, l, t, r, b, ol, ot, or2, ob) -> reposition();
        root.addOnLayoutChangeListener(ll);
        pill.addOnLayoutChangeListener(ll);

        root.addView(pill, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        pill.bringToFront();

        root.getViewTreeObserver().addOnPreDrawListener(preDraw);

        msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
        try {
            if (msm != null) {
                msm.addOnActiveSessionsChangedListener(sessionsCb, (ComponentName) null, main);
            }
        } catch (Throwable t) {
            XposedBridge.log(MediaPillModule.TAG + "session listener failed: " + t);
        }
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            f.addAction(Intent.ACTION_SCREEN_ON);
            ctx.registerReceiver(screenOff, f, Context.RECEIVER_NOT_EXPORTED);
        } catch (Throwable t) {
            XposedBridge.log(MediaPillModule.TAG + "screen-off receiver failed: " + t);
        }

        XposedBridge.log(MediaPillModule.TAG + "pill installed");
        refresh();
        main.postDelayed(() -> describe("3s after install"), 3000);
    }

    private void destroy(boolean replacing) {
        try {
            if (controller != null) controller.unregisterCallback(controllerCb);
            if (msm != null) msm.removeOnActiveSessionsChangedListener(sessionsCb);
            ctx.unregisterReceiver(screenOff);
        } catch (Throwable ignored) {
        }
        try {
            if (root.getViewTreeObserver().isAlive()) {
                root.getViewTreeObserver().removeOnPreDrawListener(preDraw);
            }
        } catch (Throwable ignored) {
        }
        restoreCapsule();
        try {
            root.removeView(pill);
        } catch (Throwable ignored) {
        }
        XposedBridge.log(MediaPillModule.TAG + "pill destroyed (replacing=" + replacing + ")");
        if (!replacing) {
            MediaPillModule.pillShown = false;
            MediaPillModule.applyMode();
        }
    }

    // ---- media sessions ----------------------------------------------------------------

    private MediaController pick() {
        try {
            if (msm == null) return null;
            List<MediaController> list = msm.getActiveSessions((ComponentName) null);
            StringBuilder lg = new StringBuilder("sessions=" + list.size());
            for (MediaController mc : list) {
                PlaybackState ps = mc.getPlaybackState();
                lg.append(' ').append(mc.getPackageName()).append(':')
                        .append(ps == null ? "nostate" : String.valueOf(ps.getState()))
                        .append(mc.getMetadata() == null ? "/nometa" : "/meta");
            }
            if (!lg.toString().equals(lastPickLog)) {
                lastPickLog = lg.toString();
                XposedBridge.log(MediaPillModule.TAG + lastPickLog);
            }
            MediaController paused = null;
            MediaController noState = null;
            for (MediaController c : list) {
                PlaybackState s = c.getPlaybackState();
                if (s == null) {
                    // Some apps (e.g. a browser tab) report no state; still show them if they
                    // have metadata, otherwise the stock card would never be replaced.
                    if (noState == null && c.getMetadata() != null) noState = c;
                    continue;
                }
                int st = s.getState();
                if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING) {
                    return c;
                }
                if (paused == null && st == PlaybackState.STATE_PAUSED) paused = c;
            }
            return paused != null ? paused : noState;
        } catch (Throwable t) {
            XposedBridge.log(MediaPillModule.TAG + "getActiveSessions failed: " + t);
            return null;
        }
    }

    private void refresh() {
        MediaController c = pick();
        boolean same = (c == null && controller == null)
                || (c != null && controller != null
                && c.getSessionToken().equals(controller.getSessionToken()));
        if (!same) {
            if (controller != null) controller.unregisterCallback(controllerCb);
            controller = c;
            if (c != null) c.registerCallback(controllerCb, main);
        }
        updateUi();
    }

    private void updateUi() {
        MediaController c = controller;
        if (c != null) {
            MediaMetadata md = c.getMetadata();
            CharSequence t = md != null ? md.getText(MediaMetadata.METADATA_KEY_TITLE) : null;
            CharSequence a = md != null ? md.getText(MediaMetadata.METADATA_KEY_ARTIST) : null;
            String label = (t != null && t.length() > 0) ? t.toString() : "Media";
            if (a != null && a.length() > 0) label += " \u00B7 " + a;
            title.setText(label);
            PlaybackState s = c.getPlaybackState();
            boolean playing = s != null && s.getState() == PlaybackState.STATE_PLAYING;
            playBtn.setImageResource(playing
                    ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play);
        }
        boolean show = c != null && !autoExpanded;
        pill.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) {
            ready = false;
            restoreCapsule();
        }
        applyExpandedLook();
        reposition();
        publish();
    }

    /**
     * pillShown = media active, notification list closed, and the pill has been laid out.
     * Once true it stays true through layout hiccups (e.g. the bottom area being re-laid out
     * on wake), so the stock card does not flash back.
     */
    private void publish() {
        boolean laidOut = ready && pill.getVisibility() == View.VISIBLE && pill.getWidth() > 0;
        boolean now = controller != null && !autoExpanded
                && (laidOut || MediaPillModule.pillShown);
        if (now != MediaPillModule.pillShown) {
            XposedBridge.log(MediaPillModule.TAG + "pillShown -> " + now
                    + " (ready=" + ready + " vis=" + pill.getVisibility()
                    + " w=" + pill.getWidth() + " ctrl=" + (controller != null)
                    + " auto=" + autoExpanded + ")");
            MediaPillModule.pillShown = now;
            MediaPillModule.applyMode();
        }
    }

    private void applyExpandedLook() {
        pill.setAlpha(MediaPillModule.expanded ? 0.7f : 1f);
    }

    // ---- notification capsule ----------------------------------------------------------

    private View findCapsule() {
        if (capsule != null) return capsule;
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            if ("keyguard_notification_capsule_view".equals(idName(c))) {
                capsule = c;
                break;
            }
        }
        return capsule;
    }

    private static boolean capsuleVisible(View cap) {
        return cap != null && cap.getVisibility() == View.VISIBLE && cap.getHeight() > 0;
    }

    private boolean frameHidden = false;

    // wake window: right after the screen turns on, other media views may still be showing
    private long wakeUntil = 0;
    private final ArrayList<View> wakeHidden = new ArrayList<>();

    /**
     * Pill mode: keep the stock card invisible every frame, right before drawing, so it never
     * shows while the system is still moving it away (e.g. when the screen turns on).
     */
    private void enforceCard() {
        boolean pillMode = MediaPillModule.pillShown && !MediaPillModule.expanded;
        if (pillMode && SystemClock.uptimeMillis() < wakeUntil) {
            hideMediaViews();
        } else if (!wakeHidden.isEmpty()) {
            restoreMediaViews();
        }
        ViewGroup f = MediaPillModule.mediaFrame();
        if (f == null) return;
        boolean hide = MediaPillModule.pillShown && !MediaPillModule.expanded;
        if (hide) {
            if (f.getAlpha() != 0f) f.setAlpha(0f);
            frameHidden = true;
        } else if (frameHidden) {
            f.setAlpha(1f);
            frameHidden = false;
        }
    }

    /** Runs every frame: detects the notification list opening/closing. */
    private void checkCapsule() {
        enforceCard();
        View cap = findCapsule();
        boolean vis = capsuleVisible(cap);
        if (vis && !seenCapsule) startWakeWindow("first capsule after screen off");
        if (vis) seenCapsule = true;
        if (vis != lastCapsuleVisible) {
            lastCapsuleVisible = vis;
            XposedBridge.log(MediaPillModule.TAG + "capsule visible=" + vis
                    + (cap == null ? " (not found)" : " alpha=" + cap.getAlpha()));
        }
        boolean auto = seenCapsule && !vis;
        if (auto != autoExpanded) {
            autoExpanded = auto;
            MediaPillModule.listOpen = auto;
            PlaybackState ps = controller == null ? null : controller.getPlaybackState();
            XposedBridge.log(MediaPillModule.TAG + "notification list "
                    + (auto ? "opened" : "closed") + " -> stock media card "
                    + (auto ? "returns" : "hidden again")
                    + " (controller=" + (controller == null ? "none"
                    : controller.getPackageName()) + " state="
                    + (ps == null ? "nostate" : String.valueOf(ps.getState())) + ")");
            updateUi();
            // The system may still be switching lockscreen modes: re-apply a little later too.
            main.postDelayed(MediaPillModule::applyMode, 300);
            main.postDelayed(MediaPillModule::applyMode, 900);
        } else if (pill.getVisibility() == View.VISIBLE && ready) {
            shiftCapsule();
        }
    }

    // Layout-margin based shift (keeps the system's touch regions consistent with what is drawn).
    private int capBase = Integer.MIN_VALUE;
    private int capApplied = Integer.MIN_VALUE;
    private boolean capBottomMode = true;
    private boolean loggedCapLp = false;

    // ---- wake window helpers -----------------------------------------------------------

    private void startWakeWindow(String why) {
        long now = SystemClock.uptimeMillis();
        if (now < wakeUntil - 2000) return; // already started a moment ago
        wakeUntil = now + 2500;
        XposedBridge.log(MediaPillModule.TAG + "wake window start: " + why);
        for (int d : new int[]{0, 150, 400, 900, 1600}) {
            final int delay = d;
            main.postDelayed(() -> dumpMedia(why + " +" + delay + "ms"), d);
        }
    }

    private static boolean isWakeCandidate(View v) {
        String n = v.getClass().getName();
        return n.endsWith("OplusMediaCarouselView") || n.endsWith("AodMediaLayout")
                || n.endsWith("MediaContainerView");
    }

    private boolean loggedRootsFail = false;

    /** Root views of ALL windows in this process (SystemUI has several). */
    private List<View> allRoots(List<String> namesOut) {
        ArrayList<View> out = new ArrayList<>();
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = wmg.getMethod("getInstance").invoke(null);
            String[] names = (String[]) wmg.getMethod("getViewRootNames").invoke(inst);
            java.lang.reflect.Method gr = wmg.getMethod("getRootView", String.class);
            for (String n : names) {
                Object v = gr.invoke(inst, n);
                if (v instanceof View) {
                    out.add((View) v);
                    if (namesOut != null) namesOut.add(n);
                }
            }
        } catch (Throwable t) {
            if (!loggedRootsFail) {
                loggedRootsFail = true;
                XposedBridge.log(MediaPillModule.TAG + "WindowManagerGlobal roots failed: " + t);
            }
        }
        if (out.isEmpty()) {
            out.add(root.getRootView());
            if (namesOut != null) namesOut.add("(own window only)");
        }
        return out;
    }

    private void hideMediaViews() {
        int[] visited = {0};
        for (View r : allRoots(null)) hideWalk(r, visited);
    }

    private void hideWalk(View v, int[] visited) {
        if (v == null || ++visited[0] > 20000) return;
        if (isWakeCandidate(v) && v.getAlpha() != 0f) {
            if (!wakeHidden.contains(v)) wakeHidden.add(v);
            v.setAlpha(0f);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) hideWalk(g.getChildAt(i), visited);
        }
    }

    private void restoreMediaViews() {
        for (View v : wakeHidden) {
            try {
                v.setAlpha(1f);
            } catch (Throwable ignored) {
            }
        }
        wakeHidden.clear();
    }

    private void dumpMedia(String tag) {
        try {
            StringBuilder sb = new StringBuilder("media views ").append(tag)
                    .append(" (pillShown=").append(MediaPillModule.pillShown).append(")\n");
            ViewGroup f = MediaPillModule.mediaFrame();
            sb.append(" frame=").append(f == null ? "null" : f.getClass().getSimpleName()
                    + " vis=" + f.getVisibility() + " alpha=" + f.getAlpha() + " " + bounds(f)
                    + " shown=" + f.isShown()).append('\n');
            ArrayList<String> names = new ArrayList<>();
            List<View> roots = allRoots(names);
            for (int i = 0; i < roots.size(); i++) {
                View r = roots.get(i);
                sb.append(" WINDOW ").append(names.get(i)).append(" root=")
                        .append(r.getClass().getSimpleName()).append(" vis=")
                        .append(r.getVisibility()).append(" alpha=").append(r.getAlpha())
                        .append(' ').append(bounds(r)).append('\n');
                int[] st = {0, 0};
                collectMedia(r, sb, st);
            }
            XposedBridge.log(MediaPillModule.TAG + sb);
        } catch (Throwable t) {
            XposedBridge.log(MediaPillModule.TAG + "dumpMedia failed: " + t);
        }
    }

    /** Logs only top-level media containers (does not descend into a matched view). */
    private void collectMedia(View v, StringBuilder sb, int[] st) {
        if (v == null || ++st[0] > 20000 || st[1] >= 12) return;
        String cn = v.getClass().getName().toLowerCase(Locale.ROOT);
        String id = idName(v).toLowerCase(Locale.ROOT);
        if (cn.contains("media") || id.contains("media") || cn.contains("aod")) {
            st[1]++;
            sb.append("    ").append(v.getClass().getSimpleName()).append(" id=").append(idName(v))
                    .append(" vis=").append(v.getVisibility()).append(" shown=").append(v.isShown())
                    .append(" alpha=").append(v.getAlpha()).append(' ').append(bounds(v))
                    .append(" parent=").append(v.getParent() == null ? "null"
                            : v.getParent().getClass().getSimpleName()).append('\n');
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectMedia(g.getChildAt(i), sb, st);
        }
    }

    private void shiftCapsule() {
        View cap = findCapsule();
        if (!capsuleVisible(cap) || pill.getHeight() == 0) return;
        int[] r = new int[2];
        root.getLocationInWindow(r);
        int pillTopWin = (int) (r[1] + pill.getTop() + pill.getTranslationY());
        int targetBottom = pillTopWin - dp(6);

        ViewGroup.LayoutParams p = cap.getLayoutParams();
        if (p instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) p;
            int g = lp.gravity;
            int vg = (g == -1) ? Gravity.TOP : (g & Gravity.VERTICAL_GRAVITY_MASK);
            boolean bottom = vg == Gravity.BOTTOM;
            boolean top = vg == 0 || vg == Gravity.TOP;
            if (!loggedCapLp) {
                loggedCapLp = true;
                XposedBridge.log(MediaPillModule.TAG + "capsule lp: gravity=" + g
                        + " topMargin=" + lp.topMargin + " bottomMargin=" + lp.bottomMargin
                        + " bounds=" + bounds(cap));
            }
            if (bottom || top) {
                capBottomMode = bottom;
                int cur = bottom ? lp.bottomMargin : lp.topMargin;
                if (capApplied == Integer.MIN_VALUE || cur != capApplied) {
                    capBase = cur; // first time, or the system moved it: new base value
                }
                float capBottomNoShift = bottom
                        ? (r[1] + root.getHeight() - capBase)
                        : (r[1] + capBase + cap.getHeight());
                int need = (int) Math.max(0, capBottomNoShift - targetBottom);
                int want = bottom ? capBase + need : capBase - need;
                if (cur != want) {
                    if (bottom) lp.bottomMargin = want;
                    else lp.topMargin = want;
                    cap.setLayoutParams(lp);
                }
                capApplied = want;
                capsuleShifted = true;
                return;
            }
        }

        // Fallback: plain translation (touch regions may not follow).
        if (!capsuleShifted) capsuleBaseTy = cap.getTranslationY();
        float desired = targetBottom - (r[1] + cap.getBottom());
        if (desired > capsuleBaseTy) desired = capsuleBaseTy;
        if (Math.abs(cap.getTranslationY() - desired) > 0.5f) cap.setTranslationY(desired);
        capsuleShifted = true;
    }

    private void restoreCapsule() {
        try {
            if (capsule != null && capsuleShifted) {
                ViewGroup.LayoutParams p = capsule.getLayoutParams();
                if (capApplied != Integer.MIN_VALUE && p instanceof FrameLayout.LayoutParams) {
                    FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) p;
                    if (capBottomMode) lp.bottomMargin = capBase;
                    else lp.topMargin = capBase;
                    capsule.setLayoutParams(lp);
                } else {
                    capsule.setTranslationY(capsuleBaseTy);
                }
            }
        } catch (Throwable ignored) {
        }
        capsuleShifted = false;
        capApplied = Integer.MIN_VALUE;
        capBase = Integer.MIN_VALUE;
    }

    // ---- positioning -------------------------------------------------------------------

    /** Window Y of the center of the flashlight/camera row (from the real shortcut buttons). */
    private float shortcutRowCenterY(int rootTop, int rootHeight) {
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            if ("bottom_affordance_container".equals(idName(c)) && c instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) c;
                for (int k = 0; k < g.getChildCount(); k++) {
                    View b = g.getChildAt(k);
                    if (b.getVisibility() == View.VISIBLE && b.getHeight() > 0) {
                        int[] p = new int[2];
                        b.getLocationInWindow(p);
                        return p[1] + b.getHeight() / 2f - dp(8);
                    }
                }
            }
        }
        return rootTop + rootHeight - dp(48);
    }

    /** Center the pill horizontally, in the row of the flashlight and camera buttons. */
    private void reposition() {
        try {
            if (pill.getVisibility() != View.VISIBLE) return;
            int rw = root.getWidth();
            int rh = root.getHeight();
            if (rw == 0 || rh == 0) return;

            int[] r = new int[2];
            root.getLocationInWindow(r);

            int maxPill = Math.min(dp(260), (int) (rw * 0.56f));
            int maxTitle = maxPill - dp(16 + 6 + 6 + 40);
            if (maxTitle != lastMaxTitle) {
                lastMaxTitle = maxTitle;
                title.setMaxWidth(Math.max(dp(40), maxTitle));
            }

            int pw = pill.getWidth();
            int ph = pill.getHeight();
            if (pw == 0 || ph == 0) return;

            float centerX = r[0] + rw / 2f;
            float centerY = shortcutRowCenterY(r[1], rh);
            float tx = (centerX - pw / 2f) - r[0] - pill.getLeft();
            float ty = (centerY - ph / 2f) - r[1] - pill.getTop();
            if (Math.abs(pill.getTranslationX() - tx) > 0.5f) pill.setTranslationX(tx);
            if (Math.abs(pill.getTranslationY() - ty) > 0.5f) pill.setTranslationY(ty);
            ready = true;
            shiftCapsule();
            if (!loggedReady) {
                loggedReady = true;
                describe("first successful reposition");
            }
            publish();
        } catch (Throwable t) {
            XposedBridge.log(MediaPillModule.TAG + "reposition failed: " + t);
        }
    }

    // ---- diagnostics -------------------------------------------------------------------

    private static String bounds(View v) {
        int[] p = new int[2];
        v.getLocationInWindow(p);
        return "[" + p[0] + "," + p[1] + " " + v.getWidth() + "x" + v.getHeight() + "]";
    }

    private static String idName(View v) {
        try {
            return v.getId() == View.NO_ID ? "-" : v.getResources().getResourceEntryName(v.getId());
        } catch (Throwable t) {
            return "?";
        }
    }

    private void describe(String why) {
        try {
            StringBuilder sb = new StringBuilder(why).append('\n');
            sb.append("root bounds=").append(bounds(root)).append('\n');
            for (int i = 0; i < root.getChildCount(); i++) {
                View c = root.getChildAt(i);
                sb.append(" child[").append(i).append("] ").append(c.getClass().getSimpleName())
                        .append(" id=").append(idName(c))
                        .append(" vis=").append(c.getVisibility())
                        .append(" ").append(bounds(c));
                if (c == pill) {
                    sb.append(" <PILL tx=").append(pill.getTranslationX())
                            .append(" ty=").append(pill.getTranslationY()).append('>');
                }
                sb.append('\n');
            }
            XposedBridge.log(MediaPillModule.TAG + sb);
        } catch (Throwable t) {
            XposedBridge.log(MediaPillModule.TAG + "describe failed: " + t);
        }
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }
}
