package app.viktormax3.extension.carmin;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.DisplayCutout;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@SuppressWarnings("unused")
public final class RedirectCacheExtension {

    private static final String TARGET_SUBFOLDER = "Carmin";
    private static final String PREFS_NAME = "carmin_patch_exports";
    private static final int MAX_FILENAME_BASE_LENGTH = 120;
    private static final Pattern NUMERIC_ENTITY_PATTERN = Pattern.compile("&#(x?[0-9a-fA-F]+);");
    private static final ExecutorService EXPORT_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final ConcurrentHashMap<String, String> DOCUMENT_NAMES = new ConcurrentHashMap<>();

    private RedirectCacheExtension() {
    }

    /**
     * Fixes Android 15 edge-to-edge and fullscreen mode so content is never covered by
     * the display cutout (notch) or navigation bar.
     */
    public static void fixDisplayAndInsets(Activity activity) {
        if (activity == null) {
            return;
        }
        // Post onto the main Looper so requestWindowFeature() and setContentView() in onCreate()
        // complete first before touching DecorView or AppCompat's root container.
        new Handler(Looper.getMainLooper()).post(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            Window window = activity.getWindow();
            if (window == null) {
                return;
            }
            boolean isFullscreen = activity
                .getSharedPreferences("Carmin", Context.MODE_PRIVATE)
                .getBoolean("fullscreen-mode", false);
            applyWindowInsetsFix(activity, window, window.getDecorView(), isFullscreen);
        });
    }

    private static void applyWindowInsetsFix(
        Activity activity,
        Window window,
        View decorView,
        boolean isFullscreen
    ) {
        View target = (decorView instanceof ViewGroup && ((ViewGroup) decorView).getChildCount() > 0)
            ? ((ViewGroup) decorView).getChildAt(0)
            : activity.findViewById(android.R.id.content);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);

            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                if (isFullscreen) {
                    controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    );
                } else {
                    controller.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    boolean isNight = (activity.getResources().getConfiguration().uiMode
                        & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
                    int appearance = isNight
                        ? 0
                        : (WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                    controller.setSystemBarsAppearance(
                        appearance,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    );
                }
            }

            if (target != null) {
                target.setOnApplyWindowInsetsListener((v, windowInsets) -> {
                    Insets insets = windowInsets.getInsets(
                        WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout()
                            | WindowInsets.Type.ime()
                    );
                    v.setPadding(insets.left, insets.top, insets.right, insets.bottom);
                    return WindowInsets.CONSUMED;
                });
                target.requestApplyInsets();
            }
        } else if (isFullscreen) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                WindowManager.LayoutParams lp = window.getAttributes();
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                window.setAttributes(lp);
            }
            @SuppressWarnings("deprecation")
            int flags = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            decorView.setSystemUiVisibility(flags);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && target != null) {
                target.setOnApplyWindowInsetsListener((v, windowInsets) -> {
                    DisplayCutout cutout = windowInsets.getDisplayCutout();
                    if (cutout != null) {
                        v.setPadding(
                            cutout.getSafeInsetLeft(),
                            cutout.getSafeInsetTop(),
                            cutout.getSafeInsetRight(),
                            cutout.getSafeInsetBottom()
                        );
                    }
                    return windowInsets.consumeDisplayCutout();
                });
                target.requestApplyInsets();
            }
        }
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
     * Records the human-readable document title for a document ID before download finishes.
     */
    public static void registerDocumentName(String docId, String rawName) {
        if (docId == null || docId.isEmpty() || rawName == null) {
            return;
        }
        String sanitized = sanitizeFileName(unescapeHtmlEntities(rawName));
        if (!sanitized.isEmpty()) {
            DOCUMENT_NAMES.put(docId, sanitized);
        }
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
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String sourceKey = sourceFile.getName();

        String savedUriString = prefs.getString(sourceKey, null);
        if (savedUriString != null && mediaStoreEntryExists(resolver, Uri.parse(savedUriString))) {
            return;
        }

        String relativePath = Environment.DIRECTORY_DOWNLOADS + File.separator + TARGET_SUBFOLDER;
        Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String targetDisplayName = buildTargetDisplayName(sourceKey, (candidate) ->
            mediaStoreDisplayNameExists(resolver, collection, candidate, relativePath)
        );

        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, targetDisplayName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, resolveMimeType(sourceKey));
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
                prefs.edit().putString(sourceKey, itemUri.toString()).apply();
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
            String sourceName = sourceFile.getName();
            String targetName = buildTargetDisplayName(sourceName, (candidate) -> {
                File f = new File(targetDir, candidate);
                return f.exists() && f.length() != sourceFile.length();
            });
            File dest = new File(targetDir, targetName);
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

    private interface NameConflictChecker {
        boolean exists(String displayName);
    }

    private static String buildTargetDisplayName(String sourceFileName, NameConflictChecker conflictChecker) {
        int dot = sourceFileName.lastIndexOf('.');
        String docId = dot > 0 ? sourceFileName.substring(0, dot) : sourceFileName;
        String ext = dot > 0 ? sourceFileName.substring(dot) : "";

        String readable = DOCUMENT_NAMES.get(docId);
        if (readable == null || readable.isEmpty()) {
            return sourceFileName;
        }

        String preferred = readable + ext;
        if (!conflictChecker.exists(preferred)) {
            return preferred;
        }

        String disambiguated = readable + " (" + docId + ")" + ext;
        if (!conflictChecker.exists(disambiguated)) {
            return disambiguated;
        }
        return sourceFileName;
    }

    private static boolean mediaStoreEntryExists(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[] { MediaStore.MediaColumns._ID }, null, null, null)) {
            return cursor != null && cursor.moveToFirst();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean mediaStoreDisplayNameExists(
        ContentResolver resolver,
        Uri collection,
        String displayName,
        String relativePath
    ) {
        String[] projection = new String[] { MediaStore.MediaColumns._ID };
        String selection = MediaStore.MediaColumns.DISPLAY_NAME + "=? AND "
            + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
        String[] selectionArgs = new String[] { displayName, relativePath + "%" };
        try (Cursor cursor = resolver.query(collection, projection, selection, selectionArgs, null)) {
            return cursor != null && cursor.moveToFirst();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String unescapeHtmlEntities(String input) {
        String result = input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ");
        Matcher matcher = NUMERIC_ENTITY_PATTERN.matcher(result);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String code = matcher.group(1);
            String replacement = "";
            try {
                int cp = code.startsWith("x") || code.startsWith("X")
                    ? Integer.parseInt(code.substring(1), 16)
                    : Integer.parseInt(code, 10);
                if (cp > 0 && Character.isValidCodePoint(cp)) {
                    replacement = new String(Character.toChars(cp));
                }
            } catch (NumberFormatException ignored) {
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String sanitizeFileName(String raw) {
        String cleaned = raw
            .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", " ")
            .replaceAll("\\s+", " ")
            .trim();
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1).trim();
        }
        while (cleaned.endsWith(".")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        if (cleaned.length() > MAX_FILENAME_BASE_LENGTH) {
            cleaned = cleaned.substring(0, MAX_FILENAME_BASE_LENGTH).trim();
        }
        return cleaned;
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
