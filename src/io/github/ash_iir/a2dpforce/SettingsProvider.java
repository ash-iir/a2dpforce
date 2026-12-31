package io.github.ash_iir.a2dpforce;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;

/**
 * Cross-process carrier for the user's device choice.
 *
 * The settings screen runs in this module's own process, but the hook runs
 * inside other apps (YouTube Music, SystemUI, ...) which cannot read this
 * app's private preferences. An exported content provider is the standard
 * Android IPC that works across uids, so hooked processes simply query
 * {@link #CONTENT_URI} for the selected device's MAC/name.
 */
public class SettingsProvider extends ContentProvider {

    public static final String AUTHORITY = "io.github.ash_iir.a2dpforce.settings";
    public static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY + "/selected");

    static final String PREFS = "a2dpforce_settings";
    private static final String KEY_MAC = "target_mac";
    private static final String KEY_NAME = "target_name";

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static void save(Context ctx, String mac, String name) {
        prefs(ctx).edit()
                .putString(KEY_MAC, mac == null ? "" : mac.trim())
                .putString(KEY_NAME, name == null ? "" : name.trim())
                .apply();
    }

    static void clear(Context ctx) {
        prefs(ctx).edit().remove(KEY_MAC).remove(KEY_NAME).apply();
    }

    static String savedMac(Context ctx) {
        String v = prefs(ctx).getString(KEY_MAC, "");
        return v == null ? "" : v.trim();
    }

    static String savedName(Context ctx) {
        String v = prefs(ctx).getString(KEY_NAME, "");
        return v == null ? "" : v.trim();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        Context ctx = getContext();
        MatrixCursor cursor = new MatrixCursor(new String[]{"mac", "name"});
        if (ctx != null) {
            cursor.addRow(new Object[]{savedMac(ctx), savedName(ctx)});
        }
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/vnd.io.github.ash_iir.a2dpforce.selected";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        Context ctx = getContext();
        if (ctx != null && values != null) {
            save(ctx, values.getAsString("mac"), values.getAsString("name"));
        }
        return CONTENT_URI;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        insert(uri, values);
        return 1;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        Context ctx = getContext();
        if (ctx != null) clear(ctx);
        return 1;
    }
}
