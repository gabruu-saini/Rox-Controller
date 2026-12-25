package com.rox.controller;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;

/** Non-exported; recipients need a temporary grant for each individual attachment. */
public final class BugReportProvider extends ContentProvider {
    private static final String AUTHORITY = BuildConfig.APPLICATION_ID + ".bugreports";
    private static final String[] COLUMNS = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};

    static Uri uriFor(File file) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(file.getName()).build();
    }

    @Override public boolean onCreate() { return true; }

    private File resolve(Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme()) || !AUTHORITY.equals(uri.getEncodedAuthority())
                || uri.getEncodedQuery() != null || uri.getEncodedFragment() != null) return null;
        try {
            File file = ReportFiles.resolve(getContext().getCacheDir(), uri.getEncodedPath());
            return file.isFile() && !ReportFiles.expired(file, System.currentTimeMillis()) ? file : null;
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read only");
        File file = resolve(uri);
        if (file == null) throw new FileNotFoundException("Invalid or expired report");
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) {
        File file = resolve(uri);
        if (file == null) return null;
        return file.getName().endsWith(".png") ? "image/png" : "text/plain";
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        File file = resolve(uri);
        if (file == null) return null;
        ArrayList<String> columns = new ArrayList<>();
        ArrayList<Object> values = new ArrayList<>();
        for (String column : projection == null ? COLUMNS : projection) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) values.add(file.getName());
            else if (OpenableColumns.SIZE.equals(column)) values.add(file.length());
            else continue;
            columns.add(column);
        }
        MatrixCursor result = new MatrixCursor(columns.toArray(new String[0]), 1);
        result.addRow(values.toArray());
        return result;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }
}
