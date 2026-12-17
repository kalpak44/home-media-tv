package tv.homemedia.client;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Full-screen photos from the folder. Left/Right slides the next one in from that side while
 * the current one recedes; the photo on screen drifts slowly, and its neighbours are fetched
 * ahead so a switch never waits on the network.
 */
public class PhotoActivity extends Activity {

    static final String EXTRA_PATHS = "paths", EXTRA_NAMES = "names", EXTRA_INDEX = "index";
    private static final long SLIDE_MS = 560, DRIFT_MS = 12_000;
    private static final float DRIFT_SCALE = 1.06f;

    private ArrayList<String> paths, names;
    private int index = -1, want;
    private ImageView front, back;
    private TextView caption, loading;
    private Api api;
    private int maxW, maxH;
    // Current photo and its two neighbours, decoded at screen size: about 12 MB in RGB_565.
    private final SparseArray<Bitmap> ready = new SparseArray<>();
    private final Set<Integer> fetching = new HashSet<>();
    private final Runnable hideCaption = () -> caption.animate().alpha(0f).setDuration(500).start();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        api = new Api(this);
        paths = getIntent().getStringArrayListExtra(EXTRA_PATHS);
        names = getIntent().getStringArrayListExtra(EXTRA_NAMES);
        maxW = getResources().getDisplayMetrics().widthPixels;
        maxH = getResources().getDisplayMetrics().heightPixels;
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        back = layer();
        front = layer();
        root.addView(back, new FrameLayout.LayoutParams(-1, -1));
        root.addView(front, new FrameLayout.LayoutParams(-1, -1));

        View shade = new View(this);
        shade.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP, new int[]{0x99000000, 0x00000000}));
        root.addView(shade, new FrameLayout.LayoutParams(-1, Ui.dp(this, 140), Gravity.BOTTOM));

        caption = Ui.text(this, 12, "sans-serif-medium", Color.WHITE);
        caption.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        caption.setBackground(Ui.rounded(0x99000000, Ui.dp(this, 18)));
        FrameLayout.LayoutParams cl = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        cl.bottomMargin = Ui.dp(this, 32);
        root.addView(caption, cl);

        loading = Ui.text(this, 13, "sans-serif-medium", Color.WHITE);
        loading.setText(R.string.loading);
        loading.setPadding(Ui.dp(this, 20), Ui.dp(this, 10), Ui.dp(this, 20), Ui.dp(this, 10));
        loading.setBackground(Ui.rounded(0xCC1C1C1E, Ui.dp(this, 20)));
        loading.setAlpha(0f);
        root.addView(loading, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        setContentView(root);

        go(Math.max(0, getIntent().getIntExtra(EXTRA_INDEX, 0)));
    }

    private ImageView layer() {
        ImageView v = new ImageView(this);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.setAlpha(0f);
        return v;
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (want > 0) go(want - 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (want < paths.size() - 1) go(want + 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                showCaption(want);
                return true;
            default:
                return super.onKeyDown(code, e);
        }
    }

    /** Asks for photo `i`; it slides in as soon as it is decoded, which is at once if preloaded. */
    private void go(int i) {
        want = i;
        showCaption(i);
        Bitmap bm = ready.get(i);
        if (bm != null) {
            reveal(i, bm);
        } else {
            loading.animate().alpha(1f).setStartDelay(250).setDuration(200).start();
            fetch(i);
        }
    }

    private void reveal(int i, Bitmap bm) {
        loading.animate().cancel();
        loading.animate().alpha(0f).setStartDelay(0).setDuration(150).start();
        int dir = index < 0 ? 0 : Integer.signum(i - index);
        index = i;
        slide(bm, dir);
        // Keep the neighbours warm and let everything further away go.
        for (int k = ready.size() - 1; k >= 0; k--) {
            if (Math.abs(ready.keyAt(k) - i) > 1) ready.removeAt(k);
        }
        if (i + 1 < paths.size()) fetch(i + 1);
        if (i > 0) fetch(i - 1);
    }

    /**
     * The incoming photo enters from the side the user pressed, a little enlarged and faded,
     * and settles; the outgoing one drifts the other way, shrinks slightly and fades.
     */
    private void slide(Bitmap bm, int dir) {
        int w = maxW;
        ImageView out = front, in = back;
        out.animate().cancel();
        in.animate().cancel();

        in.setImageBitmap(bm);
        in.setTranslationX(dir * w * 0.22f);
        in.setScaleX(dir == 0 ? 1.04f : 1.08f);
        in.setScaleY(dir == 0 ? 1.04f : 1.08f);
        in.setAlpha(0f);
        in.bringToFront();
        caption.bringToFront();
        loading.bringToFront();

        PathInterpolator ease = new PathInterpolator(0.2f, 0f, 0f, 1f);
        in.animate().translationX(0).scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(dir == 0 ? 700 : SLIDE_MS).setInterpolator(ease)
                .withEndAction(() -> drift(in)).start();
        if (out.getDrawable() != null) {
            out.animate().translationX(-dir * w * 0.12f).scaleX(0.94f).scaleY(0.94f).alpha(0f)
                    .setDuration(SLIDE_MS - 80).setInterpolator(new DecelerateInterpolator(1.6f))
                    .withEndAction(() -> out.setImageDrawable(null)).start();
        }
        front = in;
        back = out;
    }

    /** A slow push-in while the photo is on screen, so a still never looks frozen. */
    private void drift(ImageView v) {
        if (v != front) return;
        v.animate().scaleX(DRIFT_SCALE).scaleY(DRIFT_SCALE).setDuration(DRIFT_MS)
                .setInterpolator(new LinearInterpolator()).start();
    }

    private void fetch(int i) {
        if (ready.get(i) != null || !fetching.add(i)) return;
        String url = api.rawUrl(paths.get(i));
        Ui.IO.execute(() -> {
            Bitmap bm = null;
            try {
                HttpURLConnection c = Api.open(url);
                c.setReadTimeout(60_000);
                if (c.getResponseCode() == 200) bm = decode(Api.bytes(c), maxW, maxH);
                else Log.w(Api.TAG, "photo " + paths.get(i) + " -> HTTP " + c.getResponseCode());
            } catch (IOException | OutOfMemoryError e) {
                Log.w(Api.TAG, "photo " + paths.get(i) + " failed", e);
            }
            Bitmap b = bm;
            Ui.MAIN.post(() -> {
                fetching.remove(i);
                if (isDestroyed() || b == null) return;
                if (Math.abs(i - want) <= 1) ready.put(i, b);
                if (i == want && i != index) reveal(i, b);
            });
        });
    }

    /** Decodes no larger than the screen; a 24 MP photo at full size would not fit in memory. */
    private static Bitmap decode(byte[] data, int maxW, int maxH) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        int sample = 1;
        while (o.outWidth / (sample * 2) >= maxW || o.outHeight / (sample * 2) >= maxH) sample *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeByteArray(data, 0, data.length, o);
    }

    private void showCaption(int i) {
        caption.setText(String.format(Locale.getDefault(), "%s   ·   %d / %d", names.get(i), i + 1, paths.size()));
        caption.animate().alpha(1f).setDuration(200).start();
        Ui.MAIN.removeCallbacks(hideCaption);
        Ui.MAIN.postDelayed(hideCaption, 3000);
    }
}
