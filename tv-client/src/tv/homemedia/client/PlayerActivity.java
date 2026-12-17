package tv.homemedia.client;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.VideoView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Full-screen player in the launcher's style. The framework VideoView puts its SurfaceView on
 * the hardware video plane, so the box decodes and outputs 4K natively while this overlay is
 * drawn at 1080p: a header with the clock, a frosted band with the progress bar, a track
 * panel on Down, and an Up next card that carries on through the folder.
 */
public class PlayerActivity extends Activity {

    static final String EXTRA_QUEUE = "queue", EXTRA_NAMES = "names", EXTRA_INDEX = "index",
            EXTRA_SUBS = "subs", EXTRA_FOLDER = "folder", EXTRA_AUDIO = "audio";
    private static final long OVERLAY_MS = 4500, SEEK_SETTLE_MS = 600, UP_NEXT_MS = 6000;

    private Api api;
    private ArrayList<String> queue, names, subs;
    private int index;
    private String path, url, folder;
    private boolean audio, prepared, failed;
    private MediaPlayer mp;

    private FrameLayout root;
    private VideoView video;
    private View top, bottom, topScrim, bottomScrim;
    private TextView title, eyebrow, badge, clock, elapsed, remaining, hint, bubble, status, subtitle;
    private ImageView flash;
    private Bar bar;
    private Spinner spinner;
    private LinearLayout panel;
    private View upNext;
    private Ring upNextRing;
    private boolean overlayShown = true;
    private long seekTarget = -1;
    private long duration = 1; // cached at prepare: the player's own getter blocks mid-seek
    // Down focuses the bar: Left/Right move the knob, OK jumps there, Back or Up cancels.
    private boolean scrubbing;
    // A jump the player is still fetching for: shown as the spinner and the target time until
    // playback is moving from there, since a seek reports no buffering of its own.
    private long seekPending = -1;
    private boolean seekCompleted;
    private long scrubPos;
    private GradientDrawable bandBg;

