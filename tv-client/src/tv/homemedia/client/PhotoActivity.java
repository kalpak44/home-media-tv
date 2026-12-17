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
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Full-screen photos from the folder. Left/Right slides the next one in from that side while
 * the current one recedes; the photo on screen drifts slowly, and its neighbours are fetched
 * ahead so a switch never waits on the network. Holding OK opens a ring of actions: rotate
 * left, rotate right, and delete, which moves the photo to the server's trash.
 */
public class PhotoActivity extends Activity {

    static final String EXTRA_PATHS = "paths", EXTRA_NAMES = "names", EXTRA_INDEX = "index";
    private static final long SLIDE_MS = 560, DRIFT_MS = 12_000;
    private static final float DRIFT_SCALE = 1.06f;

    private ArrayList<String> paths, names;
    private int index = -1, want;
    // Writes for one photo must land in order, or two quick turns could race on the file.
    private static final ExecutorService WRITES = Executors.newSingleThreadExecutor();

    private ImageView front, back;
    private FrameLayout root;
    private RadialMenu menu;
    private boolean animating;
    private int gen; // bumped when the list changes, so stale fetches are dropped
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

        root = new FrameLayout(this);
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
        if (menu != null && menu.showing()) return menu.onKey(code, e);
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (want > 0 && !animating) go(want - 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (want < paths.size() - 1 && !animating) go(want + 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                // Tracked so a hold becomes onKeyLongPress; a short press shows the caption on release.
                if (e.getRepeatCount() == 0) e.startTracking();
                return true;
            case KeyEvent.KEYCODE_MENU:
                openMenu();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                showCaption(want);
                return true;
            default:
                return super.onKeyDown(code, e);
        }
    }

