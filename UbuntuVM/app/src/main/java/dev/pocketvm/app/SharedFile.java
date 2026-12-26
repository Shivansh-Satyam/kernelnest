package dev.pocketvm.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Base64;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Lets another app read one file that the user opens or shares from a machine. Nobody can ask for a file by himself: Android only lets those apps in
 * that were given exactly this address. The address holds the file's place, so it keeps working when the app has to start again for it.
 */
public final class SharedFile extends ContentProvider {
    /** One file that is ready to be handed over. */
    record Ready(Uri uri, String name, String type, boolean text) {}

    static Ready of(Bridge.Call c, String path) throws IOException {
        String name = path.replaceAll("/+$", "");
        name = name.substring(name.lastIndexOf('/') + 1);
        try (ParcelFileDescriptor f = c.file(path)) {
            if (f == null) return null;
            if (!OsConstants.S_ISREG(Os.fstat(f.getFileDescriptor()).st_mode)) { c.error(path + ": this is not a file."); return null; }
            String real = Os.readlink("/proc/self/fd/" + f.getFd());
            byte[] b = new byte[4096];
            int n;
            try (FileInputStream in = new FileInputStream(f.getFileDescriptor())) { n = in.read(b); }
            boolean text = true;
            for (int i = 0; i < n; i++) if (b[i] == 0) text = false;
            int dot = name.lastIndexOf('.');
            String type = dot < 0 ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase());
            if (type == null) type = text ? "text/plain" : "application/octet-stream";
            return new Ready(new Uri.Builder().scheme("content").authority(c.app.getPackageName() + ".shared").appendPath(Base64.encodeToString((type + "\n" + real).getBytes(StandardCharsets.UTF_8), Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING)).appendPath(name).build(), name, type, text);
        } catch (ErrnoException e) { c.error(path + ": " + e.getMessage()); return null; }
    }

    private static String[] parts(Uri u) { return new String(Base64.decode(u.getPathSegments().get(0), Base64.URL_SAFE), StandardCharsets.UTF_8).split("\n", 2); }

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri u) { return parts(u)[0]; }

    @Override public Cursor query(Uri u, String[] columns, String where, String[] args, String order) {
        MatrixCursor c = new MatrixCursor(columns != null ? columns : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.newRow().add(OpenableColumns.DISPLAY_NAME, u.getLastPathSegment()).add(OpenableColumns.SIZE, new File(parts(u)[1]).length());
        return c;
    }

    @Override public ParcelFileDescriptor openFile(Uri u, String mode) throws FileNotFoundException { return ParcelFileDescriptor.open(new File(parts(u)[1]), ParcelFileDescriptor.parseMode(mode)); }

    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }

    @Override public int delete(Uri u, String where, String[] args) { throw new UnsupportedOperationException(); }

    @Override public int update(Uri u, ContentValues v, String where, String[] args) { throw new UnsupportedOperationException(); }
}