    private final Runnable hide = this::hideOverlay;
    private final Runnable tick = new Runnable() {
        @Override public void run() { updateProgress(); Ui.MAIN.postDelayed(this, 500); }
    };
    private final Runnable applySeek = () -> {
        if (seekTarget >= 0 && prepared) jump(seekTarget);
        seekTarget = -1;
        bubble.animate().alpha(0f).setDuration(200).start();
        updateProgress();
        scheduleHide();
    };
    private final Runnable playNext = this::playNext;
    // Holding OK opens a ring of actions; a short press still plays and pauses, on release.
    private RadialMenu menu;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        api = new Api(this);
        Intent in = getIntent();
        queue = in.getStringArrayListExtra(EXTRA_QUEUE);
        names = in.getStringArrayListExtra(EXTRA_NAMES);
        subs = in.getStringArrayListExtra(EXTRA_SUBS);
        if (subs == null) subs = new ArrayList<>();
        index = in.getIntExtra(EXTRA_INDEX, 0);
        folder = in.getStringExtra(EXTRA_FOLDER);
        audio = in.getBooleanExtra(EXTRA_AUDIO, false);
        path = queue.get(index);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        setContentView(buildUi());
        start();
    }

    // ---------------------------------------------------------------- layout

    private View buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        if (audio) Ui.backdrop(this, root);
        video = new VideoView(this);
        video.setFocusable(false); // keys belong to the activity, not VideoView's own controller
        root.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        if (audio) {
            FrameLayout art = new FrameLayout(this);
            GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{Ui.PINK, 0xFF8E1F3A});
            g.setCornerRadius(dp(28));
            art.setBackground(g);
            art.setElevation(dp(20));
            ImageView note = new ImageView(this);
            note.setImageResource(R.drawable.ic_audio);
            art.addView(note, new FrameLayout.LayoutParams(dp(96), dp(96), Gravity.CENTER));
            FrameLayout.LayoutParams al = new FrameLayout.LayoutParams(dp(220), dp(220), Gravity.CENTER_HORIZONTAL);
            al.topMargin = dp(150);
            root.addView(art, al);
        }

        // Subtitles sit low and lift above the band while it shows.
        subtitle = Ui.text(this, 24, "sans-serif-medium", Color.WHITE);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setShadowLayer(dp(4), 0, dp(1), 0xF2000000);
        subtitle.setPadding(dp(14), dp(4), dp(14), dp(6));
        subtitle.setBackground(Ui.rounded(0x73000000, dp(8)));
        subtitle.setVisibility(View.GONE);
        FrameLayout.LayoutParams sl = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        sl.setMargins(dp(120), 0, dp(120), dp(48));
        root.addView(subtitle, sl);

        topScrim = new View(this);
        topScrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xCC000000, 0x00000000}));
        root.addView(topScrim, new FrameLayout.LayoutParams(-1, dp(200), Gravity.TOP));
        bottomScrim = new View(this);
        bottomScrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[]{0xD9000000, 0x00000000}));
        root.addView(bottomScrim, new FrameLayout.LayoutParams(-1, dp(240), Gravity.BOTTOM));

        root.addView(top = buildHeader(), lp(-1, -2, Gravity.TOP, dp(48), dp(36), dp(48), 0));
        root.addView(bottom = buildBand(), lp(-1, -2, Gravity.BOTTOM, dp(48), 0, dp(48), dp(30)));

        bubble = Ui.text(this, 13, "sans-serif-medium", Ui.INK);
        bubble.setPadding(dp(12), dp(5), dp(12), dp(5));
        bubble.setBackground(Ui.rounded(0xF2FFFFFF, dp(14)));
        bubble.setAlpha(0f);
        root.addView(bubble, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START));

        flash = new ImageView(this);
        flash.setPadding(dp(28), dp(28), dp(28), dp(28));
        flash.setBackground(Ui.rounded(0x8C000000, dp(52)));
        flash.setAlpha(0f);
        root.addView(flash, new FrameLayout.LayoutParams(dp(104), dp(104), Gravity.CENTER));

        spinner = new Spinner(this);
        root.addView(spinner, new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER));

        status = Ui.text(this, 14, "sans-serif-medium", Color.WHITE);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(22), dp(12), dp(22), dp(12));
        status.setBackground(Ui.rounded(0xE61C1C1E, dp(22)));
        status.setVisibility(View.GONE);
        root.addView(status, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        return root;
    }

    private View buildHeader() {
        FrameLayout header = new FrameLayout(this);
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        LinearLayout eyeRow = new LinearLayout(this);
        eyeRow.setGravity(Gravity.CENTER_VERTICAL);
        eyebrow = Ui.text(this, 10, "sans-serif-medium", 0xB3FFFFFF);
        eyebrow.setLetterSpacing(0.25f);
        eyebrow.setSingleLine(true);
        eyeRow.addView(eyebrow);
        // 4K / 1080p, outlined like a pill once the stream reports its size.
        badge = Ui.text(this, 9, "sans-serif-medium", Color.WHITE);
        badge.setLetterSpacing(0.1f);
        badge.setPadding(dp(7), dp(1), dp(7), dp(1));
        GradientDrawable bb = Ui.rounded(0x00000000, dp(4));
        bb.setStroke(dp(1), 0xB3FFFFFF);
        badge.setBackground(bb);
        badge.setVisibility(View.GONE);
        eyeRow.addView(badge, llp(-2, -2, dp(10), 0, 0, 0));
        left.addView(eyeRow);
        title = Ui.text(this, 34, "sans-serif-light", Color.WHITE);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        left.addView(title, llp(-1, -2, 0, dp(4), 0, 0));
        for (TextView t : new TextView[]{eyebrow, title}) t.setShadowLayer(dp(10), 0, dp(1), 0xB3000000);
        header.addView(left, new FrameLayout.LayoutParams(dp(1200), -2, Gravity.START));

        clock = Ui.text(this, 30, "sans-serif-thin", Color.WHITE);
        clock.setShadowLayer(dp(10), 0, dp(1), 0xB3000000);
        header.addView(clock, new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.TOP));
        return header;
    }

    /** The dock's frosted band, holding the progress bar and the times. */
    private View buildBand() {
        LinearLayout band = new LinearLayout(this);
        band.setOrientation(LinearLayout.VERTICAL);
        bandBg = Ui.band(this);
        band.setBackground(bandBg);
        band.setPadding(dp(26), dp(18), dp(26), dp(14));
        bar = new Bar(this);
        band.addView(bar, new LinearLayout.LayoutParams(-1, dp(20)));
        FrameLayout times = new FrameLayout(this);
        elapsed = Ui.text(this, 12, "sans-serif-medium", 0xE6FFFFFF);
        times.addView(elapsed, new FrameLayout.LayoutParams(-2, -2, Gravity.START));
        hint = Ui.text(this, 10, "sans-serif-medium", 0x80FFFFFF);
        hint.setLetterSpacing(0.2f);
        hint.setText(R.string.tracks_hint);
        hint.setVisibility(View.INVISIBLE);
        times.addView(hint, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        remaining = Ui.text(this, 12, "sans-serif-medium", 0xE6FFFFFF);
        times.addView(remaining, new FrameLayout.LayoutParams(-2, -2, Gravity.END));
        band.addView(times, llp(-1, -2, 0, dp(8), 0, 0));
        return band;
    }

    // ---------------------------------------------------------------- playback

    private void start() {
        prepared = false;
        failed = false;
        mp = null;
        activeSidecar = null;
        activeText = -1;
        activeAudio = -1;
        sidecarIndex.clear();
        sidecarTracks.clear();
        title.setText(names.get(index));
        loadTrackNames();
        eyebrow.setText(folder == null ? "" : folder.toUpperCase(Locale.getDefault()));
        badge.setVisibility(View.GONE);
        subtitle.setVisibility(View.GONE);
        status.setVisibility(View.GONE);
        spinner.show(true);
        url = api.rawUrl(path);

        video.setOnPreparedListener(this::onPrepared);
        video.setOnInfoListener((p, what, extra) -> {
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) spinner.show(true);
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END || what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START)
                spinner.show(false);
            return false;
        });
        video.setOnErrorListener((p, what, extra) -> {
            Log.w(Api.TAG, "player error what=" + what + " extra=" + extra + " for " + path);
            failed = true;
            spinner.show(false);
            status.setText(R.string.cant_play);
            status.setVisibility(View.VISIBLE);
            return true;
        });
        video.setOnCompletionListener(p -> finished());
        video.setVideoURI(Uri.parse(url));
        showOverlay();
    }

    private void onPrepared(MediaPlayer p) {
        mp = p;
        prepared = true;
        duration = Math.max(1, p.getDuration());
        int w = p.getVideoWidth(), h = p.getVideoHeight();
        Log.i(Api.TAG, "playing " + path + " " + w + "x" + h + " " + Ui.clock(p.getDuration()));
        String res = w >= 3000 ? "4K" : w >= 1900 ? "1080p" : w >= 1200 ? "720p" : w > 0 ? "SD" : null;
        badge.setText(res);
        badge.setVisibility(res == null ? View.GONE : View.VISIBLE);
        String dur = Ui.clock(p.getDuration());
        eyebrow.setText((folder == null ? "" : folder.toUpperCase(Locale.getDefault()) + "  ·  ") + dur);
        p.setOnTimedTextListener((m, text) -> {
            String s = text == null ? null : text.getText();
            subtitle.setText(s == null ? "" : s.trim());
            subtitle.setVisibility(TextUtils.isEmpty(s) ? View.GONE : View.VISIBLE);
        });
        if (activeAudio >= 0) select(activeAudio);
        if (activeSidecar != null) loadSidecar(activeSidecar);
        else if (activeText >= 0) pickSubtitle(activeText);
        hint.setText(R.string.tracks_hint);
        hint.setVisibility(View.VISIBLE);

        long saved = savedPosition(this, path);
        p.setOnSeekCompleteListener(m -> seekCompleted = true);
        long at = openAt >= 0 ? openAt : saved > 0 && saved < p.getDuration() - 30_000 ? saved : -1;
        openAt = -1;
        if (at <= 0) seekPending = -1; // starting over: there is nothing to land on
        if (at > 0) {
            seekPending = at;
            seekCompleted = false;
            p.seekTo((int) at);
            spinner.show(true);
        }
        video.start();
        spinner.show(false);
        showOverlay();
    }

    private void finished() {
        forget();
        if (index + 1 >= queue.size()) { finish(); return; }
        showUpNext();
    }

    // ---------------------------------------------------------------- up next

    private void showUpNext() {
        LinearLayout card = new LinearLayout(this);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(22), dp(18), dp(22), dp(18));
        GradientDrawable bg = Ui.rounded(0xE61C1C1E, dp(22));
        bg.setStroke(dp(1), 0x26FFFFFF);
        card.setBackground(bg);
        card.setElevation(dp(16));
        upNextRing = new Ring(this);
        card.addView(upNextRing, new LinearLayout.LayoutParams(dp(54), dp(54)));
        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        TextView eye = Ui.text(this, 10, "sans-serif-medium", 0xB3FFFFFF);
        eye.setLetterSpacing(0.25f);
        eye.setText(R.string.up_next);
        text.addView(eye);
        TextView name = Ui.text(this, 18, "sans-serif-light", Color.WHITE);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setText(names.get(index + 1));
        text.addView(name, llp(-1, -2, 0, dp(2), 0, dp(2)));
        TextView keys = Ui.text(this, 10, "sans-serif-medium", 0x80FFFFFF);
        keys.setText(R.string.up_next_keys);
        text.addView(keys);
        card.addView(text, llp(dp(320), -2, dp(18), 0, 0, 0));
        upNext = card;
        root.addView(card, lp(-2, -2, Gravity.BOTTOM | Gravity.END, 0, 0, dp(48), dp(150)));
        card.setAlpha(0f);
        card.setTranslationX(dp(40));
        card.animate().alpha(1f).translationX(0).setInterpolator(new DecelerateInterpolator(2f)).setDuration(400).start();
        upNextRing.run(UP_NEXT_MS);
        Ui.MAIN.postDelayed(playNext, UP_NEXT_MS);
        showOverlay();
    }

    private void dismissUpNext() {
        Ui.MAIN.removeCallbacks(playNext);
        if (upNext != null) root.removeView(upNext);
        upNext = null;
    }

    private void playNext() {
        dismissUpNext();
        index++;
        path = queue.get(index);
        video.stopPlayback();
        // The new title slides in, like the photos do.
        title.setAlpha(0f);
        title.setTranslationX(dp(30));
        title.animate().alpha(1f).translationX(0).setDuration(400).start();
        start();
    }

    // ---------------------------------------------------------------- keys

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (menu != null && menu.showing()) return menu.onKey(code, e);
        if (panel != null) {
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                closePanel();
                return true;
            }
            return super.onKeyDown(code, e); // Up/Down/OK move and pick inside the panel
        }
        if (upNext != null) {
            if (isOk(code)) { playNext(); return true; }
            if (code == KeyEvent.KEYCODE_BACK) { dismissUpNext(); finish(); return true; }
            return true;
        }
        if (failed && isOk(code)) { openElsewhere(); return true; }
        if (scrubbing) {
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_MEDIA_REWIND:
                    moveScrub(-scrubStep(e));
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                    moveScrub(scrubStep(e));
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                    if (e.getRepeatCount() == 0) endScrub(true);
                    return true;
                case KeyEvent.KEYCODE_BACK:
                case KeyEvent.KEYCODE_DPAD_UP:
                    endScrub(false);
                    return true;
                default:
                    return true;
            }
        }
        switch (code) {
            case KeyEvent.KEYCODE_MENU:
                openMenu();
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                // Tracked, so a hold arrives as onKeyLongPress; a press toggles on release.
                if (e.getRepeatCount() == 0) e.startTracking();
                return true;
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
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (prepared) startScrub(); else showOverlay();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                // Up clears the screen at once; tracks live in the hold-OK ring.
                Ui.MAIN.removeCallbacks(hide);
                fadeOverlay();
                return true;
            case KeyEvent.KEYCODE_CAPTIONS:
                if (prepared) openTracksMenu(); else showOverlay();
                return true;
            case KeyEvent.KEYCODE_INFO:
                showOverlay();
                return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                if (index + 1 < queue.size()) { remember(); playNext(); }
                return true;
            default:
                return super.onKeyDown(code, e);
        }
    }

    @Override
    public boolean onKeyLongPress(int code, KeyEvent e) {
        if (isOk(code) && panel == null && upNext == null && !scrubbing) {
            openMenu();
            return true;
        }
        return super.onKeyLongPress(code, e);
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        if (isOk(code) && e.isTracking() && !e.isCanceled()) {
            boolean held = (e.getFlags() & KeyEvent.FLAG_CANCELED_LONG_PRESS) != 0;
            if (!held && prepared && (menu == null || !menu.showing())) toggle(KeyEvent.KEYCODE_DPAD_CENTER);
            return true;
        }
        return super.onKeyUp(code, e);
    }

    /** The launcher-style ring: tracks above, start over and next to the sides, other apps below. */
    private void openMenu() {
        if (menu != null && menu.showing()) return;
        menu = new RadialMenu(this, getString(R.string.player_menu_hint), "");
        if (prepared) {
            menu.add(KeyEvent.KEYCODE_DPAD_UP, R.drawable.ic_player_tracks, getString(R.string.player_menu_tracks), false, this::openTracksMenu);
            menu.add(KeyEvent.KEYCODE_DPAD_LEFT, R.drawable.ic_player_restart, getString(R.string.player_start_over), false, () -> jump(0));
        }
        if (index + 1 < queue.size()) {
            menu.add(KeyEvent.KEYCODE_DPAD_RIGHT, R.drawable.ic_player_next, getString(R.string.player_next_video), false, () -> {
                remember();
                playNext();
            });
        }
        menu.add(KeyEvent.KEYCODE_DPAD_DOWN, R.drawable.ic_player_open, getString(R.string.player_open_elsewhere), false, this::openElsewhere);
        Ui.MAIN.removeCallbacks(hide);
        menu.show(root);
    }

    private static boolean isOk(int code) {
        return code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER;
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
        flash.setScaleX(0.75f);
        flash.setScaleY(0.75f);
        flash.animate().scaleX(1f).scaleY(1f).setInterpolator(new OvershootInterpolator(2f)).setDuration(220)
                .withEndAction(() -> flash.animate().alpha(0f).setStartDelay(play ? 300 : 900).setDuration(300).start()).start();
        showOverlay();
    }

    /** Seeks land after the key settles, so holding Right is one seek rather than dozens. */
    private void seek(long delta) {
        if (!prepared) return;
        long dur = duration;
        if (seekTarget < 0) seekTarget = video.getCurrentPosition();
        seekTarget = Math.max(0, Math.min(dur - 1000, seekTarget + delta));
        showOverlay();
        Ui.MAIN.removeCallbacks(hide);
        Ui.MAIN.removeCallbacks(applySeek);
        Ui.MAIN.postDelayed(applySeek, SEEK_SETTLE_MS);
        updateProgress();
    }

    // This box's Amlogic player accepts a seek on a playing network stream and never finishes
    // it, even from a clean boot; stopping it then blocks the app and leaks its hardware
    // decoder until the TV reboots. A seek before playback starts lands in a fraction of a
    // second, so every jump reopens the stream at the target, the same way resume does.
    private long openAt = -1;

    private void jump(long to) {
        Log.i(Api.TAG, "jump to " + Ui.clock(to) + " by reopening the stream");
        openAt = to;
        sidecarIndex.clear(); // track numbers belong to the player being replaced
        sidecarTracks.clear();
        seekPending = to;
        seekCompleted = false;
        prepared = false;
        mp = null;
        spinner.show(true);
        video.stopPlayback();
        video.setVideoURI(Uri.parse(url));
    }

    /** Called on every tick: the jump has landed once playback moves past it, or, paused, once seeking completes. */
    private void checkSeek() {
        if (seekPending < 0) return;
        if (!seekCompleted) return; // asking a seeking player its position blocks until it lands
        boolean landed = !video.isPlaying() || video.getCurrentPosition() != seekPending;
        if (!landed) return;
        seekPending = -1;
        spinner.show(false);
    }

    // ---------------------------------------------------------------- scrubbing

    private void startScrub() {
        Ui.MAIN.removeCallbacks(applySeek);
        seekTarget = -1;
        scrubbing = true;
        scrubPos = video.getCurrentPosition();
        bandBg.setColor(0x33FFFFFF);
        bandBg.setStroke(dp(1), 0x59FFFFFF);
        bottom.animate().scaleX(1.015f).scaleY(1.015f).setInterpolator(new OvershootInterpolator(2f)).setDuration(220).start();
        hint.setText(R.string.scrub_hint);
        hint.setVisibility(View.VISIBLE);
        showOverlay();
        Ui.MAIN.removeCallbacks(hide);
    }

    /** Ten seconds a press, faster the longer it is held, up to a fiftieth of the video. */
    private long scrubStep(KeyEvent e) {
        int r = e.getRepeatCount();
        long cap = Math.max(60_000, duration / 50);
        return r >= 20 ? cap : r >= 10 ? Math.min(cap, 60_000) : r >= 3 ? 30_000 : 10_000;
    }

    private void moveScrub(long delta) {
        scrubPos = Math.max(0, Math.min(duration - 1000, scrubPos + delta));
        updateProgress();
    }

    private void endScrub(boolean jump) {
        scrubbing = false;
        if (jump) jump(scrubPos);
        bandBg.setColor(0x1FFFFFFF);
        bandBg.setStroke(dp(1), 0x14FFFFFF);
        bottom.animate().scaleX(1f).scaleY(1f).setDuration(200).start();
        bubble.animate().alpha(0f).setDuration(200).start();
        hint.setText(R.string.tracks_hint);
        hint.setText(R.string.tracks_hint);
        hint.setVisibility(View.VISIBLE);
        updateProgress();
        scheduleHide();
    }

    // ---------------------------------------------------------------- overlay

    private void updateProgress() {
        clock.setText(DateFormat.getTimeFormat(this).format(new Date()));
        if (!prepared) return;
        long dur = Math.max(1, duration);
        checkSeek();
        long playing = seekPending >= 0 ? seekPending : video.getCurrentPosition();
        long pos = scrubbing ? scrubPos : seekTarget >= 0 ? seekTarget : playing;
        float f = pos / (float) dur;
        bar.set(f, video.getBufferPercentage() / 100f, scrubbing || seekTarget >= 0, scrubbing ? playing / (float) dur : -1);
        elapsed.setText(Ui.clock(pos));
        String ends = DateFormat.getTimeFormat(this).format(new Date(System.currentTimeMillis() + dur - pos));
        remaining.setText("−" + Ui.clock(dur - pos) + "   ·   " + getString(R.string.ends_at, ends));
        if (scrubbing || seekTarget >= 0) placeBubble(f, pos);
    }

    /** The time bubble rides above the knob while scrubbing. */
    private void placeBubble(float f, long pos) {
        bubble.setText(Ui.clock(pos));
        int[] at = new int[2];
        bar.getLocationInWindow(at);
        bubble.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        float x = at[0] + bar.knobX(f) - bubble.getMeasuredWidth() / 2f;
        bubble.setTranslationX(Math.max(dp(24), Math.min(root.getWidth() - bubble.getMeasuredWidth() - dp(24), x)));
        bubble.setTranslationY(at[1] - bubble.getMeasuredHeight() - dp(12));
        if (bubble.getAlpha() < 1f) bubble.animate().alpha(1f).setDuration(120).start();
    }

    private void showOverlay() {
        updateProgress();
        overlayShown = true;
        for (View v : new View[]{top, bottom, topScrim, bottomScrim}) v.animate().alpha(1f).translationY(0).setDuration(220).start();
        subtitle.animate().translationY(-dp(96)).setDuration(220).start();
        scheduleHide();
    }

    private void scheduleHide() {
        Ui.MAIN.removeCallbacks(hide);
        if (!audio) Ui.MAIN.postDelayed(hide, OVERLAY_MS);
    }

    private void hideOverlay() {
        if (seekPending >= 0 || !video.isPlaying() || seekTarget >= 0 || scrubbing || panel != null || upNext != null) return;
        fadeOverlay();
    }

    private void fadeOverlay() {
        overlayShown = false;
        top.animate().alpha(0f).translationY(-dp(16)).setDuration(450).start();
        bottom.animate().alpha(0f).translationY(dp(24)).setDuration(450).start();
        topScrim.animate().alpha(0f).setDuration(450).start();
        bottomScrim.animate().alpha(0f).setDuration(450).start();
        subtitle.animate().translationY(0).setDuration(450).start();
    }

    // ---------------------------------------------------------------- audio and subtitles

    private boolean hasTracks() {
        return !sidecars().isEmpty() || count(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) > 1
                || count(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT) > 0
                || count(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE) > 0;
    }

    private MediaPlayer.TrackInfo[] tracks() {
        try {
            return mp == null ? new MediaPlayer.TrackInfo[0] : mp.getTrackInfo();
        } catch (RuntimeException e) {
            return new MediaPlayer.TrackInfo[0];
        }
    }

    private int count(int type) {
        int n = 0;
        for (MediaPlayer.TrackInfo t : tracks()) if (t.getTrackType() == type) n++;
        return n;
    }

    /** Subtitle files beside the video sharing its name: Film.srt, Film.en.srt, Film.rus.srt. */
    private List<String> sidecars() {
        List<String> out = new ArrayList<>();
        String base = stem(path).toLowerCase(Locale.ROOT);
        for (String s : subs) if (stem(s).toLowerCase(Locale.ROOT).startsWith(base)) out.add(s);
        return out;
    }

    private static String stem(String p) {
        String n = p.substring(p.lastIndexOf('/') + 1);
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    /** The launcher's menu look: a frosted list above the band, one focusable row per choice. */
    /** A second ring: audio tracks to one side, subtitles to the other, each its own list. */
    private void openTracksMenu() {
        if (!prepared) return;
        menu = new RadialMenu(this, getString(R.string.player_menu_tracks), "")
                .add(KeyEvent.KEYCODE_DPAD_LEFT, R.drawable.ic_player_audio, getString(R.string.player_audio), false,
                        () -> openPanel(false))
                .add(KeyEvent.KEYCODE_DPAD_RIGHT, R.drawable.ic_player_tracks, getString(R.string.player_subtitles_option), false,
                        () -> openPanel(true));
        Ui.MAIN.removeCallbacks(hide);
        menu.show(root);
    }

    /** The launcher's menu look: a frosted list of either the subtitle or the audio choices. */
    private void openPanel(boolean subtitles) {
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(10), dp(8), dp(10));
        GradientDrawable bg = Ui.rounded(0xF02A2A2E, dp(16));
        bg.setStroke(dp(1), 0x26FFFFFF);
        panel.setBackground(bg);
        panel.setElevation(dp(16));
        List<TextView> rows = new ArrayList<>();

        MediaPlayer.TrackInfo[] all = tracks();
        int selText = selected(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT);
        int selSub = selected(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE);
        boolean anySub = (selText >= 0 || selSub >= 0) && subtitleOn;
        if (subtitles) {
        section(R.string.player_subtitles);
        rows.add(row(!anySub, getString(R.string.off), this::subtitlesOff));
        int n = 0;
        for (int i = 0; i < all.length; i++) {
            int type = all[i].getTrackType();
            if (type != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT && type != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE) continue;
            if (sidecarTracks.contains(i)) continue;
            int track = i;
            rows.add(row(subtitleOn && (i == selText || i == selSub), trackName(subtitleNames, all[i], ++n), () -> pickSubtitle(track)));
        }
        for (String s : sidecars()) {
            Integer loaded = sidecarIndex.get(s);
            boolean on = subtitleOn && loaded != null && (loaded == selText);
            rows.add(row(on, sidecarLabel(s), () -> loadSidecar(s)));
        }
        } else {
            section(R.string.player_audio_tracks);
            int selAudio = selected(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO);
            int k = 0;
            for (int i = 0; i < all.length; i++) {
                if (all[i].getTrackType() != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) continue;
                int track = i;
                rows.add(row(i == selAudio, trackName(audioNames, all[i], ++k), () -> { select(track); activeAudio = track; }));
            }
        }
        for (int i = 0; i < rows.size(); i++) {
            TextView r = rows.get(i);
            r.setNextFocusUpId(rows.get(Math.max(0, i - 1)).getId());
            r.setNextFocusDownId(rows.get(Math.min(rows.size() - 1, i + 1)).getId());
        }
        root.addView(panel, lp(dp(340), -2, Gravity.BOTTOM | Gravity.END, 0, 0, dp(64), dp(150)));
        panel.setAlpha(0f);
        panel.setTranslationY(dp(16));
        panel.animate().alpha(1f).translationY(0).setInterpolator(new DecelerateInterpolator(2f)).setDuration(260).start();
        rows.get(0).requestFocus();
        for (TextView r : rows) if (r.getTag(R.id.checked) != null) { r.requestFocus(); break; }
        Ui.MAIN.removeCallbacks(hide);
        showOverlay();
    }

    private void closePanel() {
        if (panel == null) return;
        View p = panel;
        panel = null;
        p.animate().alpha(0f).translationY(dp(12)).setDuration(160).withEndAction(() -> root.removeView(p)).start();
        scheduleHide();
    }

    private void section(int label) {
        TextView h = Ui.text(this, 10, "sans-serif-medium", 0x99FFFFFF);
        h.setText(getString(label));
        h.setLetterSpacing(0.22f);
        h.setPadding(dp(14), dp(panel.getChildCount() == 0 ? 2 : 12), dp(14), dp(6));
        panel.addView(h);
    }

    private TextView row(boolean checked, String label, Runnable action) {
        TextView r = Ui.text(this, 14, "sans-serif", Color.WHITE);
        r.setText((checked ? "✓   " : "      ") + label);
        r.setId(View.generateViewId());
        r.setSingleLine(true);
        r.setEllipsize(TextUtils.TruncateAt.END);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(14), 0, dp(14), 0);
        r.setFocusable(true);
        r.setClickable(true);
        if (checked) r.setTag(R.id.checked, true); // focus starts on the current choice
        r.setTextColor(Ui.focusColors(Ui.INK, Color.WHITE));
        android.graphics.drawable.StateListDrawable bg = new android.graphics.drawable.StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, Ui.rounded(0xF2FFFFFF, dp(10)));
        bg.addState(new int[]{}, Ui.rounded(0x00000000, dp(10)));
        r.setBackground(bg);
        r.setOnClickListener(v -> { action.run(); closePanel(); });
        panel.addView(r, new LinearLayout.LayoutParams(-1, dp(38)));
        return r;
    }

    private boolean subtitleOn;
    // Each track's own name read from the file, in the player's track order.
    private final List<String> audioNames = new ArrayList<>(), subtitleNames = new ArrayList<>();
    // What the viewer picked, re-applied when a jump reopens the stream with a fresh player.
    private String activeSidecar;
    private int activeText = -1, activeAudio = -1;
    private final List<Integer> sidecarTracks = new ArrayList<>();
    private final java.util.Map<String, Integer> sidecarIndex = new java.util.HashMap<>();

    private int selected(int type) {
        try {
            return mp == null ? -1 : mp.getSelectedTrack(type);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private void select(int track) {
        try {
            mp.selectTrack(track);
        } catch (RuntimeException e) {
            Log.w(Api.TAG, "select track " + track + " failed", e);
        }
    }

    private void pickSubtitle(int track) {
        subtitlesOff();
        select(track);
        subtitleOn = true;
        activeText = track;
    }

    private void subtitlesOff() {
        subtitleOn = false;
        activeText = -1;
        activeSidecar = null;
        for (int type : new int[]{MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT, MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE}) {
            int s = selected(type);
            if (s >= 0) {
                try {
                    mp.deselectTrack(s);
                } catch (RuntimeException ignored) { }
            }
        }
        subtitle.setText("");
        subtitle.setVisibility(View.GONE);
    }

    /**
     * MediaPlayer reads a sidecar only from a local file and only as UTF-8, so the .srt is
     * fetched to the cache first; one that is not valid UTF-8 is read as Windows-1251, which
     * is what Russian subtitles usually are.
     */
    private void loadSidecar(String srt) {
        Integer known = sidecarIndex.get(srt);
        if (known != null) { pickSubtitle(known); activeSidecar = srt; activeText = -1; return; }
        MediaPlayer player = mp;
        String src = api.rawUrl(srt);
        File out = new File(getCacheDir(), "sub-" + Integer.toHexString(srt.hashCode()) + ".srt");
        Ui.IO.execute(() -> {
            try {
                HttpURLConnection c = Api.open(src);
                if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
                byte[] data = Api.bytes(c);
                String text;
                try {
                    text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(data)).toString();
                } catch (CharacterCodingException e) {
                    text = new String(data, Charset.forName("windows-1251"));
                }
                try (FileOutputStream f = new FileOutputStream(out)) {
                    f.write(text.replace("﻿", "").getBytes(StandardCharsets.UTF_8));
                }
                Ui.MAIN.post(() -> {
                    if (isDestroyed() || player != mp) return;
                    try {
                        player.addTimedTextSource(out.getPath(), MediaPlayer.MEDIA_MIMETYPE_TEXT_SUBRIP);
                        MediaPlayer.TrackInfo[] all = tracks();
                        for (int i = all.length - 1; i >= 0; i--) {
                            if (all[i].getTrackType() == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT) {
                                sidecarIndex.put(srt, i);
                                sidecarTracks.add(i);
                                pickSubtitle(i);
                                activeSidecar = srt;
                                activeText = -1;
                                break;
                            }
                        }
                    } catch (IOException | RuntimeException e) {
                        Log.w(Api.TAG, "subtitle " + srt + " failed", e);
                    }
                });
            } catch (IOException e) {
                Log.w(Api.TAG, "subtitle " + srt + " failed", e);
            }
        });
    }

    private String sidecarLabel(String srt) {
        String rest = stem(srt).substring(Math.min(stem(path).length(), stem(srt).length())).replaceAll("^[._ -]+", "");
        String lang = rest.isEmpty() ? "" : new Locale(rest).getDisplayLanguage();
        return (lang.isEmpty() || lang.equalsIgnoreCase(rest) && rest.length() > 3 ? (rest.isEmpty() ? getString(R.string.subtitle_file) : rest) : capital(lang)) + "  ·  .srt";
    }

    /** Asks the server for the file's track names; the player itself reports only languages. */
    private void loadTrackNames() {
        audioNames.clear();
        subtitleNames.clear();
        int at = index;
        String file = path;
        Ui.IO.execute(() -> {
            List<String> audio = new ArrayList<>(), subs = new ArrayList<>();
            try {
                org.json.JSONObject t = api.tracks(file);
                org.json.JSONArray a = t.optJSONArray("audio"), sb = t.optJSONArray("subtitles");
                for (int i = 0; a != null && i < a.length(); i++) audio.add(describe(a.optJSONObject(i), true));
                for (int i = 0; sb != null && i < sb.length(); i++) subs.add(describe(sb.optJSONObject(i), false));
            } catch (IOException e) {
                Log.w(Api.TAG, "track names of " + file + " failed", e);
            }
            Ui.MAIN.post(() -> {
                if (isDestroyed() || at != index) return;
                audioNames.addAll(audio);
                subtitleNames.addAll(subs);
            });
        });
    }

    /** "LostFilm · Русский · EAC3" for audio, "Forced · Русский" for subtitles. */
    private static String describe(org.json.JSONObject t, boolean withCodec) {
        List<String> parts = new ArrayList<>();
        String name = t.optString("name").trim();
        if (!name.isEmpty()) parts.add(name);
        String code = t.optString("language").trim();
        if (!code.isEmpty() && !code.equals("und")) {
            String lang = new Locale(code).getDisplayLanguage();
            if (!lang.isEmpty() && !lang.equalsIgnoreCase(name)) parts.add(capital(lang));
        }
        String codec = t.optString("codec").trim();
        if (withCodec && !codec.isEmpty()) parts.add(codec.toUpperCase(Locale.ROOT));
        return TextUtils.join("  ·  ", parts);
    }

    /** The file's own name for the n-th track of a kind, else the language the player reports. */
    private String trackName(List<String> named, MediaPlayer.TrackInfo t, int n) {
        String name = n <= named.size() ? named.get(n - 1) : "";
        return name.isEmpty() ? language(t, n) : name;
    }

    private String language(MediaPlayer.TrackInfo t, int n) {
        String code = t.getLanguage();
        if (code == null || code.isEmpty() || code.equals("und")) return getString(R.string.track_n, n);
        String name = new Locale(code).getDisplayLanguage();
        return capital(name.isEmpty() ? code : name);
    }

    private static String capital(String s) {
        return s.isEmpty() ? s : s.substring(0, 1).toUpperCase(Locale.getDefault()) + s.substring(1);
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onResume() {
        super.onResume();
        Ui.MAIN.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        Ui.MAIN.removeCallbacks(tick);
        Ui.MAIN.removeCallbacks(playNext);
        remember();
        video.pause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // The surface is gone once we're hidden; start again from the saved point next time.
        if (!isFinishing()) finish();
    }

    private void openElsewhere() {
        if (url == null) return;
        remember();
        MainActivity.openExternal(this, url, Api.mime(path));
    }

    // ---------------------------------------------------------------- resume points

    private static SharedPreferences positions(Context c) {
        return c.getSharedPreferences("positions", MODE_PRIVATE);
    }

    /** A renamed file keeps its resume point. */
    static void movePosition(Context c, String from, String to) {
        long pos = savedPosition(c, from);
        if (pos > 0) positions(c).edit().remove(from).putLong(to, pos).apply();
    }

    static long savedPosition(Context c, String path) {
        return positions(c).getLong(path, 0);
    }

    /** Keeps where we stopped, unless it's the first minute or the credits. */
    private void remember() {
        if (!prepared) return;
        long pos = seekPending >= 0 ? seekPending : video.getCurrentPosition(), dur = duration;
        if (pos < 60_000 || pos > dur * 0.95) forget();
        else positions(this).edit().putLong(path, pos).apply();
    }

    private void forget() {
        positions(this).edit().remove(path).apply();
    }

    private int dp(float v) { return Ui.dp(this, v); }

    private static FrameLayout.LayoutParams lp(int w, int h, int gravity, int l, int t, int r, int b) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h, gravity);
        p.setMargins(l, t, r, b);
        return p;
    }

    private static LinearLayout.LayoutParams llp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(l, t, r, b);
        return p;
    }

    // ---------------------------------------------------------------- drawn pieces

    /** Rounded track: buffered in grey, played in white, a knob at the head that grows when scrubbing. */
    static final class Bar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private float played, buffered, marker = -1;
        private boolean scrubbing;

        Bar(Context c) { super(c); }

        void set(float played, float buffered, boolean scrubbing, float marker) {
            this.marker = marker;
            this.played = Math.max(0, Math.min(1, played));
            this.buffered = buffered;
            this.scrubbing = scrubbing;
            invalidate();
        }

        float knobR() { return getHeight() * (scrubbing ? 0.45f : 0.32f); }

        float knobX(float f) { return knobR() + (getWidth() - 2 * knobR()) * f; }

        @Override
        protected void onDraw(Canvas c) {
            float h = getHeight() * (scrubbing ? 0.34f : 0.24f), top = (getHeight() - h) / 2, rad = h / 2;
            float x0 = knobR(), x1 = getWidth() - knobR(), w = x1 - x0;
            paint.setColor(0x40FFFFFF);
            r.set(x0, top, x1, top + h);
            c.drawRoundRect(r, rad, rad, paint);
            paint.setColor(0x66FFFFFF);
            r.set(x0, top, x0 + w * Math.max(buffered, played), top + h);
            c.drawRoundRect(r, rad, rad, paint);
            paint.setColor(Color.WHITE);
            r.set(x0, top, x0 + w * played, top + h);
            c.drawRoundRect(r, rad, rad, paint);
            if (marker >= 0) { // where playback really is, while the knob is elsewhere
                paint.setColor(0xB3FFFFFF);
                float mx = x0 + w * marker;
                c.drawRect(mx - h * 0.2f, top - h * 0.8f, mx + h * 0.2f, top + h * 1.8f, paint);
                paint.setColor(Color.WHITE);
            }
            paint.setShadowLayer(knobR() / 2, 0, 0, 0x80000000);
            c.drawCircle(knobX(played), getHeight() / 2f, knobR(), paint);
            paint.clearShadowLayer();
        }
    }

    /** A spinning arc for buffering, in place of a text label. */
    static final class Spinner extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final ValueAnimator spin = ValueAnimator.ofFloat(0, 360);

        Spinner(Context c) {
            super(c);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            spin.setDuration(900);
            spin.setRepeatCount(ValueAnimator.INFINITE);
            spin.setInterpolator(new LinearInterpolator());
            spin.addUpdateListener(a -> setRotation((float) a.getAnimatedValue()));
            setAlpha(0f);
        }

        void show(boolean on) {
            if (on && !spin.isStarted()) spin.start();
            animate().alpha(on ? 1f : 0f).setStartDelay(on ? 300 : 0).setDuration(200)
                    .withEndAction(() -> { if (!on) spin.cancel(); }).start();
        }

        @Override
        protected void onDraw(Canvas c) {
            float s = getWidth() * 0.09f;
            paint.setStrokeWidth(s);
            r.set(s, s, getWidth() - s, getHeight() - s);
            paint.setColor(0x33FFFFFF);
            c.drawArc(r, 0, 360, false, paint);
            paint.setColor(Color.WHITE);
            c.drawArc(r, -90, 100, false, paint);
        }
    }

    /** Up next countdown: an arc that closes as the seconds run out, with the seconds inside. */
    static final class Ring extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private float f;
        private long total;

        Ring(Context c) {
            super(c);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            text.setColor(Color.WHITE);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL));
        }

        void run(long ms) {
            total = ms;
            ValueAnimator a = ValueAnimator.ofFloat(0, 1);
            a.setDuration(ms);
            a.setInterpolator(new LinearInterpolator());
            a.addUpdateListener(v -> { f = (float) v.getAnimatedValue(); invalidate(); });
            a.start();
        }

        @Override
        protected void onDraw(Canvas c) {
            float s = getWidth() * 0.07f;
            paint.setStrokeWidth(s);
            r.set(s, s, getWidth() - s, getHeight() - s);
            paint.setColor(0x33FFFFFF);
            c.drawArc(r, 0, 360, false, paint);
            paint.setColor(Color.WHITE);
            c.drawArc(r, -90, 360 * f, false, paint);
            text.setTextSize(getHeight() * 0.38f);
            long left = (long) Math.ceil(total * (1 - f) / 1000f);
            c.drawText(String.valueOf(left), getWidth() / 2f, getHeight() / 2f - (text.descent() + text.ascent()) / 2, text);
        }
    }
}
