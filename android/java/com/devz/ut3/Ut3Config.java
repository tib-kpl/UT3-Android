package com.devz.ut3;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Reads and writes single values of ut3.toml (the game's settings file, read at launch). */
final class Ut3Config {
    private Ut3Config() {
    }

    static File file(Context context) {
        return new File(GameFiles.internalDir(context), "ut3.toml");
    }

    /** The raw value of key (without quotes), or fallback. */
    static String get(Context context, String key, String fallback) {
        try {
            for (String line : Files.readAllLines(file(context).toPath(), StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (t.startsWith(key) && t.substring(key.length()).trim().startsWith("=")) {
                    String value = t.substring(t.indexOf('=') + 1).trim();
                    int comment = value.indexOf('#');
                    if (comment >= 0) {
                        value = value.substring(0, comment).trim();
                    }
                    return value.replace("\"", "");
                }
            }
        } catch (IOException | RuntimeException e) {
            // No file yet: the game writes its defaults on its first run.
        }
        return fallback;
    }

    /** Sets key to value (written as is: quote strings yourself), appending it if absent. */
    static void set(Context context, String key, String value) {
        File file = file(context);
        List<String> lines = new ArrayList<>();
        try {
            if (file.isFile()) {
                lines.addAll(Files.readAllLines(file.toPath(), StandardCharsets.UTF_8));
            }
            boolean found = false;
            for (int i = 0; i < lines.size(); i++) {
                String t = lines.get(i).trim();
                if (t.startsWith(key) && t.substring(key.length()).trim().startsWith("=")) {
                    lines.set(i, key + " = " + value);
                    found = true;
                }
            }
            if (!found) {
                lines.add(key + " = " + value);
            }
            Files.write(file.toPath(), lines, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            // The setting is lost; the game keeps its default.
        }
    }
}
