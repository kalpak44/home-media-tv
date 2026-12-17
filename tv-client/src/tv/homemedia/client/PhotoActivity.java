package tv.homemedia.client;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.Locale;

/** Full-screen photos from the folder; Left/Right steps through them, OK shows the caption. */
public class PhotoActivity extends Activity {

    static final String EXTRA_PATHS = "paths", EXTRA_NAMES = "names", EXTRA_INDEX = "index";

    private ArrayList<String> paths, names;
    private int index, seq;
    private ImageView image;
    private TextView caption;
    private Api api;
    private final Runnable hideCaption = () -> caption.animate().alpha(0f).setDuration(400).start();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        api = new Api(this);
        paths = getIntent().getStringArrayListExtra(EXTRA_PATHS);
        names = getIntent().getStringArrayListExtra(EXTRA_NAMES);
        index = Math.max(0, getIntent().getIntExtra(EXTRA_INDEX, 0));
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(image, new FrameLayout.LayoutParams(-1, -1));
        caption = Ui.text(this, 12, "sans-serif-medium", Color.WHITE);
        caption.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        caption.setBackground(Ui.rounded(0x99000000, Ui.dp(this, 18)));
        FrameLayout.LayoutParams cl = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        cl.bottomMargin = Ui.dp(this, 32);
        root.addView(caption, cl);
        setContentView(root);
        show(index);
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (index > 0) show(index - 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (index < paths.size() - 1) show(index + 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                showCaption();
                return true;
            default:
                return super.onKeyDown(code, e);
        }
    }

    private void show(int i) {
        index = i;
        int s = ++seq;
        showCaption();
        String url = api.rawUrl(paths.get(i));
        int maxW = getResources().getDisplayMetrics().widthPixels, maxH = getResources().getDisplayMetrics().heightPixels;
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
                if (s != seq || isDestroyed()) return;
                image.setAlpha(0f);
                image.setImageBitmap(b);
                image.animate().alpha(1f).setDuration(250).start();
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
        return BitmapFactory.decodeByteArray(data, 0, data.length, o);
    }

    private void showCaption() {
        caption.setText(String.format(Locale.getDefault(), "%s   ·   %d / %d", names.get(index), index + 1, paths.size()));
        caption.animate().alpha(1f).setDuration(200).start();
        Ui.MAIN.removeCallbacks(hideCaption);
        Ui.MAIN.postDelayed(hideCaption, 3000);
    }
}
