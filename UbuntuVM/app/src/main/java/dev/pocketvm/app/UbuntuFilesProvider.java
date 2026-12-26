package dev.pocketvm.app;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/** Shows Ubuntu's files in Android's Files app. Document ids are paths inside Ubuntu. */
public final class UbuntuFilesProvider extends DocumentsProvider {
    private static final String[] ROOT_COLS = {Root.COLUMN_ROOT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_ICON, Root.COLUMN_FLAGS, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_AVAILABLE_BYTES};
    private static final String[] DOC_COLS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS};

    @Override public boolean onCreate() { return true; }

    private File file(String id) throws FileNotFoundException {
        try {
            if ((path(id) + "/").contains("/../")) throw new FileNotFoundException(id);
            File root = root(id).getCanonicalFile(), f = new File(root, path(id)).getCanonicalFile();
            if (f.toPath().startsWith(root.toPath())) return f;   // a symlink must not lead out of Ubuntu
        } catch (IOException e) { throw new FileNotFoundException(e.getMessage()); }
        throw new FileNotFoundException(id);
    }

    // An id is the machine's folder, a colon and the path in it, so that a link keeps meaning the same file after changing to another machine.
    private static String path(String id) { return id.substring(id.indexOf(':') + 1); }

    private File root(String id) throws FileNotFoundException {
        for (File m : Ubuntu.machines(getContext())) if (id.startsWith(m.getName() + ":")) return m;
        throw new FileNotFoundException(id);
    }

    private static boolean top(String id) { return path(id).equals("/"); }

    private static String parent(String id) { int cut = id.lastIndexOf('/'); return id.charAt(cut - 1) == ':' ? id.substring(0, cut + 1) : id.substring(0, cut); }

    private static String child(String parent, String name) { return parent + (top(parent) ? "" : "/") + name; }

    private static String type(File f) {
        if (f.isDirectory()) return Document.MIME_TYPE_DIR;
        int dot = f.getName().lastIndexOf('.');
        String m = dot < 0 ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.getName().substring(dot + 1).toLowerCase());
        return m != null ? m : "application/octet-stream";
    }

    private void row(MatrixCursor c, String id) {
        File f;
        try { f = file(id); } catch (FileNotFoundException e) { return; }
        if (!f.exists()) return;
        int flags = f.isDirectory() ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE;
        if (!top(id)) flags |= Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
        c.newRow().add(Document.COLUMN_DOCUMENT_ID, id)
                .add(Document.COLUMN_DISPLAY_NAME, top(id) ? Ubuntu.name(f) : id.substring(id.lastIndexOf('/') + 1))
                .add(Document.COLUMN_MIME_TYPE, type(f)).add(Document.COLUMN_SIZE, f.length())
                .add(Document.COLUMN_LAST_MODIFIED, f.lastModified()).add(Document.COLUMN_FLAGS, flags);
    }

    @Override public Cursor queryRoots(String[] p) {
        MatrixCursor c = new MatrixCursor(p != null ? p : ROOT_COLS);
        if (Ubuntu.installed(getContext()))
            c.newRow().add(Root.COLUMN_ROOT_ID, "ubuntu").add(Root.COLUMN_TITLE, Ubuntu.name(Ubuntu.root(getContext()))).add(Root.COLUMN_SUMMARY, "Virtual Machine")
                    .add(Root.COLUMN_ICON, R.mipmap.ic_launcher).add(Root.COLUMN_DOCUMENT_ID, Ubuntu.root(getContext()).getName() + ":/")
                    .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD | Root.FLAG_LOCAL_ONLY)
                    .add(Root.COLUMN_AVAILABLE_BYTES, Ubuntu.root(getContext()).getUsableSpace());
        return c;
    }

    @Override public Cursor queryDocument(String id, String[] p) throws FileNotFoundException {
        if (!file(id).exists()) throw new FileNotFoundException(id);
        MatrixCursor c = new MatrixCursor(p != null ? p : DOC_COLS);
        row(c, id);
        return c;
    }

    @Override public Cursor queryChildDocuments(String id, String[] p, String order) throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(p != null ? p : DOC_COLS);
        String[] names = file(id).list();
        if (names != null) for (String n : names) row(c, child(id, n));
        c.setNotificationUri(getContext().getContentResolver(), DocumentsContract.buildChildDocumentsUri(getContext().getPackageName() + ".files", id));
        return c;
    }

    private void changed(String id) {
        getContext().getContentResolver().notifyChange(DocumentsContract.buildChildDocumentsUri(getContext().getPackageName() + ".files", parent(id)), null);
    }

    @Override public boolean isChildDocument(String parent, String id) {
        try { return id.startsWith(top(parent) ? parent : parent + "/") && file(id).toPath().startsWith(file(parent).toPath()); }
        catch (FileNotFoundException e) { return false; }
    }

    @Override public String getDocumentType(String id) throws FileNotFoundException { return type(file(id)); }

    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal s) throws FileNotFoundException {
        return ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode));
    }

    private static void checkName(String name) throws FileNotFoundException {
        if (name.isEmpty() || name.contains("/") || name.equals(".") || name.equals("..")) throw new FileNotFoundException("Bad name");
    }

    @Override public String createDocument(String parent, String mime, String name) throws FileNotFoundException {
        checkName(name);
        String id = child(parent, name);
        for (int i = 1; file(id).exists(); i++) id = child(parent, name + " (" + i + ")");
        try {
            if (!(Document.MIME_TYPE_DIR.equals(mime) ? file(id).mkdir() : file(id).createNewFile())) throw new FileNotFoundException(id);
        } catch (IOException e) { throw new FileNotFoundException(e.getMessage()); }
        changed(id);
        return id;
    }

    /** The entry itself, with symlinks resolved only in its parent, so deleting a link leaves its target alone. */
    private File entry(String id) throws FileNotFoundException {
        String name = id.substring(id.lastIndexOf('/') + 1);
        checkName(name);
        return new File(file(parent(id)), name);
    }

    @Override public void deleteDocument(String id) throws FileNotFoundException {
        try { Ubuntu.delete(entry(id)); } catch (IOException e) { throw new FileNotFoundException(e.getMessage()); }
        changed(id);
    }

    @Override public String renameDocument(String id, String name) throws FileNotFoundException {
        checkName(name);
        String to = child(parent(id), name);
        if (entry(to).exists() || !entry(id).renameTo(entry(to))) throw new FileNotFoundException("Cannot rename to " + name);
        changed(id);
        return to;
    }
}
