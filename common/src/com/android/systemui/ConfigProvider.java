package com.android.systemui;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

/**
 * Process-safe CarDeck configuration store hosted in {@code :systemui}.
 *
 * <p>On the real car (API 19, {@code android.uid.system}), {@code Settings.System} accepts custom
 * {@code cardeck_*} keys directly. On Android 6+ non-system builds (such as the API 30 AVD debug
 * package), AOSP rejects custom keys in {@code Settings.System} with
 * {@link IllegalArgumentException}. {@link com.android.systemui.ui.CarDeckSettings} transparently
 * falls back to this provider so changes made in {@code :softsettings} persist durably and notify
 * {@code ContentObserver}s across {@code :launcher}, {@code :systemui}, and {@code :carplay}.
 */
public class ConfigProvider extends ContentProvider {

    public static final String METHOD_GET = "get";
    public static final String METHOD_PUT = "put";
    public static final String METHOD_REMOVE = "remove";

    public static final String EXTRA_EXISTS = "exists";
    public static final String EXTRA_VALUE = "value";
    public static final String EXTRA_OK = "ok";

    private static final String PREFS_NAME = "cardeck_config_store";

    private SharedPreferences mPrefs;

    public static Uri authorityUri(Context context) {
        return Uri.parse("content://" + context.getPackageName() + ".config");
    }

    public static Uri keyUri(Context context, String key) {
        return Uri.parse("content://" + context.getPackageName() + ".config/key/" + key);
    }

    @Override
    public boolean onCreate() {
        Context ctx = getContext();
        if (ctx != null) {
            mPrefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        }
        Log.i(CarDeckApplication.TAG, "ConfigProvider onCreate");
        return true;
    }

    private SharedPreferences prefs() {
        if (mPrefs == null) {
            Context ctx = getContext();
            if (ctx != null) {
                mPrefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            }
        }
        return mPrefs;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle result = new Bundle();
        SharedPreferences sp = prefs();
        if (sp == null || arg == null || arg.isEmpty()) {
            result.putBoolean(EXTRA_OK, false);
            return result;
        }
        if (METHOD_GET.equals(method)) {
            if (sp.contains(arg)) {
                result.putBoolean(EXTRA_EXISTS, true);
                result.putString(EXTRA_VALUE, sp.getString(arg, ""));
            } else {
                result.putBoolean(EXTRA_EXISTS, false);
            }
            result.putBoolean(EXTRA_OK, true);
            return result;
        }
        if (METHOD_PUT.equals(method)) {
            String value = extras != null ? extras.getString(EXTRA_VALUE, "") : "";
            if (value == null) {
                value = "";
            }
            boolean ok = sp.edit().putString(arg, value).commit();
            result.putBoolean(EXTRA_OK, ok);
            if (ok) {
                notifyKey(arg);
            }
            return result;
        }
        if (METHOD_REMOVE.equals(method)) {
            if (sp.contains(arg)) {
                boolean ok = sp.edit().remove(arg).commit();
                result.putBoolean(EXTRA_OK, ok);
                if (ok) {
                    notifyKey(arg);
                }
            } else {
                result.putBoolean(EXTRA_OK, true);
            }
            return result;
        }
        result.putBoolean(EXTRA_OK, false);
        return result;
    }

    private void notifyKey(String key) {
        Context ctx = getContext();
        if (ctx == null) {
            return;
        }
        try {
            ctx.getContentResolver().notifyChange(keyUri(ctx, key), null);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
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
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
