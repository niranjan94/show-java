package org.showjava.verification;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;

public final class FixtureProvider extends DocumentsProvider {
    static final String AUTHORITY = "org.showjava.verification.documents";
    static final String MIME = "application/vnd.android.package-archive";
    static final String NAME = "Share fixture.apk";

    @Override public boolean onCreate() {
        return true;
    }

    @Override public Cursor queryRoots(String[] projection) {
        return row(projection, new String[] {
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS,
        }, new Object[] {"fixtures", "root", "Hybrid verification", Root.FLAG_LOCAL_ONLY});
    }

    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        boolean root = id.equals("root");
        if (!root && !id.equals("fixture")) throw new FileNotFoundException(id);
        return row(projection, new String[] {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_FLAGS,
        }, new Object[] {id, root ? "Hybrid verification" : NAME, root ? Document.MIME_TYPE_DIR : MIME,
            root ? null : payload().length(), 0});
    }

    @Override public Cursor queryChildDocuments(String parent, String[] projection, String sort)
            throws FileNotFoundException {
        if (!parent.equals("root")) throw new FileNotFoundException(parent);
        return queryDocument("fixture", projection);
    }

    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        if (!id.equals("fixture") || !mode.equals("r")) throw new FileNotFoundException(id);
        return ParcelFileDescriptor.open(payload(), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private synchronized File payload() throws FileNotFoundException {
        File file = new File(getContext().getCacheDir(), NAME);
        if (!file.isFile()) {
            try (var input = getContext().getAssets().open("fixture.apk")) {
                Files.copy(input, file.toPath());
            } catch (IOException error) {
                var missing = new FileNotFoundException(NAME);
                missing.initCause(error);
                throw missing;
            }
        }
        return file;
    }

    private static Cursor row(String[] projection, String[] columns, Object[] values) {
        var cursor = new MatrixCursor(projection == null ? columns : projection);
        var row = cursor.newRow();
        for (int index = 0; index < columns.length; index++) {
            row.add(columns[index], values[index]);
        }
        return cursor;
    }
}
