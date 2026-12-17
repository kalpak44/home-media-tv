package tv.homemedia.client;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.VideoView;


/**
 * Full-screen player on the framework VideoView: its SurfaceView goes to the hardware video
 * plane, so the box decodes and outputs 4K natively while the overlay is drawn at 1080p.
 */
public class PlayerActivity extends Activity {

    static final String EXTRA_PATH = "path", EXTRA_NAME = "name", EXTRA_AUDIO = "audio", EXTRA_MIME = "mime";
    private static final long OVERLAY_MS = 4000, SEEK_SETTLE_MS = 600;

    private VideoView video;
    private View overlay, scrim;
    private TextView title, elapsed, remaining, status;
    private ImageView flash;
    private Bar bar;
    private String path, mime, url;
    private boolean audio, prepared, failed;
    private long seekTarget = -1;
    private final Runnable hide = this::hideOverlay;
    private final Runnable tick = new Runnable() {
        @Override public void run() { updateProgress(); Ui.MAIN.postDelayed(this, 500); }
    };
    private final Runnable applySeek = () -> {
        if (seekTarget >= 0 && prepared) video.seekTo((int) seekTarget);
        seekTarget = -1;
        scheduleHide();
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        path = getIntent().getStringExtra(EXTRA_PATH);
        mime = getIntent().getStringExtra(EXTRA_MIME);
        audio = getIntent().getBooleanExtra(EXTRA_AUDIO, false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        if (audio) Ui.backdrop(this, root);
        video = new VideoView(this);
        root.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        if (audio) {
            FrameLayout art = new FrameLayout(this);
            art.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{Ui.PINK, 0xFF8E1F3A}));
            ((GradientDrawable) art.getBackground()).setCornerRadius(dp(28));
            art.setElevation(dp(20));
            ImageView note = new ImageView(this);
            note.setImageResource(R.drawable.ic_audio);
            art.addView(note, new FrameLayout.LayoutParams(dp(96), dp(96), Gravity.CENTER));
            root.addView(art, new FrameLayout.LayoutParams(dp(220), dp(220), Gravity.CENTER | Gravity.TOP));
            ((FrameLayout.LayoutParams) art.getLayoutParams()).topMargin = dp(90);
        }

