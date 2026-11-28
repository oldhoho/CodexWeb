package com.aishell.codexweb;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/** Streams a scrubbed diagnostic bundle to the system share sheet as a
 *  content:// URI. A plain EXTRA_TEXT cannot reliably carry 150+ KB through
 *  Binder into every share target; a granted file URI can. Pure framework
 *  ContentProvider -- no support-library / AndroidX dependency in this build. */
public class ExportFileProvider extends ContentProvider {
    public static final String AUTHORITY = "com.aishell.codexweb.fileprovider";
    private static final String ROOT_NAME = "exports";

    @Override public boolean onCreate() { return true; }

    @Override public Cursor query(Uri uri, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri uri) { return "application/json"; }
    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null || !name.matches("[A-Za-z0-9._-]+") || name.contains("..")) {
            throw new FileNotFoundException("bad export name");
        }
        File dir = new File(getContext().getFilesDir(), ROOT_NAME);
        File f = new File(dir, name);
        if (!f.isFile()) throw new FileNotFoundException("export not found: " + name);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    /** Only files this provider created under filesDir/exports are served. */
    static Uri uriFor(String name) {
        return Uri.parse("content://" + AUTHORITY + "/" + name);
    }
}
