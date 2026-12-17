package tv.homemedia.client;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;

/** Modal cards over the browser: rename a file, and look at everything known about one. */
final class Sheets {
    private Sheets() { }

    /** Dimmed backdrop plus a frosted card, centred; Back is handled by whoever shows it. */
    static final class Sheet extends FrameLayout {
        final LinearLayout card;
        Runnable onDismiss;

        Sheet(Context c, int widthDp) {
            super(c);
            setBackgroundColor(0x99000000);
            setClickable(true);
            card = new LinearLayout(c);
            card.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable bg = Ui.rounded(0xF21C1C1E, Ui.dp(c, 24));
            bg.setStroke(Ui.dp(c, 1), 0x26FFFFFF);
            card.setBackground(bg);
            card.setElevation(Ui.dp(c, 24));
            card.setPadding(Ui.dp(c, 32), Ui.dp(c, 26), Ui.dp(c, 32), Ui.dp(c, 26));
            addView(card, new LayoutParams(Ui.dp(c, widthDp), -2, Gravity.CENTER));
        }

        void show(ViewGroup parent) {
            parent.addView(this, new LayoutParams(-1, -1));
            setAlpha(0f);
            animate().alpha(1f).setDuration(180).start();
            card.setTranslationY(Ui.dp(getContext(), 24));
            card.animate().translationY(0).setInterpolator(new DecelerateInterpolator(2f)).setDuration(320).start();
        }

        void dismiss() {
            if (onDismiss != null) { onDismiss.run(); onDismiss = null; }
            animate().alpha(0f).setDuration(160).withEndAction(() -> {
                if (getParent() != null) ((ViewGroup) getParent()).removeView(this);
            }).start();
        }
    }

    interface Renamer {
        /** Renames on the server; returns an error to show, or null on success. */
        String rename(String newName);
    }

    // ---------------------------------------------------------------- rename

    static Sheet rename(Context c, Api.Item it, Renamer renamer, Runnable done) {
        Sheet s = new Sheet(c, 560);
        TextView eye = Ui.text(c, 10, "sans-serif-medium", 0xB3FFFFFF);
        eye.setText(c.getString(it.dir ? R.string.rename_folder : R.string.rename_file));
        eye.setLetterSpacing(0.25f);
        s.card.addView(eye);
        TextView head = Ui.text(c, 30, "sans-serif-thin", Color.WHITE);
        head.setText(R.string.rename);
        s.card.addView(head, llp(c, -2, -2, 0, 2, 0, 16));

        EditText field = new EditText(c);
        field.setSingleLine(true);
        field.setText(it.name);
        field.setTextSize(16);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        field.setPadding(Ui.dp(c, 16), 0, Ui.dp(c, 16), 0);
        field.setTextColor(Ui.focusColors(Ui.INK, Color.WHITE));
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, Ui.rounded(0xF2FFFFFF, Ui.dp(c, 12)));
        bg.addState(new int[]{}, Ui.rounded(0x26FFFFFF, Ui.dp(c, 12)));
        field.setBackground(bg);
        s.card.addView(field, new LinearLayout.LayoutParams(-1, Ui.dp(c, 48)));
        // Only the part before the extension is selected, so typing replaces just that.
        int dot = it.dir ? -1 : it.name.lastIndexOf('.');
        field.setSelection(0, dot > 0 ? dot : it.name.length());

        TextView error = Ui.text(c, 12, "sans-serif-medium", Ui.RED);
        error.setVisibility(View.GONE);
        s.card.addView(error, llp(c, -2, -2, 4, 8, 0, 0));

        LinearLayout buttons = new LinearLayout(c);
        // Focused pills grow a little; the row and the card must not clip them.
        buttons.setClipChildren(false);
        s.card.setClipChildren(false);
        TextView cancel = Ui.pill(c, c.getString(R.string.cancel), null);
        TextView save = Ui.pill(c, c.getString(R.string.rename), "✓");
        for (TextView t : new TextView[]{cancel, save}) t.setTextSize(13);
        buttons.addView(cancel, weighted(c, 0, 10));
        buttons.addView(save, weighted(c, 10, 0));
        s.card.addView(buttons, llp(c, -1, -2, 0, 18, 0, 0));