    @Override
    public boolean onKeyLongPress(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
            openMenu();
            return true;
        }
        return super.onKeyLongPress(code, e);
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
            boolean wasHold = (e.getFlags() & KeyEvent.FLAG_CANCELED_LONG_PRESS) != 0;
            if (!wasHold && !e.isCanceled() && (menu == null || !menu.showing())) showCaption(want);
            return true;
        }
        return super.onKeyUp(code, e);
    }

    // ---------------------------------------------------------------- actions

    private void openMenu() {
        if (index < 0 || index != want || animating || (menu != null && menu.showing())) return;
        menu = new RadialMenu(this, getString(R.string.menu_hint), getString(R.string.delete_confirm));
        String name = names.get(index).toLowerCase(Locale.ROOT);
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) {
            menu.add(KeyEvent.KEYCODE_DPAD_LEFT, R.drawable.ic_rotate_left, getString(R.string.rotate_left), false,
                    () -> rotate(false));
            menu.add(KeyEvent.KEYCODE_DPAD_RIGHT, R.drawable.ic_rotate_right, getString(R.string.rotate_right), false,
                    () -> rotate(true));
        }
        menu.add(KeyEvent.KEYCODE_DPAD_DOWN, R.drawable.ic_delete, getString(R.string.delete), true, this::delete);
        caption.animate().alpha(0f).setDuration(150).start();
        menu.show(root);
    }

    /**
     * Turns the photo on screen at once and saves in the background: the view rotates and
     * rescales to fit the new shape, then swaps to a turned bitmap so the drift carries on.
     */
    private void rotate(boolean cw) {
        int i = index;
        Bitmap bm = ready.get(i);
        if (bm == null) return;
        ImageView v = front;
        float w = bm.getWidth(), h = bm.getHeight();
        float k = Math.min(maxW / h, maxH / w) / Math.min(maxW / w, maxH / h);
        animating = true;
        v.animate().cancel();
        v.animate().rotation(cw ? 90 : -90).scaleX(k).scaleY(k).translationX(0).alpha(1f)
                .setDuration(420).setStartDelay(0).setInterpolator(new PathInterpolator(0.3f, 0f, 0f, 1f))
                .withEndAction(() -> {
                    Bitmap turned = turn(bm, cw ? 90 : -90);
                    ready.put(i, turned);
                    v.setImageBitmap(turned);
                    v.setRotation(0);
                    v.setScaleX(1f);
                    v.setScaleY(1f);
                    animating = false;
                    drift(v);
                }).start();

        String path = paths.get(i);
        int g = gen;
        WRITES.execute(() -> {
            try {
                api.rotate(path, cw);
            } catch (IOException err) {
                Log.w(Api.TAG, "rotate " + path + " failed", err);
                Ui.MAIN.post(() -> {
                    if (isDestroyed() || g != gen) return;
                    // Undo on screen what the server refused.
                    Bitmap shown = ready.get(i);
                    if (shown != null && !animating) {
                        Bitmap back = turn(shown, cw ? -90 : 90);
                        ready.put(i, back);
                        if (i == index) front.setImageBitmap(back);
                    }
                    message(err);
                });
            }
        });
    }

    /** The photo drops away and the next one takes its place; it goes to the server's trash. */
    private void delete() {
        int i = index;
        String path = paths.get(i);
        ImageView v = front;
        animating = true;
        v.animate().cancel();
        v.animate().translationY(maxH * 0.3f).scaleX(0.6f).scaleY(0.6f).rotation(-6).alpha(0f)
                .setDuration(420).setStartDelay(0).setInterpolator(new AccelerateInterpolator(1.5f))
                .withEndAction(() -> animating = false).start();
        WRITES.execute(() -> {
            IOException failure = null;
            try {
                api.trash(path);
            } catch (IOException err) {
                Log.w(Api.TAG, "trash " + path + " failed", err);
                failure = err;
            }
            IOException f = failure;
            Ui.MAIN.post(() -> {
                if (isDestroyed()) return;
                if (f != null) {
                    // It stays: bring it back up.
                    v.animate().cancel();
                    v.animate().translationY(0).scaleX(1f).scaleY(1f).rotation(0).alpha(1f)
                            .setDuration(380).setInterpolator(new DecelerateInterpolator(2f))
                            .withEndAction(() -> { animating = false; drift(v); }).start();
                    message(f);
                    return;
                }
                removed(i);
            });
        });
    }

    private void removed(int i) {
        paths.remove(i);
        names.remove(i);
        gen++;
        ready.clear();
        fetching.clear();
        if (paths.isEmpty()) {
            finish();
            return;
        }
        // The next photo slides in from the right; after the last one, the previous from the left.
        int next = Math.min(i, paths.size() - 1);
        index = next == i ? i - 1 : i;
        want = next;
        go(next);
    }

    private void message(IOException err) {
        int text = err instanceof Api.ReadOnlyException ? R.string.read_only : R.string.write_failed;
        caption.setText(text);
        caption.animate().alpha(1f).setDuration(200).start();
        Ui.MAIN.removeCallbacks(hideCaption);
        Ui.MAIN.postDelayed(hideCaption, 5000);
    }

    private static Bitmap turn(Bitmap bm, int degrees) {
        Matrix m = new Matrix();
        m.setRotate(degrees);
        return Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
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
        in.setRotation(0);
        in.setTranslationY(0);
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
        int g = gen;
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
                if (g != gen) return; // the list changed under this fetch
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
        Bitmap bm = BitmapFactory.decodeByteArray(data, 0, data.length, o);
        return bm == null ? null : oriented(bm, data);
    }

    /** BitmapFactory ignores EXIF; this applies the orientation a rotation writes. */
    private static Bitmap oriented(Bitmap bm, byte[] data) {
        int o;
        try {
            o = new ExifInterface(new ByteArrayInputStream(data))
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (IOException e) {
            return bm;
        }
        Matrix m = new Matrix();
        switch (o) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.setScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_180: m.setRotate(180); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: m.setScale(1, -1); break;
            case ExifInterface.ORIENTATION_TRANSPOSE: m.setRotate(90); m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_90: m.setRotate(90); break;
            case ExifInterface.ORIENTATION_TRANSVERSE: m.setRotate(-90); m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_270: m.setRotate(-90); break;
            default: return bm;
        }
        return Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
    }

    private void showCaption(int i) {
        caption.setText(String.format(Locale.getDefault(), "%s   ·   %d / %d", names.get(i), i + 1, paths.size()));
        caption.animate().alpha(1f).setDuration(200).start();
        Ui.MAIN.removeCallbacks(hideCaption);
        Ui.MAIN.postDelayed(hideCaption, 3000);
    }
}
