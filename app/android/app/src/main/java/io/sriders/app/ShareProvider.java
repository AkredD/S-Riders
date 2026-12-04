package io.sriders.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** Provides one original FIT ride to a recipient granted access by the Android Sharesheet. */
public final class ShareProvider extends ContentProvider {
    private static final String RIDE_SEGMENT = "ride";
    private static final Pattern FILE_ID = Pattern.compile("[0-9a-f]{64}");
    private static final String[] DEFAULT_COLUMNS = {
        OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE
    };

    private LocalLibrary library;
    private String providerAuthority;

    public static Uri uri(Context context, String id) {
        if (!FILE_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Invalid ride id");
        }
        return new Uri.Builder().scheme("content")
            .authority(authority(context))
            .appendPath(RIDE_SEGMENT)
            .appendPath(id)
            .build();
    }

    @Override public boolean onCreate() {
        Context context = Objects.requireNonNull(getContext());
        library = new LocalLibrary(context);
        providerAuthority = authority(context);
        return true;
    }

    @Override public String getType(Uri uri) {
        LocalLibrary.Entry entry = ride(uri);
        return entry == null ? null : entry.mimeType;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        String[] columns = projection == null ? DEFAULT_COLUMNS : projection;
        MatrixCursor results = new MatrixCursor(columns, 1);
        LocalLibrary.Entry entry = ride(uri);
        if (entry == null) return results;

        MatrixCursor.RowBuilder row = results.newRow();
        for (String column : columns) {
            row.add(switch (column) {
                case OpenableColumns.DISPLAY_NAME -> entry.displayName;
                case OpenableColumns.SIZE -> entry.sizeBytes;
                default -> null;
            });
        }
        return results;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        LocalLibrary.Entry entry = ride(uri);
        if (!"r".equals(mode) || entry == null) {
            throw new FileNotFoundException("Read-only FIT ride");
        }
        try {
            File original = library.originalFile(entry.id);
            if (original != null) {
                return ParcelFileDescriptor.open(original, ParcelFileDescriptor.MODE_READ_ONLY);
            }
        } catch (IOException unavailable) {
            throw new FileNotFoundException("FIT ride unavailable");
        }
        throw new FileNotFoundException("FIT ride unavailable");
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Read-only provider");
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException("Read-only provider");
    }

    @Override public int delete(Uri uri, String selection, String[] args) {
        throw new UnsupportedOperationException("Read-only provider");
    }

    private LocalLibrary.Entry ride(Uri uri) {
        if (!"content".equals(uri.getScheme()) || !providerAuthority.equals(uri.getAuthority())) {
            return null;
        }
        List<String> segments = uri.getPathSegments();
        if (segments.size() != 2 || !RIDE_SEGMENT.equals(segments.get(0))
                || !FILE_ID.matcher(segments.get(1)).matches()) {
            return null;
        }
        try {
            LocalLibrary.Entry entry = library.find(segments.get(1));
            return entry != null && entry.kind == LocalLibrary.Kind.RIDE ? entry : null;
        } catch (IOException unavailable) {
            return null;
        }
    }

    private static String authority(Context context) {
        return context.getPackageName() + ".share";
    }
}
