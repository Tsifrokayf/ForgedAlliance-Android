package dev.draiget.scfare;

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
import java.util.List;

/**
 * Serves the zips Share log makes (Logs.shared), read-only, to the app the share sheet hands one to: the provider isn't
 * exported, so a share or the signed client needs a grant for the exact URI.
 */
public final class LogProvider extends ContentProvider {
    static Uri uri(Context context, File zip) {
        Uri.Builder uri = new Uri.Builder().scheme("content").authority(context.getPackageName() + ".logs");
        if (Logs.clientFolder(context).equals(zip.getParentFile())) {
            uri.appendPath("game_logs");
        }
        return uri.appendPath(zip.getName()).build();
    }

    static File apkUpdatesDir(Context context) {
        File dir = new File(context.getCacheDir(), "apk_updates");
        if (!dir.isDirectory()) {
            dir.mkdirs();
        }
        return dir;
    }

    static Uri apkUri(Context context, File apk) {
        return new Uri.Builder()
            .scheme("content")
            .authority(context.getPackageName() + ".logs")
            .appendPath("apk_updates")
            .appendPath(apk.getName())
            .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    /** The zip or update APK `uri` names, restricted strictly to its own folder. */
    private File file(Uri uri) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        List<String> path = uri.getPathSegments();
        boolean client = path.size() == 2 && "game_logs".equals(path.get(0));
        boolean apkUpdate = path.size() == 2 && "apk_updates".equals(path.get(0));
        File folder = apkUpdate ? apkUpdatesDir(getContext())
            : (client ? Logs.clientFolder(getContext()) : Logs.shared(getContext()));
        File file = name != null && (client || apkUpdate || path.size() == 1) ? new File(folder, name) : null;
        if (file == null || !folder.equals(file.getParentFile()) || !file.isFile()) {
            throw new FileNotFoundException(String.valueOf(uri));
        }
        return file;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) {
            throw new FileNotFoundException("read-only: " + uri);
        }
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File file;
        try {
            file = file(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        String[] columns = projection != null ? projection
            : new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        Object[] row = new Object[columns.length];
        for (int i = 0; i < columns.length; ++i) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) {
                row[i] = file.getName();
            } else if (OpenableColumns.SIZE.equals(columns[i])) {
                row[i] = file.length();
            }
        }
        MatrixCursor cursor = new MatrixCursor(columns, 1);
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        if (uri != null && uri.getLastPathSegment() != null
            && uri.getLastPathSegment().toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
            return "application/vnd.android.package-archive";
        }
        return "application/zip";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }
}
