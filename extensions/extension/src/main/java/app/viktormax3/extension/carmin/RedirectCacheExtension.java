package app.viktormax3.extension.carmin;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.widget.Toast;

import java.io.File;

@SuppressWarnings("unused")
public final class RedirectCacheExtension {

    private static final String TARGET_SUBFOLDER = "Carmin";
    private static final int REQUEST_LEGACY_STORAGE = 4301;
    private static boolean permissionPromptShown = false;

    private RedirectCacheExtension() {
    }

    /**
     * Returns /sdcard/Download/Carmin when writable, falling back to internal cache
     * if storage permission has not been granted yet so the app never crashes.
     */
    public static File getCustomCacheDir(Context context) {
        @SuppressWarnings("deprecation")
        File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File targetDir = new File(downloadsDir, TARGET_SUBFOLDER);
        if ((targetDir.exists() || targetDir.mkdirs()) && targetDir.canWrite()) {
            return targetDir;
        }
        return context.getCacheDir();
    }

    /**
     * Prompts once per process for storage permission when opening DocumentViewActivity.
     */
    public static void ensureStoragePermission(Activity activity) {
        if (activity == null || permissionPromptShown) {
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                permissionPromptShown = true;
                Toast.makeText(
                    activity,
                    "Activa 'Acceso a todos los archivos' para guardar en Download/Carmin",
                    Toast.LENGTH_LONG
                ).show();
                try {
                    Intent intent = new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + activity.getPackageName())
                    );
                    activity.startActivity(intent);
                } catch (Exception ignored) {
                    try {
                        activity.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    } catch (Exception ignored2) {
                    }
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissionPromptShown = true;
                activity.requestPermissions(
                    new String[] {
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    },
                    REQUEST_LEGACY_STORAGE
                );
            }
        }
    }
}
