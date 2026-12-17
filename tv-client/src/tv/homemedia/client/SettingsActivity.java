package tv.homemedia.client;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.Locale;

/** Where the server is set: address, account, hidden files, and a connection test. */
public class SettingsActivity extends Activity {

    private EditText url, token;
    private TextView hiddenRow, result, trashRow;
    private boolean trashConfirm;
    private Api.TrashInfo trash;
    private boolean hidden;
    private Api api;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        api = new Api(this);
        hidden = api.showHidden();
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        Ui.backdrop(this, root);
        View glow = new View(this);
        Ui.setGlow(glow, Ui.GRAY);
        root.addView(glow, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout cols = new LinearLayout(this);
        cols.setPadding(dp(48), dp(36), dp(48), dp(30));
        root.addView(cols, new FrameLayout.LayoutParams(-1, -1));

        // Left: the header, like the browser's.
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        TextView eye = Ui.text(this, 10, "sans-serif-medium", 0xB3FFFFFF);
        eye.setText(R.string.settings_eyebrow);
        eye.setLetterSpacing(0.25f);
        left.addView(eye);
        TextView title = Ui.text(this, 44, "sans-serif-thin", Color.WHITE);
        title.setText(R.string.settings_title);
        title.setIncludeFontPadding(false);
        left.addView(title, llp(-2, -2, 0, dp(4), 0, dp(10)));
        TextView note = Ui.text(this, 13, "sans-serif-light", 0xB3FFFFFF);
        note.setText(R.string.settings_note);
        left.addView(note, llp(-1, -2, 0, 0, dp(24), 0));
        View spacer = new View(this);
        left.addView(spacer, new LinearLayout.LayoutParams(-1, 0, 1f));
        TextView version = Ui.text(this, 10, "sans-serif-medium", 0x66FFFFFF);
        version.setLetterSpacing(0.22f);
        try {
            version.setText(getString(R.string.version, getPackageManager().getPackageInfo(getPackageName(), 0).versionName));
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) { }
        left.addView(version);
        cols.addView(left, new LinearLayout.LayoutParams(0, -1, 0.36f));

        // Right: the form in the frosted band.
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setBackground(Ui.band(this));
        form.setPadding(dp(28), dp(20), dp(28), dp(22));
        url = field(form, R.string.server, api.server(), InputType.TYPE_TEXT_VARIATION_URI);
        url.setHint(R.string.server_url_hint);
        token = field(form, R.string.token, "", InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setHint(api.token().isEmpty() ? R.string.token_none : R.string.token_keep);
        token.setImeOptions(EditorInfo.IME_ACTION_DONE);

        hiddenRow = row(form, "", () -> { hidden = !hidden; updateHidden(); });
        updateHidden();

        LinearLayout buttons = new LinearLayout(this);
        // Focused pills grow a little; the row and the band must not clip them.
        buttons.setClipChildren(false);
        buttons.setClipToPadding(false);
        form.setClipChildren(false);
        form.setClipToPadding(false);
        TextView test = Ui.pill(this, getString(R.string.test), "◎");
        TextView save = Ui.pill(this, getString(R.string.save), "✓");
        for (TextView t : new TextView[]{test, save}) t.setTextSize(13);
        buttons.addView(test, llp(0, dp(40), 0, 0, dp(10), 0));
        ((LinearLayout.LayoutParams) test.getLayoutParams()).weight = 1;
        buttons.addView(save, llp(0, dp(40), dp(10), 0, 0, 0));
        ((LinearLayout.LayoutParams) save.getLayoutParams()).weight = 1;
        form.addView(buttons, llp(-1, -2, 0, dp(16), 0, 0));

        result = Ui.text(this, 12, "sans-serif-medium", 0xB3FFFFFF);
        result.setGravity(Gravity.CENTER);
        form.addView(result, llp(-1, dp(28), 0, dp(10), 0, 0));

        row(form, "↺   " + getString(R.string.clear_resume), () -> {
            getSharedPreferences("positions", MODE_PRIVATE).edit().clear().apply();
            Toast.makeText(this, R.string.cleared, Toast.LENGTH_SHORT).show();
        });

        trashRow = row(form, "", this::onTrash);
        trashRow.setOnFocusChangeListener((v, has) -> { if (!has && trashConfirm) { trashConfirm = false; showTrash(); } });
        loadTrash();

        test.setOnClickListener(v -> runTest());
        save.setOnClickListener(v -> {
            Api.save(this, url.getText().toString(), token(), hidden);
            finish();
        });
        token.setOnEditorActionListener((v, action, ev) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            test.requestFocus();
            runTest();
            return true;
        });

        cols.addView(form, new LinearLayout.LayoutParams(0, -2, 0.64f));
        setContentView(root);
        (api.configured() ? save : url).requestFocus();

        form.setAlpha(0f);
        form.setTranslationY(dp(24));
        form.animate().alpha(1f).translationY(0).setInterpolator(new DecelerateInterpolator(2f)).setDuration(450).start();
    }