        Runnable submit = () -> {
            String name = field.getText().toString().trim();
            if (name.isEmpty() || name.equals(it.name)) { s.dismiss(); return; }
            save.setText(R.string.renaming);
            Ui.IO.execute(() -> {
                String err = renamer.rename(name);
                Ui.MAIN.post(() -> {
                    if (err == null) { s.dismiss(); done.run(); return; }
                    save.setText("✓  " + c.getString(R.string.rename));
                    error.setText(err);
                    error.setVisibility(View.VISIBLE);
                    field.requestFocus();
                });
            });
        };
        save.setOnClickListener(v -> submit.run());
        cancel.setOnClickListener(v -> s.dismiss());
        field.setOnEditorActionListener((v, action, ev) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            save.requestFocus();
            submit.run();
            return true;
        });
        field.requestFocus();
        // Bring the keyboard up at once rather than waiting for a second OK.
        Ui.MAIN.postDelayed(() -> {
            InputMethodManager imm = (InputMethodManager) c.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
        }, 350);
        return s;
    }

    // ---------------------------------------------------------------- info

    /** Everything known about a file: what the listing says, then what its own header says. */
    static Sheet info(Context c, Api api, Api.Item it, String folderTitle) {
        Sheet s = new Sheet(c, 820);
        LinearLayout body = new LinearLayout(c);
        s.card.addView(body);

        FrameLayout art = new MainActivity.AspectFrame(c);
        art.setClipToOutline(true);
        art.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), Ui.dp(c, 14)); }
        });
        int color = Ui.colorOf(it.type);
        art.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{darken(color, 0.55f), darken(color, 0.25f)}));
        ImageView icon = new ImageView(c);
        icon.setImageResource(Ui.iconOf(it.type));
        art.addView(icon, new FrameLayout.LayoutParams(Ui.dp(c, 56), Ui.dp(c, 56), Gravity.CENTER));
        ImageView preview = new ImageView(c);
        preview.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout left = new LinearLayout(c);
        left.setOrientation(LinearLayout.VERTICAL);
        left.addView(art, new LinearLayout.LayoutParams(-1, -2));
        TextView name = Ui.text(c, 18, "sans-serif-light", Color.WHITE);
        name.setText(it.name);
        name.setMaxLines(4);
        name.setEllipsize(TextUtils.TruncateAt.END);
        left.addView(name, llp(c, -1, -2, 2, 14, 0, 0));
        body.addView(left, new LinearLayout.LayoutParams(0, -2, 0.42f));

        LinearLayout facts = new LinearLayout(c);
        facts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(0, -2, 0.58f);
        fl.leftMargin = Ui.dp(c, 30);
        body.addView(facts, fl);

        List<String[]> base = new ArrayList<>();
        base.add(new String[]{c.getString(R.string.meta_kind), kind(c, it)});
        if (!it.dir) base.add(new String[]{c.getString(R.string.meta_size),
                Ui.size(it.size) + "  ·  " + String.format(Locale.getDefault(), "%,d", it.size) + " B"});
        base.add(new String[]{c.getString(R.string.meta_modified), Ui.date(it.modified) + "  " +
                android.text.format.DateFormat.getTimeFormat(c).format(new java.util.Date(it.modified))});
        base.add(new String[]{c.getString(R.string.meta_folder), folderTitle});
        addFacts(c, facts, base);
        TextView reading = Ui.text(c, 11, "sans-serif-medium", 0x80FFFFFF);
        reading.setText(R.string.meta_reading);
        facts.addView(reading, llp(c, -2, -2, 0, 12, 0, 0));

        Ui.IO.execute(() -> {
            List<String[]> more = new ArrayList<>();
            Bitmap frame = null;
            try {
                if ("image".equals(it.type)) frame = imageFacts(c, api, it, more);
                else if ("video".equals(it.type) || "audio".equals(it.type)) frame = mediaFacts(c, api, it, more);
                else if (it.dir) {
                    Api.Page p = api.page(it.path, Api.SORT_NAME, 0, 1, null);
                    more.add(new String[]{c.getString(R.string.meta_contains),
                            c.getResources().getQuantityString(R.plurals.folders, p.dirs, p.dirs) + "  ·  "
                                    + c.getResources().getQuantityString(R.plurals.files, p.total - p.dirs, p.total - p.dirs)});
                }
            } catch (IOException | RuntimeException e) {
                android.util.Log.w(Api.TAG, "metadata of " + it.path + " failed", e);
            }
            Bitmap f = frame;
            Ui.MAIN.post(() -> {
                facts.removeView(reading);
                addFacts(c, facts, more);
                if (f != null) {
                    preview.setAlpha(0f);
                    preview.setImageBitmap(f);
                    preview.animate().alpha(1f).setDuration(300).start();
                }
            });
        });
        return s;
    }

    /** EXIF straight from the stream: ExifInterface stops at the image data, so only the header is read. */
    private static Bitmap imageFacts(Context c, Api api, Api.Item it, List<String[]> out) throws IOException {
        HttpURLConnection conn = Api.open(api.rawUrl(it.path));
        try (InputStream in = conn.getInputStream()) {
            ExifInterface x = new ExifInterface(in);
            int w = x.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, x.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0));
            int h = x.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, x.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0));
            if (w > 0 && h > 0) out.add(new String[]{c.getString(R.string.meta_dimensions),
                    w + " × " + h + "  ·  " + String.format(Locale.getDefault(), "%.1f MP", w * h / 1e6)});
            put(out, c.getString(R.string.meta_taken), taken(c, x.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)));
            String camera = join(x.getAttribute(ExifInterface.TAG_MAKE), x.getAttribute(ExifInterface.TAG_MODEL));
            put(out, c.getString(R.string.meta_camera), camera);
            List<String> shot = new ArrayList<>();
            double fn = x.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0);
            if (fn > 0) shot.add(String.format(Locale.ROOT, "ƒ/%.1f", fn));
            double ex = x.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0);
            if (ex > 0) shot.add(ex >= 1 ? String.format(Locale.ROOT, "%.1f s", ex) : "1/" + Math.round(1 / ex) + " s");
            String iso = x.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS);
            if (iso != null) shot.add("ISO " + iso);
            double focal = x.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0);
            if (focal > 0) shot.add(String.format(Locale.ROOT, "%.0f mm", focal));
            if (!shot.isEmpty()) out.add(new String[]{c.getString(R.string.meta_exposure), TextUtils.join("  ·  ", shot)});
            float[] ll = new float[2];
            if (x.getLatLong(ll)) put(out, c.getString(R.string.meta_location),
                    String.format(Locale.ROOT, "%.5f, %.5f", ll[0], ll[1]));
        } finally {
            conn.disconnect();
        }
        // The server's thumbnail is already turned by the orientation tag.
        HttpURLConnection t = Api.open(api.thumbUrl(it.path));
        if (t.getResponseCode() != 200) return null;
        byte[] b = Api.bytes(t);
        return BitmapFactory.decodeByteArray(b, 0, b.length);
    }

    /** MediaMetadataRetriever reads a remote file's header with ranged requests. */
    private static Bitmap mediaFacts(Context c, Api api, Api.Item it, List<String[]> out) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(api.rawUrl(it.path), new HashMap<>());
            String dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            long ms = dur == null ? 0 : Long.parseLong(dur);
            if (ms > 0) out.add(new String[]{c.getString(R.string.meta_duration), Ui.clock(ms)});
            String w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            if (w != null && h != null) out.add(new String[]{c.getString(R.string.meta_resolution), w + " × " + h});
            String bit = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE);
            if (bit != null) out.add(new String[]{c.getString(R.string.meta_bitrate),
                    String.format(Locale.getDefault(), "%.1f Mbit/s", Long.parseLong(bit) / 1e6)});
            put(out, c.getString(R.string.meta_format), r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE));
            put(out, c.getString(R.string.meta_title), r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE));
            put(out, c.getString(R.string.meta_artist), r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST));
            put(out, c.getString(R.string.meta_album), r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM));
            put(out, c.getString(R.string.meta_year), r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR));
            if ("audio".equals(it.type)) {
                byte[] pic = r.getEmbeddedPicture();
                return pic == null ? null : BitmapFactory.decodeByteArray(pic, 0, pic.length);
            }
            // A frame a tenth of the way in: the opening seconds are usually black.
            Bitmap f = r.getFrameAtTime(ms * 100, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (f != null && f.getWidth() > 1280) {
                f = Bitmap.createScaledBitmap(f, 960, 960 * f.getHeight() / f.getWidth(), true);
            }
            return f;
        } catch (RuntimeException e) {
            android.util.Log.w(Api.TAG, "metadata of " + it.path + " failed", e);
            return null;
        } finally {
            try {
                r.release();
            } catch (IOException | RuntimeException ignored) { }
        }
    }

    private static void addFacts(Context c, LinearLayout into, List<String[]> facts) {
        for (String[] f : facts) {
            TextView k = Ui.text(c, 10, "sans-serif-medium", 0x99FFFFFF);
            k.setText(f[0].toUpperCase(Locale.getDefault()));
            k.setLetterSpacing(0.22f);
            into.addView(k, llp(c, -2, -2, 0, into.getChildCount() == 0 ? 0 : 12, 0, 3));
            TextView v = Ui.text(c, 14, "sans-serif", Color.WHITE);
            v.setText(f[1]);
            v.setMaxLines(2);
            v.setEllipsize(TextUtils.TruncateAt.END);
            into.addView(v);
            if (into.getChildCount() > 2) {
                k.setAlpha(0f);
                v.setAlpha(0f);
                k.animate().alpha(1f).setDuration(250).start();
                v.animate().alpha(1f).setDuration(250).start();
            }
        }
    }

    /** EXIF writes "2026:08:02 18:53:18"; shown in the TV's own date and time format. */
    private static String taken(Context c, String exif) {
        if (exif == null) return null;
        try {
            java.util.Date d = new java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.ROOT).parse(exif);
            return Ui.date(d.getTime()) + "  " + android.text.format.DateFormat.getTimeFormat(c).format(d);
        } catch (java.text.ParseException e) {
            return exif;
        }
    }

    private static void put(List<String[]> out, String key, String value) {
        if (value != null && !value.trim().isEmpty()) out.add(new String[]{key, value.trim()});
    }

    private static String join(String a, String b) {
        if (a == null) return b;
        if (b == null || b.toLowerCase(Locale.ROOT).startsWith(a.toLowerCase(Locale.ROOT))) return b == null ? a : b;
        return a + " " + b;
    }

    private static String kind(Context c, Api.Item it) {
        switch (it.type) {
            case "dir": return c.getString(R.string.kind_folder);
            case "video": return c.getString(R.string.kind_video) + (it.ext.isEmpty() ? "" : "  ·  " + it.ext.substring(1).toUpperCase(Locale.ROOT));
            case "audio": return c.getString(R.string.kind_audio) + (it.ext.isEmpty() ? "" : "  ·  " + it.ext.substring(1).toUpperCase(Locale.ROOT));
            case "image": return c.getString(R.string.kind_image) + (it.ext.isEmpty() ? "" : "  ·  " + it.ext.substring(1).toUpperCase(Locale.ROOT));
            default: return it.ext.isEmpty() ? c.getString(R.string.kind_other) : it.ext.substring(1).toUpperCase(Locale.ROOT);
        }
    }

    private static int darken(int c, float f) {
        return Color.rgb(Math.round(Color.red(c) * f), Math.round(Color.green(c) * f), Math.round(Color.blue(c) * f));
    }

    private static LinearLayout.LayoutParams llp(Context c, int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(Ui.dp(c, l), Ui.dp(c, t), Ui.dp(c, r), Ui.dp(c, b));
        return p;
    }

    private static LinearLayout.LayoutParams weighted(Context c, int l, int r) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, Ui.dp(c, 42), 1f);
        p.setMargins(Ui.dp(c, l), 0, Ui.dp(c, r), 0);
        return p;
    }
}
