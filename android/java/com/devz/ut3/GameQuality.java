package com.devz.ut3;

import android.content.Context;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * The 3D render size of the game: UE3's ScreenPercentage, in the console
 * engine config the game ships with (UTGame/Config/Xenon/Cooked/Coalesced.ini, an
 * archive of ini files: a big-endian count, then for each file the length of its
 * name, the name, the length of its text and the text). The game draws the 3D
 * scene at that share of its 1280x720 and scales it up, which is the cheapest
 * way to ease a phone's GPU (pixel shading is what limits the frame rate).
 * Only the digits of the value are replaced, in place, so the archive keeps its
 * layout. Games read straight from a disc image can't be changed.
 */
final class GameQuality {
    private static final String ENGINE_INI = "Xe-UTEngine.ini";
    // At the start of a line: UpscaleScreenPercentage= ends the same way.
    private static final String KEY = "\nScreenPercentage=";
    private static final int VALUE_LENGTH = 10; // "100.000000"

    private GameQuality() {
    }

    private static File archive(Context context) {
        GameFiles.Location location = GameFiles.find(context);
        if (location == null || location.kind != GameFiles.Kind.TREE) {
            return null;
        }
        File file = new File(location.root, "UTGame/Config/Xenon/Cooked/Coalesced.ini");
        return file.isFile() && file.canWrite() ? file : null;
    }

    /** True when the game's files can be changed. */
    static boolean available(Context context) {
        return archive(context) != null;
    }

    /** The current percentage (100 when unknown). */
    static int screenPercentage(Context context) {
        File file = archive(context);
        if (file == null) {
            return 100;
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long at = find(raf);
            if (at < 0) {
                return 100;
            }
            byte[] value = new byte[VALUE_LENGTH];
            raf.seek(at);
            raf.readFully(value);
            return Math.round(Float.parseFloat(new String(value, StandardCharsets.US_ASCII).trim()));
        } catch (Exception e) {
            return 100;
        }
    }

    /** Sets the percentage (10 to 100); false when the file could not be changed. */
    static boolean setScreenPercentage(Context context, int percent) {
        File file = archive(context);
        if (file == null) {
            return false;
        }
        percent = Math.max(10, Math.min(100, percent));
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            long at = find(raf);
            if (at < 0) {
                return false;
            }
            String text = String.format(java.util.Locale.US, "%03d.000000", percent);
            raf.seek(at);
            raf.write(text.getBytes(StandardCharsets.US_ASCII));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Offset of the value of the console engine's ScreenPercentage, or -1. */
    private static long find(RandomAccessFile raf) throws java.io.IOException {
        int files = raf.readInt();
        long offset = 4;
        for (int i = 0; i < files && i < 64; i++) {
            raf.seek(offset);
            int nameLength = raf.readInt();
            byte[] name = new byte[nameLength];
            raf.readFully(name);
            int textLength = raf.readInt();
            long textStart = offset + 4 + nameLength + 4;
            // The name is stored with its end-of-string byte.
            if (new String(name, StandardCharsets.ISO_8859_1).replace("\0", "").endsWith(ENGINE_INI)) {
                byte[] text = new byte[textLength];
                raf.readFully(text);
                String content = new String(text, StandardCharsets.ISO_8859_1);
                int settings = content.indexOf("[SystemSettings]");
                int key = settings < 0 ? -1 : content.indexOf(KEY, settings);
                return key < 0 ? -1 : textStart + key + KEY.length();            }
            offset = textStart + textLength;
        }
        return -1;
    }
}
