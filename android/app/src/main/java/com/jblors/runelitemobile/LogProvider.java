package com.jblors.runelitemobile;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Lets "Share log" send the log as a file (content://com.jblors.runelitemobile.logs/runelite-mobile-log.txt):
 * as pasted text, a long log is too big for most apps. Read-only; other apps get access only
 * through the share intent's permission grant.
 */
public final class LogProvider extends ContentProvider {
    static final String AUTHORITY = "com.jblors.runelitemobile.logs";
    static final String NAME = "runelite-mobile-log.txt";
    /** Flipping Copilot vs GE Copilot comparison log exported from Tools & Diagnostics. */
    static final String FC_LOG_NAME = "fc_comparison_log.jsonl";

    static Uri uri() {
        return Uri.parse("content://" + AUTHORITY + "/" + NAME);
    }

    static Uri fcLogUri() {
        return Uri.parse("content://" + AUTHORITY + "/" + FC_LOG_NAME);
    }

    static File fcLogFile(android.content.Context ctx) {
        return new File(ctx.getFilesDir(), "home/.runelite/ge-copilot/" + FC_LOG_NAME);
    }

    private File fileFor(Uri uri) {
        String seg = uri != null ? uri.getLastPathSegment() : null;
        if (NAME.equals(seg)) return JvmActivity.logFile(getContext());
        if (FC_LOG_NAME.equals(seg)) return fcLogFile(getContext());
        return null;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = fileFor(uri);
        if (f == null || !f.isFile()) throw new FileNotFoundException(String.valueOf(uri));
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "text/plain";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        String[] cols = projection != null ? projection : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor c = new MatrixCursor(cols);
        File f = fileFor(uri);
        String displayName = (uri != null && uri.getLastPathSegment() != null) ? uri.getLastPathSegment() : NAME;
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = displayName;
            else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f != null ? f.length() : 0L;
        }
        c.addRow(row);
        return c;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
