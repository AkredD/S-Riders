package io.sriders.app;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** Installs verified pack files through the Android Storage Access Framework. */
final class S510MapStorage {
    private static final String PROVIDER = "com.android.externalstorage.documents";
    private static final Pattern FAT_VOLUME = Pattern.compile("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}");
    private static final String[] MAP_PATH = {"Rustfw", "Maps", "osm"};
    private static final String[] CHILD_COLUMNS = {Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE};

    record Result(int installed, int present, int conflicts, boolean attributionConflict, long bytes, boolean failed) {}
    record Child(Uri uri, boolean directory) {}

    static final class WrongFolder extends IOException {}

    private final ContentResolver resolver;
    private final Uri tree;
    private final byte[] buffer = new byte[64 * 1024];

    S510MapStorage(ContentResolver resolver, Uri tree) {
        this.resolver = resolver;
        this.tree = tree;
    }

    Result install(S510MapArchive archive) throws IOException {
        Uri folder = mapFolder();
        Map<String, Child> existing = children(folder);
        int installed = 0;
        int present = 0;
        int conflicts = 0;
        boolean attributionConflict = false;
        long bytes = 0;
        boolean failed = false;
        try {
            for (S510MapArchive.Entry entry : archive.entries()) {
                Child file = existing.get(entry.name());
                if (file != null) {
                    boolean same = !file.directory() && matches(file.uri(), entry);
                    if (!entry.pack()) attributionConflict = !same;
                    else if (same) present++;
                    else conflicts++;
                    continue;
                }
                installFile(folder, entry);
                bytes += entry.size();
                if (entry.pack()) installed++;
            }
        } catch (IOException | RuntimeException error) {
            failed = true;
        }
        return new Result(installed, present, conflicts, attributionConflict, bytes, failed);
    }

    private Uri mapFolder() throws IOException {
        if (!PROVIDER.equals(tree.getAuthority()) || !DocumentsContract.isTreeUri(tree)) throw new WrongFolder();
        String id = DocumentsContract.getTreeDocumentId(tree);
        int separator = id.indexOf(':');
        if (separator <= 0 || !FAT_VOLUME.matcher(id.substring(0, separator)).matches()) throw new WrongFolder();
        String selected = id.substring(separator + 1);
        int levels;
        if (selected.isEmpty()) levels = 0;
        else if (selected.equalsIgnoreCase("Rustfw")) levels = 1;
        else if (selected.equalsIgnoreCase("Rustfw/Maps")) levels = 2;
        else if (selected.equalsIgnoreCase("Rustfw/Maps/osm")) levels = 3;
        else throw new WrongFolder();

        Uri current = DocumentsContract.buildDocumentUriUsingTree(tree, id);
        for (int i = levels; i < MAP_PATH.length; i++) {
            String name = MAP_PATH[i];
            Child child = children(current).get(name.toUpperCase(Locale.ROOT));
            if (child != null) {
                if (!child.directory()) throw new WrongFolder();
                current = child.uri();
            } else {
                if (i == 0) throw new WrongFolder(); // A recognised S-Riders volume has a Rustfw folder.
                current = DocumentsContract.createDocument(resolver, current, Document.MIME_TYPE_DIR, name);
                if (!isNamed(current, name)) throw new IOException("Could not create the map folder");
            }
        }
        return current;
    }

    private Map<String, Child> children(Uri folder) throws IOException {
        Uri query = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(folder));
        Map<String, Child> children = new HashMap<>();
        try (Cursor rows = resolver.query(query, CHILD_COLUMNS, null, null, null)) {
            if (rows == null) throw new IOException("Could not read the S510 folder");
            while (rows.moveToNext()) {
                String name = rows.getString(0).toUpperCase(Locale.ROOT);
                Uri child = DocumentsContract.buildDocumentUriUsingTree(tree, rows.getString(1));
                children.put(name, new Child(child, Document.MIME_TYPE_DIR.equals(rows.getString(2))));
            }
        }
        return children;
    }

    private void installFile(Uri folder, S510MapArchive.Entry entry) throws IOException {
        // Temporary files are in the same folder for rename, with a suffix the S510 renderer ignores.
        Uri temporary = DocumentsContract.createDocument(resolver, folder, "application/octet-stream",
                "sriders-" + UUID.randomUUID() + ".part");
        if (temporary == null) throw new IOException("Could not open a temporary file on the S510");
        try {
            ParcelFileDescriptor fd = resolver.openFileDescriptor(temporary, "w");
            if (fd == null) throw new IOException("Could not write to the S510");
            try (ParcelFileDescriptor.AutoCloseOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(fd);
                    InputStream in = Files.newInputStream(entry.file().toPath())) {
                for (int n; (n = in.read(buffer)) != -1; ) out.write(buffer, 0, n);
                out.getFD().sync();
            }
            if (!matches(temporary, entry)) throw new IOException("Read-back differs on the S510");
            Uri renamed = DocumentsContract.renameDocument(resolver, temporary, entry.name());
            if (renamed == null) throw new IOException("Could not publish the verified file");
            temporary = renamed;
            // Some Android providers add a numeric suffix on collisions. The S510 requires the exact name.
            if (!isNamed(renamed, entry.name())) throw new IOException("A map file with this name appeared");
            temporary = null;
        } finally {
            if (temporary != null) {
                try {
                    DocumentsContract.deleteDocument(resolver, temporary);
                } catch (IOException | RuntimeException ignored) {
                    // A disconnected S510 can retain a partial file, which its renderer ignores.
                }
            }
        }
    }

    private static boolean isNamed(Uri uri, String name) {
        if (uri == null) return false;
        String id = DocumentsContract.getDocumentId(uri);
        return name.equals(id.substring(id.lastIndexOf('/') + 1));
    }

    private boolean matches(Uri file, S510MapArchive.Entry entry) throws IOException {
        MessageDigest digest = S510MapArchive.sha256();
        long bytes = 0;
        try (InputStream in = resolver.openInputStream(file)) {
            if (in == null) throw new IOException("Could not read a map file on the S510");
            for (int n; (n = in.read(buffer)) != -1; ) {
                bytes += n;
                if (bytes > entry.size()) return false;
                digest.update(buffer, 0, n);
            }
        }
        return bytes == entry.size() && MessageDigest.isEqual(digest.digest(), entry.digest());
    }
}
