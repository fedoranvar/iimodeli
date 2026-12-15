package org.dom.iimodeli.poc;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import java.io.*;

/** Disposable experiment, not the SDK or a production provider. */
public final class Store extends ContentProvider {
    static int openHandles;
    static final String AUTHORITY = "org.dom.iimodeli.poc.owner.models";
    static final String[] FILES = {"model.int8.onnx", "tokens.txt"};
    static File file(Context c, String name) { return new File(c.getFilesDir(), name); }
    static Uri uri(String name) { return Uri.parse("content://" + AUTHORITY + "/" + name); }
    @Override public boolean onCreate() { return true; }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (!"r".equals(mode) || !(uri.equals(uri(FILES[0])) || uri.equals(uri(FILES[1]))))
            throw new FileNotFoundException("read-only exact allowlist");
        synchronized (Store.class) {
            try {
                ParcelFileDescriptor fd = ParcelFileDescriptor.open(file(getContext(), name),
                    ParcelFileDescriptor.MODE_READ_ONLY, new Handler(Looper.getMainLooper()),
                    error -> { synchronized (Store.class) { openHandles--; } });
                openHandles++;
                return fd;
            } catch (IOException e) { throw new FileNotFoundException(e.toString()); }
        }
    }
    @Override public String getType(Uri uri) { return "application/octet-stream"; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
}
