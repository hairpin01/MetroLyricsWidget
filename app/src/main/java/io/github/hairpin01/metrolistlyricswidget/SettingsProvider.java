package io.github.hairpin01.metrolistlyricswidget;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;

import java.util.UUID;

/** Exposes timing settings and a restricted command mailbox to the Xposed bridge. */
public final class SettingsProvider extends ContentProvider {
    static final String AUTHORITY = Constants.MODULE_PACKAGE + ".settings";
    static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY + "/karaoke");
    static final Uri COMMAND_URI = Uri.parse("content://" + AUTHORITY + "/command");
    static final String COLUMN_LYRICS_OFFSET_MS = "lyrics_offset_ms";
    static final String PATH_COMMAND = "command";
    static final String COLUMN_COMMAND = "command";
    private static final String PREFS = "widget_state";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        if (isCommandUri(uri)) {
            MatrixCursor cursor = new MatrixCursor(new String[]{COLUMN_COMMAND}, 1);
            cursor.addRow(new Object[]{prefs().getString(Constants.API_COMMAND_PREF, "")});
            return cursor;
        }

        MatrixCursor cursor = new MatrixCursor(new String[]{COLUMN_LYRICS_OFFSET_MS}, 1);
        int offset = getContext() == null ? 0 : WidgetSettings.lyricsTimingOffsetMs(getContext());
        cursor.addRow(new Object[]{offset});
        return cursor;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (getContext() == null || !"enqueueCommand".equals(method)) return null;

        String command = extras == null ? "" : extras.getString(COLUMN_COMMAND, "");
        Bundle result = new Bundle();
        if (!allowed(command)) {
            result.putBoolean("ok", false);
            return result;
        }

        String id = UUID.randomUUID().toString();
        prefs().edit().putString(Constants.API_COMMAND_PREF, id + ":" + command).apply();
        result.putBoolean("ok", true);
        result.putString("id", id);
        return result;
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/vnd." + AUTHORITY
                + (isCommandUri(uri) ? ".command" : ".karaoke");
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        if (!isCommandUri(uri) || getContext() == null || values == null) return 0;
        String command = values.getAsString(COLUMN_COMMAND);
        if (!"".equals(command)) return 0;

        SharedPreferences preferences = prefs();
        String pending = preferences.getString(Constants.API_COMMAND_PREF, "");
        if (selection != null && !pending.startsWith(selection + ":")) return 0;
        if (pending.length() == 0) return 0;

        preferences.edit().remove(Constants.API_COMMAND_PREF).apply();
        return 1;
    }

    private SharedPreferences prefs() {
        return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static boolean allowed(String command) {
        return "play".equals(command) || "pause".equals(command) || "toggle".equals(command)
                || "next".equals(command) || "previous".equals(command)
                || "like".equals(command) || "download".equals(command);
    }

    private static boolean isCommandUri(Uri uri) {
        return uri != null && uri.getPathSegments().size() == 1
                && PATH_COMMAND.equals(uri.getPathSegments().get(0));
    }
}