    /** An empty token field keeps the saved one, so the form never shows it. */
    private String token() {
        String t = token.getText().toString();
        return t.isEmpty() ? api.token() : t;
    }

    private void runTest() {
        result.setTextColor(0xB3FFFFFF);
        result.setText(R.string.testing);
        String u = url.getText().toString(), t = token();
        Ui.IO.execute(() -> {
            String msg;
            boolean ok = false;
            try {
                msg = getString(R.string.test_ok, Api.test(u, t));
                ok = true;
            } catch (Api.AuthException e) {
                msg = getString(R.string.test_auth);
            } catch (IOException e) {
                msg = getString(R.string.test_unreachable);
            }
            String m = msg;
            boolean good = ok;
            Ui.MAIN.post(() -> {
                if (isDestroyed()) return;
                result.setTextColor(good ? Ui.GREEN : Ui.RED);
                result.setText(m);
            });
        });
    }

    private void loadTrash() {
        trashRow.setText("🗑   …");
        Api current = new Api(this);
        Ui.IO.execute(() -> {
            Api.TrashInfo t = null;
            try {
                t = current.trashInfo();
            } catch (IOException ignored) { }
            Api.TrashInfo info = t;
            Ui.MAIN.post(() -> {
                if (isDestroyed()) return;
                trash = info;
                showTrash();
            });
        });
    }

    private void showTrash() {
        String text;
        if (trash == null) text = getString(R.string.trash_empty);
        else if (!trash.writable) text = getString(R.string.trash_read_only);
        else if (trash.files == 0) text = getString(R.string.trash_empty);
        else text = getString(R.string.trash_row, getResources().getQuantityString(R.plurals.trash_files,
                trash.files, trash.files, Ui.size(trash.bytes)), trash.keepDays);
        trashRow.setText("🗑   " + (trashConfirm ? getString(R.string.trash_confirm) : text));
        trashRow.setTextColor(trashConfirm ? Ui.focusColors(Ui.RED, Ui.RED) : Ui.focusColors(Ui.INK, Color.WHITE));
    }

    /** Empties the server's trash now, after a second OK; it also empties itself after a while. */
    private void onTrash() {
        if (trash == null || !trash.writable || trash.files == 0) return;
        if (!trashConfirm) {
            trashConfirm = true;
            showTrash();
            return;
        }
        trashConfirm = false;
        Api current = new Api(this);
        Ui.IO.execute(() -> {
            boolean ok = true;
            try {
                current.emptyTrash();
            } catch (IOException e) {
                ok = false;
            }
            boolean done = ok;
            Ui.MAIN.post(() -> {
                if (isDestroyed()) return;
                Toast.makeText(this, done ? R.string.trash_emptied : R.string.write_failed, Toast.LENGTH_SHORT).show();
                loadTrash();
            });
        });
    }

    private void updateHidden() {
        hiddenRow.setText("◐   " + getString(R.string.show_hidden) + "   ·   " + getString(hidden ? R.string.on : R.string.off));
    }

    /** Label plus field; the field turns white with dark text when focused, like a focused row. */
    private EditText field(LinearLayout parent, int label, String value, int variation) {
        TextView l = Ui.text(this, 10, "sans-serif-medium", 0x99FFFFFF);
        l.setText(getString(label).toUpperCase(Locale.getDefault()));
        l.setLetterSpacing(0.22f);
        parent.addView(l, llp(-2, -2, dp(4), dp(8), 0, dp(6)));

        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setText(value);
        e.setTextSize(15);
        e.setInputType(InputType.TYPE_CLASS_TEXT | variation);
        // A password field switches to monospace; keep the app's typeface.
        e.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
        e.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        e.setPadding(dp(16), 0, dp(16), 0);
        e.setTextColor(Ui.focusColors(Ui.INK, Color.WHITE));
        e.setHintTextColor(Ui.focusColors(0x80111111, 0x66FFFFFF));
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, Ui.rounded(0xF2FFFFFF, dp(12)));
        bg.addState(new int[]{}, Ui.rounded(0x26FFFFFF, dp(12)));
        e.setBackground(bg);
        parent.addView(e, llp(-1, dp(44), 0, 0, 0, 0));
        return e;
    }

    /** A focusable row like the launcher's menu rows. */
    private TextView row(LinearLayout parent, String label, Runnable action) {
        TextView r = Ui.text(this, 13, "sans-serif", Color.WHITE);
        r.setText(label);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), 0, dp(16), 0);
        r.setFocusable(true);
        r.setClickable(true);
        r.setTextColor(Ui.focusColors(Ui.INK, Color.WHITE));
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, Ui.rounded(0xF2FFFFFF, dp(12)));
        bg.addState(new int[]{}, Ui.rounded(0x14FFFFFF, dp(12)));
        r.setBackground(bg);
        r.setOnClickListener(v -> action.run());
        parent.addView(r, llp(-1, dp(40), 0, dp(14), 0, 0));
        return r;
    }

    private int dp(float v) { return Ui.dp(this, v); }

    private static LinearLayout.LayoutParams llp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(l, t, r, b);
        return p;
    }
}
