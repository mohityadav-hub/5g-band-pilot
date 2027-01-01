package com.fiveg.bandpilot;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Tiny launch/crash logger. Rewrites the latest session log to Download/5G-Band-Pilot-debug.txt
 * through MediaStore (no storage permission needed on Android 10+), so problems on a device
 * without ADB can be inspected afterwards.
 */
final class DebugLog {
    private static final String TAG = "BandPilot";
    private static final String FILE_NAME = "5G-Band-Pilot-debug.txt";
    private static final String FILE_PREFIX = "5G-Band-Pilot-debug";
    private static final Object LOCK = new Object();
    private static final StringBuilder BUFFER = new StringBuilder();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private static Context appContext;
    private static boolean mediaStoreBroken;

    private DebugLog() {}

    static void init(Context context) {
        synchronized (LOCK) {
            if (appContext == null && context != null) {
                Context app = null;
                try { app = context.getApplicationContext(); } catch (Throwable ignored) {}
                appContext = app != null ? app : context;
            }
        }
    }

    static void step(String message) {
        log(message, null);
    }

    static void log(String message, Throwable t) {
        String line = FMT.format(new Date()) + "  " + message + (t == null ? "" : "\n" + stack(t)) + "\n";
        Log.i(TAG, line.trim());
        synchronized (LOCK) {
            if (BUFFER.length() > 60000) BUFFER.setLength(0);
            BUFFER.append(line);
            flushLocked();
        }
    }

    private static String stack(Throwable t) {
        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }

    private static void flushLocked() {
        Context ctx = appContext;
        if (ctx == null) return;
        byte[] data = BUFFER.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (!mediaStoreBroken && Build.VERSION.SDK_INT >= 29) {
            try {
                if (writeViaMediaStore(ctx, data)) return;
            } catch (Throwable ignored) {
                // fall through to direct file and legacy MediaStore attempt below
            }
        }
        try {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, FILE_NAME);
            FileOutputStream fos = new FileOutputStream(f, false);
            try {
                fos.write(data);
                fos.flush();
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {}
    }

    private static boolean writeViaMediaStore(Context ctx, byte[] data) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        Uri uri = null;
        // Reuse the existing entry instead of delete+insert (which creates rotated copies
        // like "5G-Band-Pilot-debug (1).txt" on FUSE-backed Downloads).
        try (Cursor c = cr.query(collection, new String[]{MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.DISPLAY_NAME + " = ?",
                new String[]{FILE_NAME}, null)) {
            if (c != null && c.moveToNext()) {
                uri = android.content.ContentUris.withAppendedId(collection, c.getLong(0));
            }
        } catch (Throwable ignored) {}
        try (Cursor c = cr.query(collection, new String[]{MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?",
                new String[]{FILE_PREFIX + "%"}, null)) {
            if (c != null) {
                while (c.moveToNext()) {
                    Uri old = android.content.ContentUris.withAppendedId(collection, c.getLong(0));
                    if (!old.equals(uri)) {
                        try { cr.delete(old, null, null); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (uri == null) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, FILE_NAME);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            if (Build.VERSION.SDK_INT >= 29) v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = cr.insert(collection, v);
        } else if (Build.VERSION.SDK_INT >= 29) {
            ContentValues pending = new ContentValues();
            pending.put(MediaStore.MediaColumns.IS_PENDING, 1);
            cr.update(uri, pending, null, null);
        }
        if (uri == null) return false;
        OutputStream out = null;
        try { out = cr.openOutputStream(uri, "wt"); } catch (Throwable ignored) {}
        if (out == null) out = cr.openOutputStream(uri);
        if (out == null) return false;
        try {
            out.write(data);
            out.flush();
        } finally {
            out.close();
        }
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);
        }
        return true;
    }
}
