package com.devz.ut3;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Where the player's game is and whether it is all there. The launcher uses it
 * to start the game straight away when the files check out, and to open its
 * install screen when they do not.
 *
 * A game is one of: a disc image (game.iso / game.xiso), the extracted disc
 * (game/, with default.xex), or a disc image played from where Android keeps it.
 */
final class GameFiles {
    static final String PREFS = "ut3";
    static final String PREF_IN_PLACE_URI = "in_place_uri";
    /** Written after an extraction: how many files and bytes the disc had. */
    static final String MARKER = ".ut3_install";

    enum Kind { ISO, TREE, IN_PLACE }

    static final class Location {
        final Kind kind;
        /** Path of the image or folder; for IN_PLACE, the image's Uri. */
        final String root;
        final String where;

        Location(Kind kind, String root, String where) {
            this.kind = kind;
            this.root = root;
            this.where = where;
        }
    }

    private GameFiles() {
    }

    static File internalDir(Context context) {
        File dir = context.getExternalFilesDir(null);
        return dir != null ? dir : context.getFilesDir();
    }

    /** The app's folder on the removable SD card, or null when there is none. */
    static File sdDir(Context context) {
        File primary = context.getExternalFilesDir(null);
        for (File dir : context.getExternalFilesDirs(null)) {
            if (dir != null && !dir.equals(primary) && Environment.isExternalStorageRemovable(dir)
                    && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(dir))) {
                return dir;
            }
        }
        return null;
    }

    /** The first game that is complete: internal storage, then the SD card, then in place. */
    static Location find(Context context) {
        File[] dirs = {internalDir(context), sdDir(context)};
        String[] names = {"internal", "sd"};
        for (int i = 0; i < dirs.length; i++) {
            File dir = dirs[i];
            if (dir == null) {
                continue;
            }
            for (String image : new String[]{"game.iso", "game.xiso", "game/game.iso"}) {
                File file = new File(dir, image);
                if (file.isFile() && isDisc(file)) {
                    return new Location(Kind.ISO, file.getAbsolutePath(), names[i]);
                }
            }
            File tree = new File(dir, "game");
            if (treeComplete(tree)) {
                return new Location(Kind.TREE, tree.getAbsolutePath(), names[i]);
            }
        }
        String saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(PREF_IN_PLACE_URI, null);
        if (saved != null) {
            Uri uri = Uri.parse(saved);
            if (isDisc(context, uri)) {
                return new Location(Kind.IN_PLACE, saved, "in place");
            }
        }
        return null;
    }

    static boolean isDisc(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            return XisoExtractor.findBase(in.getChannel()) >= 0;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static boolean isDisc(Context context, Uri uri) {
        try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(uri, "r");
             FileInputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            return XisoExtractor.findBase(in.getChannel()) >= 0;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * An extracted disc is complete when default.xex is there and, if the
     * launcher extracted it, the marker's file and byte counts match what is on
     * disk. A folder the player copied by hand has no marker: default.xex and
     * UTGame are all that can be asked of it.
     */
    static boolean treeComplete(File tree) {
        File xex = new File(tree, "default.xex");
        if (!xex.isFile() || xex.length() == 0 || !new File(tree, "UTGame").isDirectory()) {
            return false;
        }
        File marker = new File(tree, MARKER);
        if (!marker.isFile()) {
            return true;
        }
        try {
            long files = -1;
            long bytes = -1;
            for (String line : Files.readAllLines(marker.toPath(), StandardCharsets.UTF_8)) {
                if (line.startsWith("files=")) {
                    files = Long.parseLong(line.substring(6).trim());
                } else if (line.startsWith("bytes=")) {
                    bytes = Long.parseLong(line.substring(6).trim());
                }
            }
            long[] found = new long[2];
            count(tree, found);
            return found[0] - 1 == files && found[1] == bytes;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    // Files and bytes under dir, marker included in the file count only.
    private static void count(File dir, long[] totals) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                count(child, totals);
            } else if (child.getName().equals(MARKER)) {
                totals[0]++;
            } else {
                totals[0]++;
                totals[1] += child.length();
            }
        }
    }

    static void writeMarker(File tree, long files, long bytes) throws IOException {
        Files.write(new File(tree, MARKER).toPath(),
                ("files=" + files + "\nbytes=" + bytes + "\n").getBytes(StandardCharsets.UTF_8));
    }

    static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }

    /** Removes every installed copy of the game in {@code dir}, to make room for a new one. */
    static void clearInstalls(File dir) {
        if (dir == null) {
            return;
        }
        new File(dir, "game.iso").delete();
        new File(dir, "game.xiso").delete();
        new File(dir, "game.iso.part").delete();
        deleteRecursively(new File(dir, "game"));
        deleteRecursively(new File(dir, "game.part"));
    }

    static void forgetInPlace(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit().remove(PREF_IN_PLACE_URI).apply();
    }
}