        scrim = new View(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xE6000000, 0x80000000, 0x00000000}));
        root.addView(scrim, new FrameLayout.LayoutParams(-1, dp(220), Gravity.BOTTOM));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(56), 0, dp(56), dp(40));
        title = Ui.text(this, 26, "sans-serif-light", Color.WHITE);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setText(getIntent().getStringExtra(EXTRA_NAME));
        title.setShadowLayer(dp(12), 0, 0, 0x99000000);
        box.addView(title);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        elapsed = Ui.text(this, 12, "sans-serif-medium", 0xCCFFFFFF);
        remaining = Ui.text(this, 12, "sans-serif-medium", 0xCCFFFFFF);
        bar = new Bar(this);
        row.addView(elapsed, new LinearLayout.LayoutParams(dp(64), -2));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(0, dp(16), 1f);
        barLp.setMargins(dp(12), 0, dp(12), 0);
        row.addView(bar, barLp);
        remaining.setGravity(Gravity.END);
        row.addView(remaining, new LinearLayout.LayoutParams(dp(72), -2));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
        rowLp.topMargin = dp(14);
        box.addView(row, rowLp);
        overlay = box;
        root.addView(box, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        // Play/pause glyph that pops in the middle, like Apple TV's.
        flash = new ImageView(this);
        flash.setPadding(dp(26), dp(26), dp(26), dp(26));
        flash.setBackground(Ui.rounded(0x99000000, dp(48)));
        flash.setAlpha(0f);
        root.addView(flash, new FrameLayout.LayoutParams(dp(96), dp(96), Gravity.CENTER));

        status = Ui.text(this, 14, "sans-serif-medium", Color.WHITE);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(22), dp(12), dp(22), dp(12));
        status.setBackground(Ui.rounded(0xCC1C1C1E, dp(22)));
        status.setText(R.string.buffering);
        root.addView(status, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        setContentView(root);

        video.setOnPreparedListener(this::onPrepared);
        video.setOnInfoListener((mp, what, extra) -> {
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) status.setVisibility(View.VISIBLE);
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END || what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START)
                status.setVisibility(View.GONE);
            return false;
        });
        video.setOnErrorListener((mp, what, extra) -> {
            Log.w(Api.TAG, "player error what=" + what + " extra=" + extra + " for " + path);
            failed = true;
            status.setText(R.string.cant_play);
            status.setVisibility(View.VISIBLE);
            return true;
        });
        video.setOnCompletionListener(mp -> { forget(); finish(); });

        url = new Api(this).rawUrl(path);
        video.setVideoURI(Uri.parse(url));
        showOverlay();
    }

    private void onPrepared(MediaPlayer mp) {
        prepared = true;
        Log.i(Api.TAG, "playing " + path + " " + mp.getVideoWidth() + "x" + mp.getVideoHeight()
                + " " + Ui.clock(mp.getDuration()));
        long saved = savedPosition(this, path);
        if (saved > 0 && saved < mp.getDuration() - 30_000) video.seekTo((int) saved);
        video.start();
        status.setVisibility(View.GONE);
        showOverlay();
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui.MAIN.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        Ui.MAIN.removeCallbacks(tick);
        remember();
        video.pause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // The surface is gone once we're hidden; start again from the saved point next time.
        if (!isFinishing()) finish();
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (failed && MainActivity.isOk(code)) { openElsewhere(); return true; }
        switch (code) {
            case KeyEvent.KEYCODE_MENU:
                openElsewhere();
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (e.getRepeatCount() == 0 && prepared) toggle(code);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                seek(-step(e));
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                seek(step(e));
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_INFO:
                showOverlay();
                return true;
            default:
                return super.onKeyDown(code, e);
        }
    }

    /** Holding the key speeds up: 10 s, then 30 s, then a minute per repeat. */
    private static long step(KeyEvent e) {
        int r = e.getRepeatCount();
        return r >= 12 ? 60_000 : r >= 4 ? 30_000 : 10_000;
    }

    private void toggle(int code) {
        boolean play = code == KeyEvent.KEYCODE_MEDIA_PLAY || (code != KeyEvent.KEYCODE_MEDIA_PAUSE && !video.isPlaying());
        if (play) video.start(); else video.pause();
        flash.setImageResource(play ? R.drawable.ic_video : R.drawable.ic_pause);
        flash.animate().cancel();
        flash.setAlpha(1f);
        flash.setScaleX(0.8f);
        flash.setScaleY(0.8f);
        flash.animate().scaleX(1f).scaleY(1f).setDuration(180)
                .withEndAction(() -> flash.animate().alpha(0f).setStartDelay(350).setDuration(300).start()).start();
        showOverlay();
    }

    /** Seeks land after the key settles, so holding Right is one seek rather than dozens. */
    private void seek(long delta) {
        if (!prepared) return;
        long dur = video.getDuration();
        if (seekTarget < 0) seekTarget = video.getCurrentPosition();
        seekTarget = Math.max(0, Math.min(dur - 1000, seekTarget + delta));
        showOverlay();
        Ui.MAIN.removeCallbacks(hide);
        Ui.MAIN.removeCallbacks(applySeek);
        Ui.MAIN.postDelayed(applySeek, SEEK_SETTLE_MS);
    }

    private void updateProgress() {
        if (!prepared) return;
        long dur = Math.max(1, video.getDuration());
        long pos = seekTarget >= 0 ? seekTarget : video.getCurrentPosition();
        bar.set(pos / (float) dur, video.getBufferPercentage() / 100f, seekTarget >= 0);
        elapsed.setText(Ui.clock(pos));
        remaining.setText("−" + Ui.clock(dur - pos));
    }

    private void showOverlay() {
        updateProgress();
        overlay.animate().alpha(1f).translationY(0).setDuration(200).start();
        scrim.animate().alpha(1f).setDuration(200).start();
        scheduleHide();
    }

    private void scheduleHide() {
        Ui.MAIN.removeCallbacks(hide);
        if (!audio) Ui.MAIN.postDelayed(hide, OVERLAY_MS);
    }

    private void hideOverlay() {
        if (!video.isPlaying() || seekTarget >= 0) return;
        overlay.animate().alpha(0f).translationY(dp(20)).setDuration(400).start();
        scrim.animate().alpha(0f).setDuration(400).start();
    }

    private void openElsewhere() {
        if (url == null) return;
        remember();
        MainActivity.openExternal(this, url, mime);
    }

    // ---------------------------------------------------------------- resume points

    private static SharedPreferences positions(Context c) {
        return c.getSharedPreferences("positions", MODE_PRIVATE);
    }

    static long savedPosition(Context c, String path) {
        return positions(c).getLong(path, 0);
    }

    /** Keeps where we stopped, unless it's the first minute or the credits. */
    private void remember() {
        if (!prepared) return;
        long pos = video.getCurrentPosition(), dur = video.getDuration();
        if (pos < 60_000 || pos > dur * 0.95) forget();
        else positions(this).edit().putLong(path, pos).apply();
    }

    private void forget() {
        positions(this).edit().remove(path).apply();
    }

    private int dp(float v) { return Ui.dp(this, v); }

    /** Thin rounded track: buffered in grey, played in white; it thickens while scrubbing. */
    static final class Bar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private float played, buffered;
        private boolean scrubbing;

        Bar(Context c) { super(c); }

        void set(float played, float buffered, boolean scrubbing) {
            this.played = played;
            this.buffered = buffered;
            this.scrubbing = scrubbing;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float h = getHeight() * (scrubbing ? 0.6f : 0.36f), top = (getHeight() - h) / 2, w = getWidth();
            float rad = h / 2;
            paint.setColor(0x40FFFFFF);
            r.set(0, top, w, top + h);
            c.drawRoundRect(r, rad, rad, paint);
            paint.setColor(0x59FFFFFF);
            r.set(0, top, w * Math.max(buffered, played), top + h);
            c.drawRoundRect(r, rad, rad, paint);
            paint.setColor(Color.WHITE);
            r.set(0, top, w * played, top + h);
            c.drawRoundRect(r, rad, rad, paint);
        }
    }
}
