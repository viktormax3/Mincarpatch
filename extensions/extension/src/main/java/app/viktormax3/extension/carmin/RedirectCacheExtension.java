package app.viktormax3.extension.carmin;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@SuppressWarnings("unused")
public final class RedirectCacheExtension {

    private static final String TARGET_SUBFOLDER = "Carmin";
    private static final ExecutorService EXPORT_EXECUTOR = Executors.newSingleThreadExecutor();

    private RedirectCacheExtension() {
    }

    /**
     * Uses app-specific external files dir (no permissions required on Android 5-15),
     * keeping downloaded documents separate from internal cache auto-cleanup.
     */
    public static File getCustomCacheDir(Context context) {
        File extDir = context.getExternalFilesDir(null);
        if (extDir != null && (extDir.exists() || extDir.mkdirs())) {
            return extDir;
        }
        return context.getCacheDir();
    }

    /**
     * Copies a downloaded/cached document to /sdcard/Download/Carmin using MediaStore.Downloads
     * on Android 10+ (requires zero storage permissions).
     */
    public static void exportToDownloadsAsync(Context context, Object result) {
        if (context == null || !(result instanceof File)) {
            return;
        }
        final File sourceFile = (File) result;
        if (!sourceFile.exists() || !sourceFile.isFile() || sourceFile.length() <= 0L) {
            return;
        }
        final Context appContext = context.getApplicationContext();
        EXPORT_EXECUTOR.execute(() -> exportFile(appContext, sourceFile));
    }

    private static void exportFile(Context context, File sourceFile) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportWithMediaStore(context, sourceFile);
            } else {
                exportLegacy(sourceFile);
            }
        } catch (Throwable ignored) {
            // Never crash document viewing if export fails.
        }
    }

    private static void exportWithMediaStore(Context context, File sourceFile) throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return;
        }

        ContentResolver resolver = context.getContentResolver();
        String fileName = sourceFile.getName();
        String relativePath = Environment.DIRECTORY_DOWNLOADS + File.separator + TARGET_SUBFOLDER;
        Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);

        String[] projection = new String[] { MediaStore.MediaColumns._ID };
        String selection = MediaStore.MediaColumns.DISPLAY_NAME + "=? AND "
            + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
        String[] selectionArgs = new String[] { fileName, relativePath + "%" };

        try (Cursor cursor = resolver.query(collection, projection, selection, selectionArgs, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                return;
            }
        }

        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, resolveMimeType(fileName));
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri itemUri = resolver.insert(collection, values);
        if (itemUri == null) {
            return;
        }

        boolean copied = false;
        try (
            InputStream in = new FileInputStream(sourceFile);
            OutputStream out = resolver.openOutputStream(itemUri)
        ) {
            if (out != null) {
                copyStream(in, out);
                copied = true;
            }
        } finally {
            if (copied) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(itemUri, done, null, null);
            } else {
                resolver.delete(itemUri, null, null);
            }
        }
    }

    private static void exportLegacy(File sourceFile) throws Exception {
        @SuppressWarnings("deprecation")
        File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File targetDir = new File(downloadsDir, TARGET_SUBFOLDER);
        if ((targetDir.exists() || targetDir.mkdirs()) && targetDir.canWrite()) {
            File dest = new File(targetDir, sourceFile.getName());
            if (dest.exists() && dest.length() == sourceFile.length()) {
                return;
            }
            try (
                InputStream in = new FileInputStream(sourceFile);
                OutputStream out = new FileOutputStream(dest)
            ) {
                copyStream(in, out);
            }
        }
    }

    private static void copyStream(InputStream in, OutputStream out) throws Exception {
        byte[] buffer = new byte[16 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        out.flush();
    }

    private static String resolveMimeType(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        return "application/octet-stream";
    }
}
