package tv.homemedia.client;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The media-server's HTTP API (media-server/ in this repository): paged folder listings, and
 * raw URLs that carry the token as ?token= so a media player can stream them with Range requests.
 */
final class Api {

    static final String TAG = "HomeMedia";

    static final class Item {
        String name, path, type, ext;
        long size, modified;
        boolean dir;
    }

    /** One slice of a folder, in the requested order; `total` counts the whole folder. */
    static final class Page {
        final List<Item> items;
        final int total, dirs;

        Page(List<Item> items, int total, int dirs) {
            this.items = items;
            this.total = total;
            this.dirs = dirs;
        }
    }

    static final int SORT_NAME = 0, SORT_DATE = 1, SORT_SIZE = 2;
    private static final String[] SORTS = {"name", "date", "size"};

    /** The server is read-only: its stack has no MEDIA_WRITE=1, or the mount is read-only. */
    static final class ReadOnlyException extends IOException {
        ReadOnlyException() { super("read-only"); }
    }

    static final class TrashInfo {
        int files, keepDays;
        long bytes;
        boolean writable;
    }

    /** The server answered, but refused the token. */
    static final class AuthException extends IOException {
        AuthException() { super("unauthorized"); }
    }

    private final String server, token;
    private final boolean showHidden;

    /**
     * The server set in Settings, else the build-time default (res/values/server.xml, generated
     * by build.sh), so the TV opens straight into the files.
     */
    Api(Context c) {
        SharedPreferences prefs = prefs(c);
        server = normalize(prefs.getString("url", c.getString(R.string.server_url)));
        token = prefs.getString("token", c.getString(R.string.server_token));
        showHidden = prefs.getBoolean("hidden", false);
    }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("server", Context.MODE_PRIVATE);
    }

    String server() { return server; }
    String token() { return token; }
    boolean showHidden() { return showHidden; }
    boolean configured() { return !server.isEmpty(); }

    static void save(Context c, String url, String token, boolean hidden) {
        prefs(c).edit().putString("url", normalize(url)).putString("token", token.trim())
                .putBoolean("hidden", hidden).apply();
    }

    /** Lists the top folder with the given values; the Settings "Test" button. */
    static int test(String url, String token) throws IOException {
        return parse(get(normalize(url) + "/api/list?path=/&limit=1", token.trim())).total;
    }

    static String normalize(String url) {
        url = url == null ? "" : url.trim().replaceAll("/+$", "");
        if (!url.isEmpty() && !url.matches("(?i)https?://.*")) url = "http://" + url;
        return url;
    }

    /**
     * Items [offset, offset + limit) of `path` sorted by `sort`, folders first. With `reach`,
     * the slice grows until it includes that path, so returning to a folder can reselect it.
     */
    Page page(String path, int sort, int offset, int limit, String reach) throws IOException {
        return page(path, sort, offset, limit, reach, null);
    }

    /** As above, keeping only files of one kind (video, image, audio) when `kind` is set. */
    Page page(String path, int sort, int offset, int limit, String reach, String kind) throws IOException {
        if (!configured()) throw new AuthException();
        Uri.Builder q = Uri.parse(server + "/api/list").buildUpon()
                .appendQueryParameter("path", path)
                .appendQueryParameter("sort", SORTS[sort])
                .appendQueryParameter("offset", String.valueOf(offset))
                .appendQueryParameter("limit", String.valueOf(limit));
        if (reach != null) q.appendQueryParameter("reach", reach);
        if (showHidden) q.appendQueryParameter("hidden", "1");
        if (kind != null) q.appendQueryParameter("type", kind);
        return parse(get(q.build().toString(), token));
    }

    private static Page parse(String json) throws IOException {
        try {
            JSONObject o = new JSONObject(json);
            JSONArray arr = o.optJSONArray("items");
            List<Item> items = new ArrayList<>();
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject j = arr.getJSONObject(i);
                Item it = new Item();
                it.name = j.optString("name");
                it.path = j.optString("path");
                it.dir = j.optBoolean("dir");
                it.size = j.optLong("size");
                it.modified = j.optLong("modified");
                it.type = j.optString("type", "file");
                it.ext = j.optString("ext");
                items.add(it);
            }
            return new Page(items, o.optInt("total"), o.optInt("dirs"));
        } catch (org.json.JSONException e) {
            throw new IOException(e);
        }
    }

    private static String get(String url, String token) throws IOException {
        return send("GET", url, token);
    }

    private static String send(String method, String url, String token) throws IOException {
        HttpURLConnection c = open(url);
        c.setRequestMethod(method);
        if (!token.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + token);
        int code = c.getResponseCode();
        if (code == 200) return new String(bytes(c), StandardCharsets.UTF_8);
        Log.w(TAG, method + " " + url + " -> HTTP " + code);
        if (code == 401) throw new AuthException();
        if (code == 403) throw new ReadOnlyException();
        throw new IOException("HTTP " + code);
    }

    private String call(String method, String endpoint, String path) throws IOException {
        Uri.Builder b = Uri.parse(server + endpoint).buildUpon();
        if (path != null) b.appendQueryParameter("path", path);
        return send(method, b.build().toString(), token);
    }

    /** Turns a JPEG a quarter by its EXIF orientation; the pixels are never re-encoded. */
    void rotate(String path, boolean clockwise) throws IOException {
        call("POST", "/api/rotate?dir=" + (clockwise ? "cw" : "ccw"), path);
    }

    /** Moves a file into the server's trash, which empties itself after a while. */
    void trash(String path) throws IOException {
        call("POST", "/api/trash", path);
    }

    /** Renames within the same folder; returns the new path. 409 means the name is taken. */
    String rename(String path, String name) throws IOException {
        Uri.Builder b = Uri.parse(server + "/api/rename").buildUpon()
                .appendQueryParameter("path", path).appendQueryParameter("name", name);
        try {
            return new JSONObject(send("POST", b.build().toString(), token)).optString("path");
        } catch (org.json.JSONException e) {
            throw new IOException(e);
        }
    }

    /**
     * A Matroska file's audio and subtitle tracks with their own names, in the order the
     * player reports them: {"audio":[{name,language,codec}],"subtitles":[...]}.
     */
    JSONObject tracks(String path) throws IOException {
        try {
            return new JSONObject(call("GET", "/api/tracks", path));
        } catch (org.json.JSONException e) {
            throw new IOException(e);
        }
    }

    TrashInfo trashInfo() throws IOException {
        try {
            JSONObject o = new JSONObject(call("GET", "/api/trash", null));
            TrashInfo t = new TrashInfo();
            t.files = o.optInt("files");
            t.bytes = o.optLong("bytes");
            t.keepDays = o.optInt("keepDays");
            t.writable = o.optBoolean("writable");
            return t;
        } catch (org.json.JSONException e) {
            throw new IOException(e);
        }
    }

    void emptyTrash() throws IOException {
        call("DELETE", "/api/trash", null);
    }

    /** Streamable URL for a player, which can't send headers, so the token rides in the query. */
    String rawUrl(String path) {
        return withToken(Uri.parse(server + "/api/raw").buildUpon().appendQueryParameter("path", path));
    }

    String thumbUrl(String path) {
        return withToken(Uri.parse(server + "/api/thumb").buildUpon().appendQueryParameter("path", path));
    }

    private String withToken(Uri.Builder b) {
        if (!token.isEmpty()) b.appendQueryParameter("token", token);
        return b.build().toString();
    }

    static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(15000);
        return c;
    }

    static byte[] bytes(HttpURLConnection c) throws IOException {
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    /** The MIME type a player is told, from the file name alone. */
    static String mime(String path) {
        Item it = new Item();
        int dot = path.lastIndexOf('.');
        it.ext = dot > path.lastIndexOf('/') ? path.substring(dot).toLowerCase(java.util.Locale.ROOT) : "";
        it.type = "file";
        return mime(it);
    }

    static String mime(Item it) {
        switch (it.ext) {
            case ".mkv": return "video/x-matroska";
            case ".mp4": case ".m4v": return "video/mp4";
            case ".avi": return "video/x-msvideo";
            case ".mov": return "video/quicktime";
            case ".webm": return "video/webm";
            case ".ts": case ".m2ts": return "video/mp2t";
            case ".mp3": return "audio/mpeg";
            case ".flac": return "audio/flac";
            case ".m4a": return "audio/mp4";
            case ".ogg": return "audio/ogg";
            case ".wav": return "audio/wav";
            case ".jpg": case ".jpeg": return "image/jpeg";
            case ".png": return "image/png";
            default: return ("file".equals(it.type) ? "*" : it.type) + "/*";
        }
    }
}
