package tv.homemedia.client;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The launcher's look: thin type, frosted panels, white focus fills, a coloured ambient glow. */
final class Ui {
    private Ui() { }

    static final int BLUE = 0xFF0A84FF, PURPLE = 0xFFBF5AF2, PINK = 0xFFFF375F, GREEN = 0xFF30D158,
            GRAY = 0xFF8E8E93, RED = 0xFFFF453A, INK = 0xFF111111;

    static final ExecutorService IO = Executors.newFixedThreadPool(3);
    static final Handler MAIN = new Handler(Looper.getMainLooper());

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static TextView text(Context c, float sp, String family, int color) {
        TextView t = new TextView(c);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(Typeface.create(family, Typeface.NORMAL));
        t.setTextColor(color);
        return t;
    }

    /** The launcher's pill: dark glass at rest, white with dark text and a small bounce on focus. */
    static TextView pill(Context c, String label, String glyph) {
        TextView p = text(c, 11, "sans-serif-medium", 0xE6FFFFFF);
        p.setText(glyph == null ? label : glyph + "  " + label);
        p.setGravity(android.view.Gravity.CENTER);
        p.setPadding(dp(c, 14), 0, dp(c, 14), 0);
        p.setFocusable(true);
        p.setClickable(true);
        GradientDrawable bg = rounded(0x66000000, dp(c, 15));
        bg.setStroke(dp(c, 1), 0x33FFFFFF);
        p.setBackground(bg);
        p.setOnFocusChangeListener((v, has) -> {
            bg.setColor(has ? 0xF2FFFFFF : 0x66000000);
            ((TextView) v).setTextColor(has ? INK : 0xE6FFFFFF);
            v.animate().scaleX(has ? 1.06f : 1f).scaleY(has ? 1.06f : 1f)
                    .setInterpolator(new android.view.animation.OvershootInterpolator(2f)).setDuration(220).start();
        });
        return p;
    }

    /** Dark when the row is selected (white fill) or the field focused, light otherwise. */
    static android.content.res.ColorStateList focusColors(int on, int off) {
        return new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_selected}, {android.R.attr.state_focused}, {}},
                new int[]{on, on, off});
    }

    static GradientDrawable rounded(int color, float radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusPx);
        return g;
    }

    /** The dock's translucent band. */
    static GradientDrawable band(Context c) {
        GradientDrawable g = rounded(0x1FFFFFFF, dp(c, 26));
        g.setStroke(dp(c, 1), 0x14FFFFFF);
        return g;
    }

    /** Wallpaper with the launcher's scrim, darker so long file names stay readable. */
    static void backdrop(Activity a, FrameLayout root) {
        ImageView wall = new ImageView(a);
        wall.setScaleType(ImageView.ScaleType.CENTER_CROP);
        root.addView(wall, new FrameLayout.LayoutParams(-1, -1));
        View scrim = new View(a);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xD9000000, 0x99000000, 0xA6000000, 0xE6000000}));
        root.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        IO.execute(() -> {
            try (InputStream in = a.getAssets().open("wallpaper.jpg")) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                Bitmap bm = BitmapFactory.decodeStream(in, null, o);
                MAIN.post(() -> {
                    wall.setAlpha(0f);
                    wall.setImageBitmap(bm);
                    wall.animate().alpha(1f).setDuration(600).start();
                });
            } catch (java.io.IOException ignored) { }
        });
    }

    static void setGlow(View glow, int color) {
        GradientDrawable g = new GradientDrawable();
        g.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        g.setGradientCenter(0.3f, 0.85f);
        g.setGradientRadius(glow.getResources().getDisplayMetrics().widthPixels * 0.6f);
        g.setColors(new int[]{withAlpha(color, 0.38f), withAlpha(color, 0.1f), Color.TRANSPARENT});
        glow.setBackground(g);
    }

    static int withAlpha(int color, float a) {
        return (Math.round(a * 255) << 24) | (color & 0xFFFFFF);
    }

    static int colorOf(String type) {
        switch (type) {
            case "dir": return BLUE;
            case "video": return PURPLE;
            case "audio": return PINK;
            case "image": return GREEN;
            default: return GRAY;
        }
    }

    static int iconOf(String type) {
        switch (type) {
            case "dir": return R.drawable.ic_folder;
            case "video": return R.drawable.ic_video;
            case "audio": return R.drawable.ic_audio;
            case "image": return R.drawable.ic_image;
            default: return R.drawable.ic_file;
        }
    }

    static String size(long b) {
        if (b < 1024) return b + " B";
        String[] u = {"KB", "MB", "GB", "TB"};
        double v = b;
        int i = -1;
        do { v /= 1024; i++; } while (v >= 1024 && i < u.length - 1);
        return String.format(Locale.getDefault(), v >= 100 ? "%.0f %s" : "%.1f %s", v, u[i]);
    }

    static String date(long ms) {
        return ms == 0 ? "" : new SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(new Date(ms));
    }

    static String clock(long ms) {
        long s = Math.max(0, ms / 1000);
        return s >= 3600
                ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }
}
