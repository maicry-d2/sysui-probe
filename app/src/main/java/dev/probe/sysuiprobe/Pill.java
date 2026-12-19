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
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

import de.robv.android.xposed.XposedBridge;

/** The pill itself: a small view added to the keyguard bottom area. Main thread only. */
final class Pill {

    private static Pill current;

    private final Context ctx;
    private final ViewGroup root;
    private final View start;
    private final View end;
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
            if (MediaPillModule.expanded) {
                MediaPillModule.expanded = false;
                MediaPillModule.applyMode();
                applyExpandedLook();
            }
        }
    };

    static void install(ViewGroup root, View start, View end) {
        if (current != null) current.destroy();
        current = new Pill(root, start, end);
    }

    private Pill(ViewGroup root, View start, View end) {
        this.root = root;
        this.start = start;
        this.end = end;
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

        pill.setOnClickListener(v -> {
            MediaPillModule.expanded = !MediaPillModule.expanded;
            MediaPillModule.applyMode();
            applyExpandedLook();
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
        start.addOnLayoutChangeListener(ll);
        end.addOnLayoutChangeListener(ll);
        pill.addOnLayoutChangeListener(ll);

        root.addView(pill, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        pill.bringToFront();

        msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
        try {
            if (msm != null) {
                msm.addOnActiveSessionsChangedListener(sessionsCb, (ComponentName) null, main);
            }
        } catch (Throwable t) {
            XposedBridge.log(MediaPillModule.TAG + "session listener failed: " + t);
        }
        try {
            ctx.registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF),
                    Context.RECEIVER_NOT_EXPORTED);
        } catch (Throwable t) {
            XposedBridge.log(MediaPillModule.TAG + "screen-off receiver failed: " + t);
        }

        XposedBridge.log(MediaPillModule.TAG + "pill installed");
        refresh();
        main.postDelayed(() -> describe("3s after install"), 3000);
    }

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

    private static void dumpTree(ViewGroup g, int depth, StringBuilder sb) {
        if (depth > 4) return;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            for (int k = 0; k < depth; k++) sb.append("  ");
            sb.append(c.getClass().getName()).append(" id=").append(idName(c))
                    .append(" vis=").append(c.getVisibility()).append(' ')
                    .append(bounds(c)).append('\n');
            if (c instanceof ViewGroup) dumpTree((ViewGroup) c, depth + 1, sb);
        }
    }

    /** Dump the bottom-area view tree so we can see where everything really is. */
    private void describe(String why) {
        try {
            StringBuilder sb = new StringBuilder(why).append('\n');
            sb.append("root chain:");
            for (Class<?> k = root.getClass(); k != null; k = k.getSuperclass()) {
                sb.append(' ').append(k.getName());
            }
            sb.append('\n');
            ViewGroup.LayoutParams rlp = root.getLayoutParams();
            sb.append("root lp=").append(rlp == null ? "null" : rlp.getClass().getName())
                    .append(" bounds=").append(bounds(root))
                    .append(" parent=").append(root.getParent() == null ? "null"
                            : root.getParent().getClass().getName()).append('\n');
            sb.append("start=").append(bounds(start)).append(" end=").append(bounds(end)).append('\n');
            for (int i = 0; i < root.getChildCount(); i++) {
                View c = root.getChildAt(i);
                sb.append(" child[").append(i).append("] ").append(c.getClass().getName())
                        .append(" id=").append(idName(c))
                        .append(" vis=").append(c.getVisibility())
                        .append(" ").append(bounds(c));
                if (c == pill) {
                    sb.append(" <PILL tx=").append(pill.getTranslationX())
                            .append(" ty=").append(pill.getTranslationY())
                            .append(" alpha=").append(pill.getAlpha()).append('>');
                }
                sb.append('\n');
            }
            for (int i = 0; i < root.getChildCount(); i++) {
                View c = root.getChildAt(i);
                if ("bottom_affordance_container".equals(idName(c)) && c instanceof ViewGroup) {
                    sb.append("bottom_affordance_container subtree:\n");
                    dumpTree((ViewGroup) c, 1, sb);
                }
            }
            XposedBridge.log(MediaPillModule.TAG + sb);
        } catch (Throwable t) {
            XposedBridge.log(MediaPillModule.TAG + "describe failed: " + t);
        }
    }

    private void destroy() {
        try {
            if (controller != null) controller.unregisterCallback(controllerCb);
            if (msm != null) msm.removeOnActiveSessionsChangedListener(sessionsCb);
            ctx.unregisterReceiver(screenOff);
        } catch (Throwable ignored) {
        }
        try {
            root.removeView(pill);
        } catch (Throwable ignored) {
        }
        MediaPillModule.pillShown = false;
        MediaPillModule.applyMode();
    }

    private MediaController pick() {
        try {
            if (msm == null) return null;
            List<MediaController> list = msm.getActiveSessions((ComponentName) null);
            StringBuilder lg = new StringBuilder("sessions=" + list.size());
            for (MediaController mc : list) {
                PlaybackState ps = mc.getPlaybackState();
                lg.append(' ').append(mc.getPackageName()).append(':')
                        .append(ps == null ? "nostate" : String.valueOf(ps.getState()));
            }
            if (!lg.toString().equals(lastPickLog)) {
                lastPickLog = lg.toString();
                XposedBridge.log(MediaPillModule.TAG + lastPickLog);
            }
            MediaController paused = null;
            for (MediaController c : list) {
                PlaybackState s = c.getPlaybackState();
                if (s == null) continue;
                int st = s.getState();
                if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING) {
                    return c;
                }
                if (paused == null && st == PlaybackState.STATE_PAUSED) paused = c;
            }
            return paused;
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
        boolean show = c != null;
        if (show) {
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
        pill.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) ready = false;
        applyExpandedLook();
        reposition();
        publish();
    }

    /** pillShown = media active AND pill actually laid out and positioned. */
    private void publish() {
        boolean now = controller != null && ready && pill.getWidth() > 0;
        if (now != MediaPillModule.pillShown) {
            MediaPillModule.pillShown = now;
            MediaPillModule.applyMode();
        }
    }

    private void applyExpandedLook() {
        pill.setAlpha(MediaPillModule.expanded ? 0.7f : 1f);
    }

    /** Center the pill in the gap between the start and end shortcut buttons. */
    private View capsule;

    /** The "N notifications" capsule at the bottom center (may be missing or hidden). */
    private View findCapsule() {
        if (capsule != null) return capsule;
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            if ("keyguard_notification_capsule_view".equals(idName(c))) {
                capsule = c;
                capsule.addOnLayoutChangeListener(
                        (v, l, t, r, b, ol, ot, or2, ob) -> reposition());
                break;
            }
        }
        return capsule;
    }

    /**
     * Horizontally centered on the screen (between the flashlight and camera buttons),
     * sitting just above the notification capsule, or near the bottom if there is none.
     * The old start/end buttons are hidden 0x0 views on this ROM, so they are not used.
     */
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

            View cap = findCapsule();
            int bottomWin;
            if (cap != null && cap.getVisibility() == View.VISIBLE && cap.getHeight() > 0) {
                int[] c = new int[2];
                cap.getLocationInWindow(c);
                bottomWin = c[1] - dp(8);
            } else {
                bottomWin = r[1] + rh - dp(150);
            }
            float centerX = r[0] + rw / 2f;
            float tx = (centerX - pw / 2f) - r[0] - pill.getLeft();
            float ty = (bottomWin - ph) - r[1] - pill.getTop();
            if (Math.abs(pill.getTranslationX() - tx) > 0.5f) pill.setTranslationX(tx);
            if (Math.abs(pill.getTranslationY() - ty) > 0.5f) pill.setTranslationY(ty);
            ready = true;
            if (!loggedReady) {
                loggedReady = true;
                describe("first successful reposition");
            }
            publish();
        } catch (Throwable t) {
            XposedBridge.log(MediaPillModule.TAG + "reposition failed: " + t);
        }
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }
}
