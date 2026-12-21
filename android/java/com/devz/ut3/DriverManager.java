package com.devz.ut3;

import android.content.Context;
import android.net.Uri;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The Vulkan driver the player imported (a zip as shared by the emulator
 * community: meta.json plus the driver library). No driver ships with the app:
 * without an import the phone's own driver is used.
 */
final class DriverManager {
    private static final String PREF_LIB = "driver_lib";
    private static final String PREF_NAME = "driver_name";

    private DriverManager() {
    }

    /** Private folder of the imported driver (loadable code cannot live on shared storage). */
    static File dir(Context context) {
        return new File(context.getFilesDir(), "driver");
    }

    /** File name of the imported driver's library, or null to use the phone's own driver. */
    static String activeLibrary(Context context) {
        String lib = context.getSharedPreferences(GameFiles.PREFS, Context.MODE_PRIVATE).getString(PREF_LIB, null);
        return lib != null && new File(dir(context), lib).isFile() ? lib : null;
    }

    /** Display name of the imported driver, or null when none is in use. */
    static String activeName(Context context) {
        if (activeLibrary(context) == null) {
            return null;
        }
        return context.getSharedPreferences(GameFiles.PREFS, Context.MODE_PRIVATE).getString(PREF_NAME, null);
    }

    static void useSystemDriver(Context context) {
        context.getSharedPreferences(GameFiles.PREFS, Context.MODE_PRIVATE).edit()
                .remove(PREF_LIB).remove(PREF_NAME).apply();
        GameFiles.deleteRecursively(dir(context));
    }

    /**
     * Unpacks the zip flat into the driver folder and makes it the active driver.
     * Returns null on success, else a message for the player.
     */
    static String importZip(Context context, Uri uri) {
        File staging = new File(context.getFilesDir(), "driver.new");
        GameFiles.deleteRecursively(staging);
        staging.mkdirs();
        String library = null;
        String name = null;
        String firstSo = null;
        try (InputStream raw = context.getContentResolver().openInputStream(uri);
             ZipInputStream zip = new ZipInputStream(raw)) {
            ZipEntry entry;
            byte[] buffer = new byte[256 << 10];
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String base = new File(entry.getName()).getName();
                if (base.isEmpty() || base.startsWith(".")) {
                    continue;
                }
                File out = new File(staging, base);
                try (OutputStream os = new FileOutputStream(out)) {
                    int n;
                    while ((n = zip.read(buffer)) > 0) {
                        os.write(buffer, 0, n);
                    }
                }
                if (base.endsWith(".so") && firstSo == null) {
                    firstSo = base;
                }
                if (base.equals("meta.json")) {
                    JSONObject meta = new JSONObject(readAll(out));
                    library = meta.optString("libraryName", null);
                    name = meta.optString("name", null);
                }
            }
        } catch (IOException | RuntimeException | JSONException e) {
            GameFiles.deleteRecursively(staging);
            return String.valueOf(e.getMessage());
        }
        if (library == null || library.isEmpty()) {
            library = firstSo;
        }
        if (library == null || !new File(staging, library).isFile()) {
            GameFiles.deleteRecursively(staging);
            return "NO_DRIVER";
        }
        GameFiles.deleteRecursively(dir(context));
        if (!staging.renameTo(dir(context))) {
            return "RENAME";
        }
        context.getSharedPreferences(GameFiles.PREFS, Context.MODE_PRIVATE).edit()
                .putString(PREF_LIB, library)
                .putString(PREF_NAME, name != null && !name.isEmpty() ? name : library).apply();
        return null;
    }

    private static String readAll(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                bytes.write(buffer, 0, n);
            }
            return bytes.toString("UTF-8");
        }
    }
}
