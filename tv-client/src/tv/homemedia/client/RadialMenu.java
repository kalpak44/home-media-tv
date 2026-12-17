package tv.homemedia.client;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * A ring of actions around a hub, opened by holding OK. The D-pad direction picks the action
 * on that side, OK runs it, Back closes. A destructive action asks for OK a second time.
 */
final class RadialMenu extends FrameLayout {

    static final class Option {
        final int key, icon;
        final String label;
        final boolean destructive;
        final Runnable action;
        View button;
        ImageView glyph;
        GradientDrawable bg;

        Option(int key, int icon, String label, boolean destructive, Runnable action) {
            this.key = key;
            this.icon = icon;
            this.label = label;
            this.destructive = destructive;
            this.action = action;
        }
    }

    private final List<Option> options = new ArrayList<>();
    private final FrameLayout ring;
    private final TextView hub;
    private final GradientDrawable hubBg;
    private final String hint, confirmText;
    private Option focused;
    private boolean confirming, closing;

    /** For layout tools only; the app always builds the ring with its texts. */
    RadialMenu(Context c) {
        this(c, "", "");
    }

    RadialMenu(Context c, String hint, String confirmText) {
        super(c);
        this.hint = hint;
        this.confirmText = confirmText;
        setBackgroundColor(0x8C000000);
        setClickable(true);

        ring = new FrameLayout(c);
        GradientDrawable ringBg = new GradientDrawable();
        ringBg.setShape(GradientDrawable.OVAL);
        ringBg.setColor(0xD91C1C1E);
        ringBg.setStroke(dp(1), 0x2EFFFFFF);
        ring.setBackground(ringBg);
        ring.setElevation(dp(24));
        ring.setClipChildren(false);
        addView(ring, new LayoutParams(dp(330), dp(330), Gravity.CENTER));

        hub = Ui.text(c, 12, "sans-serif-medium", Color.WHITE);
        hub.setGravity(Gravity.CENTER);
        hub.setPadding(dp(12), 0, dp(12), 0);
        hubBg = new GradientDrawable();
        hubBg.setShape(GradientDrawable.OVAL);
        hubBg.setColor(0x26FFFFFF);
        hub.setBackground(hubBg);
        hub.setText(hint);
        ring.addView(hub, new LayoutParams(dp(124), dp(124), Gravity.CENTER));
    }

    /** Adds an action on the side of `key` (KEYCODE_DPAD_LEFT, _RIGHT, _UP or _DOWN). */
    RadialMenu add(int key, int icon, String label, boolean destructive, Runnable action) {
        Option o = new Option(key, icon, label, destructive, action);
        FrameLayout b = new FrameLayout(getContext());
        o.bg = new GradientDrawable();
        o.bg.setShape(GradientDrawable.OVAL);
        o.bg.setColor(0x26FFFFFF);
        b.setBackground(o.bg);
        o.glyph = new ImageView(getContext());
        o.glyph.setImageResource(icon);
        o.glyph.setImageTintList(ColorStateList.valueOf(destructive ? Ui.RED : Color.WHITE));
        b.addView(o.glyph, new LayoutParams(dp(30), dp(30), Gravity.CENTER));
        ring.addView(b, new LayoutParams(dp(74), dp(74), Gravity.CENTER));
        o.button = b;
        options.add(o);
        return this;
    }

    /** Starts with the option on `key` highlighted, e.g. the choice already in force. */
    RadialMenu focus(int key) {
        for (Option o : options) if (o.key == key) { focused = o; refresh(); }
        return this;
    }

    void show(ViewGroup parent) {
        parent.addView(this, new LayoutParams(-1, -1));
        setAlpha(0f);
        animate().alpha(1f).setDuration(160).start();
        ring.setScaleX(0.7f);
        ring.setScaleY(0.7f);
        ring.animate().scaleX(1f).scaleY(1f).setInterpolator(new OvershootInterpolator(1.6f)).setDuration(320).start();
        // The actions fly out from the hub to their sides, one after another.
        int i = 0;
        for (Option o : options) {
            o.button.setAlpha(0f);
            o.button.animate().translationX(dx(o.key)).translationY(dy(o.key)).alpha(1f)
                    .setStartDelay(60 + i++ * 50L).setDuration(300)
                    .setInterpolator(new OvershootInterpolator(1.4f)).start();
        }
    }

    boolean showing() { return getParent() != null && !closing; }

    void dismiss(Runnable then) {
        if (closing) return;
        closing = true;
        ring.animate().scaleX(0.85f).scaleY(0.85f).setDuration(140).start();
        animate().alpha(0f).setDuration(140).withEndAction(() -> {
            if (getParent() != null) ((ViewGroup) getParent()).removeView(this);
            if (then != null) then.run();
        }).start();
    }

    /** All keys come here while the menu is up; it is modal. */
    boolean onKey(int code, KeyEvent e) {
        if (closing) return true;
        if (code == KeyEvent.KEYCODE_BACK) { dismiss(null); return true; }
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
            // The OK that opened the menu is still repeating while held; only a fresh press acts.
            if (e.getRepeatCount() > 0 || focused == null) return true;
            if (focused.destructive && !confirming) {
                confirming = true;
                refresh();
                hub.animate().scaleX(1.08f).scaleY(1.08f).setDuration(120)
                        .withEndAction(() -> hub.animate().scaleX(1f).scaleY(1f).setDuration(160).start()).start();
                return true;
            }
            Runnable action = focused.action;
            dismiss(action);
            return true;
        }
        for (Option o : options) {
            if (o.key == code) {
                if (focused != o) confirming = false;
                focused = o;
                refresh();
                return true;
            }
        }
        return true;
    }

    private void refresh() {
        for (Option o : options) {
            boolean on = o == focused;
            o.bg.setColor(!on ? 0x26FFFFFF : o.destructive ? Ui.RED : 0xF2FFFFFF);
            o.glyph.setImageTintList(ColorStateList.valueOf(
                    on ? (o.destructive ? Color.WHITE : Ui.INK) : (o.destructive ? Ui.RED : Color.WHITE)));
            float s = on ? 1.16f : 1f;
            o.button.animate().scaleX(s).scaleY(s).setStartDelay(0)
                    .setInterpolator(on ? new OvershootInterpolator(2f) : new DecelerateInterpolator())
                    .setDuration(220).start();
        }
        hub.setText(focused == null ? hint : confirming ? confirmText : focused.label);
        hubBg.setColor(confirming ? Ui.RED : 0x26FFFFFF);
    }

    private float dx(int key) {
        return key == KeyEvent.KEYCODE_DPAD_LEFT ? -dp(112) : key == KeyEvent.KEYCODE_DPAD_RIGHT ? dp(112) : 0;
    }

    private float dy(int key) {
        return key == KeyEvent.KEYCODE_DPAD_UP ? -dp(112) : key == KeyEvent.KEYCODE_DPAD_DOWN ? dp(112) : 0;
    }

    private int dp(float v) { return Ui.dp(getContext(), v); }
}
