package tv.homemedia.client;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Folder browser in the launcher's style: header and pills on top, the folder in a frosted band
 * on the left, paged in as you scroll, and the focused item's details on the right.
 */
public class MainActivity extends Activity {

    private Api api;
    private FrameLayout root, page;
    private RadialMenu menu;
    private Sheets.Sheet sheet;
    private View glow;
    private int glowColor = Ui.BLUE;
    private ValueAnimator glowAnim;

    // Browser state.
    private String path = "/";
    private final List<Api.Item> items = new ArrayList<>();
    private ListView list;
    private Adapter adapter;
    private TextView eyebrow, title, crumb, status, sortPill, filterPill;
    // video, image or audio while the folder is filtered to one kind; null shows everything.
    private String filter;
    private FrameLayout art;
    private ImageView artIcon, artThumb;
    private TextView detailName, detailMeta, detailHint;
    static final int PAGE = 60, PREFETCH = 15;
    private int loadSeq, total, dirCount, animateFrom = Integer.MAX_VALUE;
    private boolean loadingMore;
    private final java.util.BitSet animated = new java.util.BitSet();
    private TextView counter;
    private final Runnable hideCounter = () -> counter.animate().alpha(0f).setDuration(400).start();
    private boolean failed, needsSettings, browsing, resumed;
    private SharedPreferences ui;

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        api = new Api(this);
        ui = getSharedPreferences("ui", MODE_PRIVATE);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        Ui.backdrop(this, root);
        glow = new View(this);
        root.addView(glow, new FrameLayout.LayoutParams(-1, -1));
        Ui.setGlow(glow, glowColor);
        page = new FrameLayout(this);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        showBrowser();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Back from the player: pick up new downloads and the updated resume point.
        api = new Api(this); // Settings may have changed the server
        if (browsing && resumed) {
            Api.Item sel = selected();
            load(path, sel != null ? sel.path : null);
        }
        resumed = true;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        // The ring is modal: every key goes to it, and the held OK that opened it is ignored.
        if (menu != null && menu.showing()) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) menu.onKey(e.getKeyCode(), e);
            return true;
        }
        if (sheet != null && e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP) sheet.dismiss();
            return true;
        }
        if (browsing && failed && e.getAction() == KeyEvent.ACTION_DOWN && isOk(e.getKeyCode())) {
            if (needsSettings) startActivity(new Intent(this, SettingsActivity.class));
            else load(path, null);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (browsing && list.hasFocus()) {
            switch (code) {
                case KeyEvent.KEYCODE_PAGE_DOWN: case KeyEvent.KEYCODE_CHANNEL_DOWN: case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                    jump(10);
                    return true;
                case KeyEvent.KEYCODE_PAGE_UP: case KeyEvent.KEYCODE_CHANNEL_UP: case KeyEvent.KEYCODE_MEDIA_REWIND:
                    jump(-10);
                    return true;
                default:
            }
        }
        if (browsing && code == KeyEvent.KEYCODE_MENU) {
            Api.Item it = selected();
            if (it != null) openFileMenu(it);
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    public void onBackPressed() {
        if (browsing && !list.hasFocus() && !items.isEmpty()) { list.requestFocus(); return; }
        if (browsing && !path.equals("/")) { load(parent(path), path); return; }
        super.onBackPressed();
    }

    static boolean isOk(int code) {
        return code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER;
    }

    // ---------------------------------------------------------------- browser

    private void showBrowser() {
        browsing = true;

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(48), dp(36), dp(48), dp(30));
        col.setClipChildren(false);
        col.setClipToPadding(false);
        page.addView(col, new FrameLayout.LayoutParams(-1, -1));

        FrameLayout header = new FrameLayout(this);
        header.setClipChildren(false);
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        eyebrow = Ui.text(this, 10, "sans-serif-medium", 0xB3FFFFFF);
        eyebrow.setLetterSpacing(0.25f);
        eyebrow.setSingleLine(true);
        left.addView(eyebrow);
        title = Ui.text(this, 44, "sans-serif-thin", Color.WHITE);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setIncludeFontPadding(false);
        left.addView(title, llp(-2, -2, 0, dp(4), 0, dp(6)));
        crumb = Ui.text(this, 10, "sans-serif-medium", 0x99FFFFFF);
        crumb.setLetterSpacing(0.22f);
        crumb.setSingleLine(true);
        crumb.setEllipsize(TextUtils.TruncateAt.START);
        left.addView(crumb);
        for (TextView t : new TextView[]{eyebrow, title, crumb}) t.setShadowLayer(dp(10), 0, dp(1), 0xB3000000);
        header.addView(left, new FrameLayout.LayoutParams(dp(620), -2, Gravity.START | Gravity.TOP));

        LinearLayout right = new LinearLayout(this);
        right.setClipChildren(false);
        filterPill = Ui.pill(this, "", "▾");
        filterPill.setOnClickListener(v -> openFilterMenu());
        filterPill.setVisibility(View.GONE);
        sortPill = Ui.pill(this, "", "⇅");
        updateSortPill();
        sortPill.setOnClickListener(v -> {
            ui.edit().putInt("sort", (ui.getInt("sort", 0) + 1) % 3).apply();
            updateSortPill();
            load(path, null);
        });
        TextView refresh = Ui.pill(this, getString(R.string.refresh), "↻");
        refresh.setOnClickListener(v -> load(path, null));
        TextView settings = Ui.pill(this, getString(R.string.settings), "⚙");
        settings.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        right.addView(filterPill, llp(-2, dp(30), dp(10), 0, 0, 0));
        right.addView(sortPill, llp(-2, dp(30), dp(10), 0, 0, 0));
        right.addView(refresh, llp(-2, dp(30), dp(10), 0, 0, 0));
        right.addView(settings, llp(-2, dp(30), dp(10), 0, 0, 0));
        header.addView(right, new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.TOP));
        col.addView(header, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout body = new LinearLayout(this);
        body.setClipChildren(false);
        body.setClipToPadding(false);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(-1, 0, 1f);
        bodyLp.topMargin = dp(24);
        col.addView(body, bodyLp);

        FrameLayout bandBox = new FrameLayout(this);
        bandBox.setBackground(Ui.band(this));
        bandBox.setPadding(dp(10), dp(10), dp(10), dp(10));
        body.addView(bandBox, new LinearLayout.LayoutParams(0, -1, 0.6f));

        list = new ListView(this);
        list.setDivider(null);
        // White only while the list has focus; with focus on the pills the row it will return
        // to stays marked in glass, and its text is light again, so white-on-white never shows.
        android.graphics.drawable.StateListDrawable selector = new android.graphics.drawable.StateListDrawable();
        selector.addState(new int[]{android.R.attr.state_focused}, Ui.rounded(0xF2FFFFFF, dp(12)));
        selector.addState(new int[]{}, Ui.rounded(0x1FFFFFFF, dp(12)));
        list.setSelector(selector);
        list.setDrawSelectorOnTop(false);
        list.setVerticalScrollBarEnabled(false);
        list.setOverScrollMode(View.OVER_SCROLL_NEVER);
        list.setItemsCanFocus(false);
        adapter = new Adapter();
        list.setAdapter(adapter);
        list.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos >= items.size()) return;
                showDetail(items.get(pos));
                showCounter(pos);
                if (pos >= items.size() - PREFETCH) loadMore();
            }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });
        list.setOnItemClickListener((p, v, pos, id) -> { if (pos < items.size()) open(items.get(pos)); });
        // Holding OK on a row opens the ring: rename, info, delete.
        list.setOnItemLongClickListener((p, v, pos, id) -> {
            if (pos < items.size()) openFileMenu(items.get(pos));
            return true;
        });
        bandBox.addView(list, new FrameLayout.LayoutParams(-1, -1));

        status = Ui.text(this, 13, "sans-serif-light", 0xB3FFFFFF);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(40), 0, dp(40), 0);
        bandBox.addView(status, new FrameLayout.LayoutParams(-1, -1));

        counter = Ui.text(this, 11, "sans-serif-medium", Color.WHITE);
        counter.setPadding(dp(12), dp(5), dp(12), dp(5));
        counter.setBackground(Ui.rounded(0xB3000000, dp(14)));
        counter.setAlpha(0f);
        FrameLayout.LayoutParams cLp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        cLp.setMargins(0, 0, dp(10), dp(8));
        bandBox.addView(counter, cLp);

        LinearLayout detail = new LinearLayout(this);
        detail.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(0, -1, 0.4f);
        dLp.leftMargin = dp(32);
        body.addView(detail, dLp);

        art = new AspectFrame(this);
        art.setClipToOutline(true);
        art.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(14)); }
        });
        artIcon = new ImageView(this);
        art.addView(artIcon, new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER));
        artThumb = new ImageView(this);
        artThumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.addView(artThumb, new FrameLayout.LayoutParams(-1, -1));
        art.setElevation(dp(10));
        detail.addView(art, new LinearLayout.LayoutParams(-1, -2));

        detailName = Ui.text(this, 22, "sans-serif-light", Color.WHITE);
        detailName.setMaxLines(3);
        detailName.setEllipsize(TextUtils.TruncateAt.END);
        detail.addView(detailName, llp(-1, -2, dp(2), dp(18), 0, 0));
        detailMeta = Ui.text(this, 10, "sans-serif-medium", 0x99FFFFFF);
        detailMeta.setLetterSpacing(0.18f);
        detailMeta.setLineSpacing(dp(4), 1f);
        detail.addView(detailMeta, llp(-1, -2, dp(2), dp(10), 0, 0));
        detailHint = Ui.text(this, 11, "sans-serif-medium", 0xE6FFFFFF);
        detailHint.setPadding(dp(14), dp(7), dp(14), dp(7));
        android.graphics.drawable.GradientDrawable hintBg = Ui.rounded(0x33FFFFFF, dp(16));
        hintBg.setStroke(dp(1), 0x1FFFFFFF);
        detailHint.setBackground(hintBg);
        detail.addView(detailHint, llp(-2, -2, 0, dp(18), 0, 0));

        // Entrance, as the launcher's: header drops in, the band and the detail rise.
        header.setAlpha(0f);
        header.setTranslationY(-dp(12));
        header.animate().alpha(1f).translationY(0).setDuration(500).setStartDelay(60).start();
        body.setAlpha(0f);
        body.setTranslationY(dp(24));
        body.animate().alpha(1f).translationY(0).setInterpolator(new DecelerateInterpolator(2f))
                .setDuration(500).setStartDelay(140).start();

        load(ui.getString("path", "/"), null);
    }

    private void updateSortPill() {
        int[] names = {R.string.sort_name, R.string.sort_date, R.string.sort_size};
        sortPill.setText("⇅  " + getString(names[sortMode()]));
    }

    private int sortMode() { return ui.getInt("sort", Api.SORT_NAME); }

    /**
     * Lists the first page of `p`; selects `selectPath` (the folder we came back from, or the row
     * we were on), loading as many pages as it takes to reach it.
     */
    private void load(String p, String selectPath) {
        if (!p.equals(path) && filter != null) { filter = null; updateFilterPill(); } // a filter is per folder
        String kind = filter;
        int seq = ++loadSeq;
        loadingMore = false;
        String keep = selectPath != null ? selectPath
                : p.equals(path) && selected() != null ? selected().path : null;
        int sort = sortMode();
        if (items.isEmpty()) showStatus(getString(R.string.loading));
        Ui.IO.execute(() -> {
            Api.Page got = null;
            IOException err = null;
            try {
                got = api.page(p, sort, 0, PAGE, keep, kind);
            } catch (IOException e) {
                err = e;
            }
            Api.Page g = got;
            IOException x = err;
            Ui.MAIN.post(() -> {
                if (seq != loadSeq || isDestroyed() || !browsing) return;
                if (x != null && !p.equals("/") && x.getMessage() != null && x.getMessage().contains("404")) {
                    load("/", null); // the remembered folder was deleted or renamed
                    return;
                }
                if (x != null) {
                    failed = true;
                    items.clear();
                    total = 0;
                    adapter.notifyDataSetChanged();
                    Log.w(Api.TAG, "list " + p + " failed", x);
                    needsSettings = x instanceof Api.AuthException || !api.configured();
                    showStatus(!api.configured() ? getString(R.string.not_configured)
                            : needsSettings ? getString(R.string.sign_in_failed, api.server())
                            : getString(R.string.unreachable, api.server()));
                    return;
                }
                failed = false;
                needsSettings = false;
                boolean sameFolder = p.equals(path) && !items.isEmpty();
                path = p;
                ui.edit().putString("path", p).apply();
                items.clear();
                items.addAll(g.items);
                total = g.total;
                dirCount = g.dirs;
                animated.clear();
                animateFrom = sameFolder ? items.size() : 0; // a new folder's rows rise in
                adapter.notifyDataSetChanged();
                updateHeader();
                if (items.isEmpty()) {
                    showStatus(kind == null ? getString(R.string.empty) : getString(R.string.empty_filtered, kindLabel(kind).toLowerCase(Locale.getDefault())));
                    showFolderDetail();
                } else {
                    status.setVisibility(View.GONE);
                    select(keep, 0);
                }
            });
        });
    }

    /** The next page, fetched when the selection nears the end or the loader row comes into view. */
    private void loadMore() {
        if (loadingMore || failed || items.size() >= total) return;
        loadingMore = true;
        int seq = loadSeq, from = items.size(), sort = sortMode();
        String p = path, kind = filter;
        Ui.IO.execute(() -> {
            Api.Page got = null;
            try {
                got = api.page(p, sort, from, PAGE, null, kind);
            } catch (IOException e) {
                Log.w(Api.TAG, "page " + from + " of " + p + " failed", e);
            }
            Api.Page g = got;
            Ui.MAIN.post(() -> {
                if (seq != loadSeq || isDestroyed()) return;
                loadingMore = false;
                if (g == null) return; // the loader row stays, and the next move retries
                animateFrom = items.size();
                items.addAll(g.items);
                total = g.total;
                adapter.notifyDataSetChanged();
            });
        });
    }

    private void select(String selectPath, int fallback) {
        int pos = fallback;
        for (int i = 0; selectPath != null && i < items.size(); i++) {
            if (items.get(i).path.equals(selectPath)) { pos = i; break; }
        }
        pos = Math.max(0, Math.min(pos, items.size() - 1));
        list.requestFocus();
        list.setSelection(pos);
        if (!items.isEmpty()) showDetail(items.get(pos));
    }

    /** Page Down / Channel Down and friends: ten rows at a time through a long folder. */
    private void jump(int rows) {
        int pos = Math.max(0, Math.min(items.size() - 1, list.getSelectedItemPosition() + rows));
        list.setSelection(pos);
    }

    private Api.Item selected() {
        if (list == null) return null;
        int pos = list.getSelectedItemPosition();
        return pos >= 0 && pos < items.size() ? items.get(pos) : null;
    }

    private void showStatus(String s) {
        status.setText(s);
        status.setVisibility(View.VISIBLE);
    }

    /** "124 / 2,381" in the band's corner while moving through a long folder. */
    private void showCounter(int pos) {
        if (total <= PAGE) return;
        counter.setText(String.format(Locale.getDefault(), "%,d / %,d", pos + 1, total));
        counter.animate().alpha(1f).setDuration(150).start();
        Ui.MAIN.removeCallbacks(hideCounter);
        Ui.MAIN.postDelayed(hideCounter, 1400);
    }

    private void updateHeader() {
        if (filter != null) {
            eyebrow.setText(kindLabel(filter).toUpperCase(Locale.getDefault()) + "  ·  " + total);
        } else eyebrow.setText(getResources().getQuantityString(R.plurals.folders, dirCount, dirCount) + "  ·  "
                + getResources().getQuantityString(R.plurals.files, total - dirCount, total - dirCount));
        title.setText(path.equals("/") ? getString(R.string.root) : path.substring(path.lastIndexOf('/') + 1));
        StringBuilder sb = new StringBuilder(getString(R.string.root));
        for (String seg : path.split("/")) if (!seg.isEmpty()) sb.append("  /  ").append(seg);
        crumb.setText(sb.toString().toUpperCase(Locale.getDefault()));
        crumb.setVisibility(path.equals("/") ? View.INVISIBLE : View.VISIBLE); // the title already says it
    }

    // ---------------------------------------------------------------- detail panel

    private void showFolderDetail() {
        Api.Item f = new Api.Item();
        f.dir = true;
        f.type = "dir";
        f.path = path;
        f.name = title.getText().toString();
        showDetail(f);
        detailHint.setVisibility(View.GONE);
    }

    private void showDetail(Api.Item it) {
        int color = Ui.colorOf(it.type);
        animateGlow(color);
        art.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                new int[]{darken(color, 0.55f), darken(color, 0.25f)}));
        artIcon.setImageResource(Ui.iconOf(it.type));
        artThumb.setImageDrawable(null);
        artThumb.setTag(it.path);
        if ("image".equals(it.type)) loadThumb(it.path);
        detailName.setText(it.name);

        List<String> meta = new ArrayList<>();
        meta.add(kind(it).toUpperCase(Locale.getDefault()));
        if (!it.dir) meta.add(Ui.size(it.size));
        String d = Ui.date(it.modified);
        if (!d.isEmpty()) meta.add(d.toUpperCase(Locale.getDefault()));
        String line = TextUtils.join("  ·  ", meta);
        long resume = PlayerActivity.savedPosition(this, it.path);
        if (resume > 0) line += "\n" + getString(R.string.resume_at, Ui.clock(resume)).toUpperCase(Locale.getDefault());
        detailMeta.setText(line);

        int hint = it.dir ? R.string.hint_folder : "video".equals(it.type) || "audio".equals(it.type) ? R.string.hint_play
                : "image".equals(it.type) ? R.string.hint_view : R.string.hint_other;
        detailHint.setText(hint);
        detailHint.setVisibility(View.VISIBLE);
    }

    private void loadThumb(String p) {
        String url = api.thumbUrl(p);
        Ui.IO.execute(() -> {
            Bitmap bm = null;
            try {
                HttpURLConnection c = Api.open(url);
                if (c.getResponseCode() == 200) {
                    byte[] data = Api.bytes(c);
                    bm = BitmapFactory.decodeByteArray(data, 0, data.length);
                }
            } catch (IOException ignored) { }
            Bitmap b = bm;
            Ui.MAIN.post(() -> {
                if (b == null || !p.equals(artThumb.getTag())) return;
                artThumb.setAlpha(0f);
                artThumb.setImageBitmap(b);
                artThumb.animate().alpha(1f).setDuration(250).start();
            });
        });
    }

    private String kind(Api.Item it) {
        switch (it.type) {
            case "dir": return getString(R.string.kind_folder);
            case "video": return getString(R.string.kind_video);
            case "audio": return getString(R.string.kind_audio);
            case "image": return getString(R.string.kind_image);
            default: return it.ext.isEmpty() ? getString(R.string.kind_other) : it.ext.substring(1);
        }
    }

    // ---------------------------------------------------------------- file actions

    private void openFileMenu(Api.Item it) {
        menu = new RadialMenu(this, getString(R.string.menu_hint), getString(R.string.delete_confirm));
        menu.add(KeyEvent.KEYCODE_DPAD_UP, R.drawable.ic_filter, getString(R.string.filter), false, this::openFilterMenu);
        menu.add(KeyEvent.KEYCODE_DPAD_LEFT, R.drawable.ic_edit, getString(R.string.rename), false, () -> showRename(it))
                .add(KeyEvent.KEYCODE_DPAD_RIGHT, R.drawable.ic_info, getString(R.string.info), false, () -> showInfo(it))
                .add(KeyEvent.KEYCODE_DPAD_DOWN, R.drawable.ic_delete, getString(R.string.delete), true, () -> trash(it));
        menu.show(root);
    }

    /** A second ring: which kind of file this folder shows. It opens on the choice in force. */
    private void openFilterMenu() {
        int current = filter == null ? KeyEvent.KEYCODE_DPAD_UP : "video".equals(filter) ? KeyEvent.KEYCODE_DPAD_LEFT
                : "image".equals(filter) ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_DOWN;
        menu = new RadialMenu(this, getString(R.string.filter), "")
                .add(KeyEvent.KEYCODE_DPAD_UP, R.drawable.ic_folder, getString(R.string.filter_all), false, () -> setFilter(null))
                .add(KeyEvent.KEYCODE_DPAD_LEFT, R.drawable.ic_video, kindLabel("video"), false, () -> setFilter("video"))
                .add(KeyEvent.KEYCODE_DPAD_RIGHT, R.drawable.ic_image, kindLabel("image"), false, () -> setFilter("image"))
                .add(KeyEvent.KEYCODE_DPAD_DOWN, R.drawable.ic_audio, kindLabel("audio"), false, () -> setFilter("audio"))
                .focus(current);
        menu.show(root);
    }

    private void setFilter(String kind) {
        filter = kind;
        updateFilterPill();
        load(path, null);
    }

    private void updateFilterPill() {
        filterPill.setVisibility(filter == null ? View.GONE : View.VISIBLE);
        if (filter != null) filterPill.setText("▾  " + kindLabel(filter));
    }

    private String kindLabel(String kind) {
        return getString("video".equals(kind) ? R.string.filter_video : "image".equals(kind) ? R.string.filter_image : R.string.filter_audio);
    }

    /** Shows a sheet and keeps the browser behind it out of the D-pad's reach until it closes. */
    private void showSheet(Sheets.Sheet s) {
        sheet = s;
        page.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        s.onDismiss = () -> {
            sheet = null;
            page.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
            list.requestFocus();
        };
        s.show(root);
    }

    private void showRename(Api.Item it) {
        String[] renamed = new String[1];
        showSheet(Sheets.rename(this, it, name -> {
            try {
                renamed[0] = api.rename(it.path, name);
                PlayerActivity.movePosition(this, it.path, renamed[0]);
                return null;
            } catch (Api.ReadOnlyException e) {
                return getString(R.string.read_only);
            } catch (IOException e) {
                String m = String.valueOf(e.getMessage());
                return getString(m.contains("409") ? R.string.name_taken : m.contains("400") ? R.string.name_bad : R.string.write_failed);
            }
        }, () -> load(path, renamed[0])));
    }

    private void showInfo(Api.Item it) {
        showSheet(Sheets.info(this, api, it, path.equals("/") ? getString(R.string.root) : path));
    }

    /** Moves it to the server's trash, then lands on the row that took its place. */
    private void trash(Api.Item it) {
        int pos = items.indexOf(it);
        String neighbour = pos + 1 < items.size() ? items.get(pos + 1).path : pos > 0 ? items.get(pos - 1).path : null;
        View row = list.getChildAt(pos - list.getFirstVisiblePosition());
        if (row != null) row.animate().alpha(0f).translationX(-dp(40)).setDuration(260).start();
        Ui.IO.execute(() -> {
            IOException failure = null;
            try {
                api.trash(it.path);
            } catch (IOException e) {
                failure = e;
            }
            IOException f = failure;
            Ui.MAIN.post(() -> {
                if (isDestroyed()) return;
                if (f != null) {
                    if (row != null) row.animate().alpha(1f).translationX(0).setDuration(200).start();
                    Toast.makeText(this, f instanceof Api.ReadOnlyException ? R.string.read_only : R.string.write_failed,
                            Toast.LENGTH_LONG).show();
                    return;
                }
                PlayerActivity.movePosition(this, it.path, "");
                load(path, neighbour);
            });
        });
    }

    // ---------------------------------------------------------------- opening

    private void open(Api.Item it) {
        if (it.dir) { load(it.path, null); return; }
        switch (it.type) {
            case "video":
            case "audio":
                // The rest of the folder's videos (or songs) play on as Up next; its .srt files
                // are offered as subtitles.
                ArrayList<String> queue = new ArrayList<>(), queueNames = new ArrayList<>(), subs = new ArrayList<>();
                for (Api.Item x : items) {
                    if (x.type.equals(it.type)) { queue.add(x.path); queueNames.add(x.name); }
                    if (".srt".equals(x.ext)) subs.add(x.path);
                }
                startActivity(new Intent(this, PlayerActivity.class)
                        .putStringArrayListExtra(PlayerActivity.EXTRA_QUEUE, queue)
                        .putStringArrayListExtra(PlayerActivity.EXTRA_NAMES, queueNames)
                        .putStringArrayListExtra(PlayerActivity.EXTRA_SUBS, subs)
                        .putExtra(PlayerActivity.EXTRA_INDEX, queue.indexOf(it.path))
                        .putExtra(PlayerActivity.EXTRA_FOLDER, path.equals("/") ? getString(R.string.root) : title.getText().toString())
                        .putExtra(PlayerActivity.EXTRA_AUDIO, "audio".equals(it.type)));
                return;
            case "image":
                ArrayList<String> paths = new ArrayList<>(), names = new ArrayList<>();
                for (Api.Item x : items) if ("image".equals(x.type)) { paths.add(x.path); names.add(x.name); }
                startActivity(new Intent(this, PhotoActivity.class)
                        .putStringArrayListExtra(PhotoActivity.EXTRA_PATHS, paths)
                        .putStringArrayListExtra(PhotoActivity.EXTRA_NAMES, names)
                        .putExtra(PhotoActivity.EXTRA_INDEX, paths.indexOf(it.path)));
                return;
            default:
                openWith(it);
        }
    }

    /** Hands the stream URL to another app on the TV, for formats our player can't decode. */
    private void openWith(Api.Item it) {
        openExternal(this, api.rawUrl(it.path), Api.mime(it));
    }

    static void openExternal(Activity a, String url, String mime) {
        Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), mime)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            a.startActivity(Intent.createChooser(view, a.getString(R.string.open_with)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(a, R.string.no_app, Toast.LENGTH_SHORT).show();
        }
    }

    static String parent(String p) {
        int i = p.lastIndexOf('/');
        return i <= 0 ? "/" : p.substring(0, i);
    }

    // ---------------------------------------------------------------- views

    private final class Adapter extends BaseAdapter {
        private Footer footer;

        @Override public int getCount() { return items.size() + (items.size() < total ? 1 : 0); }
        @Override public Object getItem(int i) { return i < items.size() ? items.get(i) : null; }
        @Override public long getItemId(int i) { return i; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int i) { return i < items.size() ? 0 : 1; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int i) { return i < items.size(); }

        @Override
        public View getView(int i, View convert, ViewGroup parent) {
            if (i >= items.size()) {
                if (footer == null) footer = new Footer(MainActivity.this);
                loadMore(); // the loader row is on screen: the user is heading there
                return footer;
            }
            Row row = convert instanceof Row ? (Row) convert : new Row(MainActivity.this);
            if (row.bound != i) {
                row.animate().cancel();
                row.setAlpha(1f);
                row.setTranslationY(0);
            }
            row.bound = i;
            row.bind(items.get(i));
            // Each newly arrived row rises and fades in once, a beat after the one above it.
            if (i >= animateFrom && !animated.get(i)) {
                animated.set(i);
                row.setAlpha(0f);
                row.setTranslationY(dp(18));
                row.animate().alpha(1f).translationY(0).setStartDelay(Math.min(i - animateFrom, 10) * 30L)
                        .setDuration(340).setInterpolator(new DecelerateInterpolator(2f)).start();
            }
            return row;
        }
    }

    /** The last row while more of the folder is on its way: three dots breathing in turn. */
    private final class Footer extends LinearLayout {
        Footer(Context c) {
            super(c);
            setGravity(Gravity.CENTER);
            setLayoutParams(new ListView.LayoutParams(-1, dp(46)));
            for (int d = 0; d < 3; d++) {
                View dot = new View(c);
                dot.setBackground(Ui.rounded(Color.WHITE, dp(4)));
                addView(dot, llp(dp(8), dp(8), dp(5), 0, dp(5), 0));
                android.animation.ObjectAnimator a = android.animation.ObjectAnimator.ofFloat(dot, "alpha", 0.2f, 0.9f);
                a.setDuration(520);
                a.setStartDelay(d * 170L);
                a.setRepeatMode(android.animation.ValueAnimator.REVERSE);
                a.setRepeatCount(android.animation.ValueAnimator.INFINITE);
                a.start();
            }
        }
    }

    /** One file: a coloured rounded-square glyph, the name, its size or date, and › on folders. */
    private final class Row extends LinearLayout {
        int bound = -1;
        final ImageView icon = new ImageView(getContext());
        final FrameLayout iconBox = new FrameLayout(getContext());
        final TextView name = Ui.text(getContext(), 14, "sans-serif", Color.WHITE);
        final TextView meta = Ui.text(getContext(), 11, "sans-serif-medium", 0x80FFFFFF);
        final TextView chevron = Ui.text(getContext(), 20, "sans-serif-light", 0x80FFFFFF);

        Row(Context c) {
            super(c);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(12), 0, dp(14), 0);
            setLayoutParams(new ListView.LayoutParams(-1, dp(46)));
            iconBox.addView(icon, new FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER));
            addView(iconBox, new LayoutParams(dp(30), dp(30)));
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            name.setTextColor(Ui.focusColors(Ui.INK, Color.WHITE));
            LayoutParams nl = new LayoutParams(0, -2, 1f);
            nl.leftMargin = dp(14);
            addView(name, nl);
            meta.setTextColor(Ui.focusColors(0x99111111, 0x80FFFFFF));
            addView(meta, llp(-2, -2, dp(12), 0, 0, 0));
            chevron.setText("›");
            chevron.setTextColor(Ui.focusColors(0x99111111, 0x80FFFFFF));
            addView(chevron, llp(-2, -2, dp(10), 0, 0, dp(2)));
        }

        void bind(Api.Item it) {
            iconBox.setBackground(Ui.rounded(Ui.colorOf(it.type), dp(8)));
            icon.setImageResource(Ui.iconOf(it.type));
            name.setText(it.name);
            meta.setText(it.dir ? Ui.date(it.modified) : Ui.size(it.size));
            chevron.setVisibility(it.dir ? VISIBLE : GONE);
        }
    }

    private void animateGlow(int to) {
        if (glowAnim != null) glowAnim.cancel();
        glowAnim = ValueAnimator.ofObject(new ArgbEvaluator(), glowColor, to);
        glowAnim.setDuration(450);
        glowAnim.addUpdateListener(a -> { glowColor = (int) a.getAnimatedValue(); Ui.setGlow(glow, glowColor); });
        glowAnim.start();
    }

    private static int darken(int c, float f) {
        return Color.rgb(Math.round(Color.red(c) * f), Math.round(Color.green(c) * f), Math.round(Color.blue(c) * f));
    }

    private int dp(float v) { return Ui.dp(this, v); }

    private static LinearLayout.LayoutParams llp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(l, t, r, b);
        return p;
    }

    static final class AspectFrame extends FrameLayout {
        AspectFrame(Context c) { super(c); }
        @Override protected void onMeasure(int w, int h) {
            int width = MeasureSpec.getSize(w);
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(width * 9 / 16, MeasureSpec.EXACTLY));
        }
    }
}
