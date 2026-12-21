package com.devz.ut3;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Locale;

/**
 * Entry point of the app. The game is the owner's own Xbox 360 disc: this
 * screen takes the disc image (ISO/XISO) and either copies it into the app's
 * storage or plays it from where it is, then starts {@link Ut3Activity}.
 *
 * Files the user placed in the app's files directory (over USB or adb) are used
 * as they are: game.iso, or the extracted disc in game/ (default.xex inside).
 */
public class Ut3LauncherActivity extends Activity {
    static final String EXTRA_GAME_ROOT = "com.devz.ut3.GAME_ROOT";

    private static final int REQUEST_COPY = 1;
    private static final int REQUEST_IN_PLACE = 2;
    private static final String PREFS = "ut3";
    private static final String PREF_IN_PLACE_URI = "in_place_uri";

    // Descriptor of a disc image played from where it is. It must stay open for
    // as long as the game runs, so it lives with the process.
    private static ParcelFileDescriptor sOpenGame;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status;
    private ProgressBar progress;
    private Button play;
    private Button chooseCopy;
    private Button choosePlace;
    private volatile boolean copying;
    private PowerManager.WakeLock wakeLock;

    private static boolean french() {
        return Locale.getDefault().getLanguage().equals("fr");
    }

    private static String tr(String en, String fr) {
        return french() ? fr : en;
    }

    private File filesDir() {
        File dir = getExternalFilesDir(null);
        return dir != null ? dir : getFilesDir();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void buildUi() {
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        column.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("UNREAL TOURNAMENT 3");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.rgb(235, 40, 30));
        title.setGravity(Gravity.CENTER);
        column.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText(tr("Xbox 360 version for Android", "Version Xbox 360 pour Android"));
        subtitle.setTextColor(Color.LTGRAY);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setPadding(0, 0, 0, pad);
        column.addView(subtitle);

        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, pad / 2, 0, pad / 2);
        column.addView(status);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progress.setVisibility(View.GONE);
        column.addView(progress, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        play = new Button(this);
        play.setText(tr("Play", "Jouer"));
        play.setOnClickListener(v -> startGame());
        column.addView(play);

        chooseCopy = new Button(this);
        chooseCopy.setText(tr("Choose the disc image (copy into the app)",
                              "Choisir l'image disque (copie dans l'app)"));
        chooseCopy.setOnClickListener(v -> pickImage(REQUEST_COPY));
        column.addView(chooseCopy);

        choosePlace = new Button(this);
        choosePlace.setText(tr("Choose the disc image (play from where it is)",
                               "Choisir l'image disque (lecture sur place)"));
        choosePlace.setOnClickListener(v -> pickImage(REQUEST_IN_PLACE));
        column.addView(choosePlace);

        TextView help = new TextView(this);
        help.setTextColor(Color.GRAY);
        help.setTextSize(12);
        help.setGravity(Gravity.CENTER);
        help.setPadding(0, pad, 0, 0);
        help.setText(tr(
                "You need your own copy of the game: a disc image (ISO/XISO) of Unreal Tournament 3 "
                        + "for Xbox 360. Copying needs about 7.5 GB of free space; playing from where "
                        + "the file is needs none, but is experimental.\n\n"
                        + "You can also put game.iso, or the extracted disc in a game folder, in:\n"
                        + filesDir().getAbsolutePath(),
                "Il faut votre propre copie du jeu : une image disque (ISO/XISO) d'Unreal Tournament 3 "
                        + "pour Xbox 360. La copie demande environ 7,5 Go libres ; la lecture sur place "
                        + "n'en demande pas, mais reste experimentale.\n\n"
                        + "Vous pouvez aussi deposer game.iso, ou le disque extrait dans un dossier game, ici :\n"
                        + filesDir().getAbsolutePath()));
        column.addView(help);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(16, 16, 18));
        scroll.setFillViewport(true);
        scroll.addView(column);
        setContentView(scroll);
    }

    private boolean gameInFiles() {
        File dir = filesDir();
        return new File(dir, "game.iso").isFile() || new File(dir, "game.xiso").isFile()
                || new File(dir, "game/game.iso").isFile()
                || new File(dir, "game/default.xex").isFile();
    }

    private Uri inPlaceUri() {
        String value = getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_IN_PLACE_URI, null);
        return value == null ? null : Uri.parse(value);
    }

    private void refresh() {
        boolean busy = copying;
        boolean ready = !busy && (gameInFiles() || inPlaceUri() != null);
        play.setVisibility(ready ? View.VISIBLE : View.GONE);
        chooseCopy.setEnabled(!busy);
        choosePlace.setEnabled(!busy);
        if (busy) {
            return;
        }
        progress.setVisibility(View.GONE);
        status.setText(ready
                ? tr("Game found.", "Jeu trouve.")
                : tr("No game yet. Choose your disc image.", "Pas encore de jeu. Choisissez votre image disque."));
    }

    private void pickImage(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        if (request == REQUEST_IN_PLACE) {
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        }
        startActivityForResult(intent, request);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        if (requestCode == REQUEST_IN_PLACE) {
            useInPlace(uri, data);
        } else if (requestCode == REQUEST_COPY) {
            copyImage(uri);
        }
    }

    private void useInPlace(Uri uri, Intent data) {
        if (!looksLikeXbox360Disc(uri)) {
            status.setText(tr("This file is not an Xbox 360 disc image.",
                              "Ce fichier n'est pas une image de disque Xbox 360."));
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(
                    uri, data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException e) {
            status.setText(tr("The file cannot be kept open between runs: copy it instead.",
                              "Ce fichier ne peut pas rester accessible : copiez-le plutot."));
            return;
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(PREF_IN_PLACE_URI, uri.toString()).apply();
        refresh();
    }

    /** XDVDFS volume descriptors sit at sector 32 of the game partition. */
    private boolean looksLikeXbox360Disc(Uri uri) {
        final long[] offsets = {0L, 0xFD90000L, 0x2080000L, 0x18300000L};
        final byte[] magic = "MICROSOFT*XBOX*MEDIA".getBytes();
        try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
             FileInputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            FileChannel channel = in.getChannel();
            for (long offset : offsets) {
                ByteBuffer buffer = ByteBuffer.allocate(magic.length);
                if (channel.read(buffer, offset + 32L * 2048L) == magic.length
                        && java.util.Arrays.equals(buffer.array(), magic)) {
                    return true;
                }
            }
        } catch (IOException | RuntimeException e) {
            return false;
        }
        return false;
    }

    private long sizeOf(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (index >= 0 && !cursor.isNull(index)) {
                    return cursor.getLong(index);
                }
            }
        }
        return -1;
    }

    private void copyImage(Uri uri) {
        if (!looksLikeXbox360Disc(uri)) {
            status.setText(tr("This file is not an Xbox 360 disc image.",
                              "Ce fichier n'est pas une image de disque Xbox 360."));
            return;
        }
        final long size = sizeOf(uri);
        File dir = filesDir();
        long free = new StatFs(dir.getAbsolutePath()).getAvailableBytes();
        if (size > 0 && free < size + (64L << 20)) {
            status.setText(String.format(Locale.US,
                    tr("Not enough space: %.1f GB needed, %.1f GB free.",
                       "Pas assez de place : %.1f Go necessaires, %.1f Go libres."),
                    size / 1e9, free / 1e9));
            return;
        }
        copying = true;
        progress.setVisibility(View.VISIBLE);
        progress.setProgress(0);
        chooseCopy.setEnabled(false);
        choosePlace.setEnabled(false);
        play.setVisibility(View.GONE);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ut3:copy");
        wakeLock.acquire(6 * 60 * 60 * 1000L);

        new Thread(() -> {
            File part = new File(dir, "game.iso.part");
            File target = new File(dir, "game.iso");
            String error = null;
            try (InputStream in = getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(part)) {
                byte[] buffer = new byte[4 << 20];
                long done = 0;
                long lastReport = 0;
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                    done += n;
                    long now = System.nanoTime();
                    if (now - lastReport > 250_000_000L) {
                        lastReport = now;
                        report(done, size);
                    }
                }
                out.flush();
                if (!part.renameTo(target)) {
                    error = "rename failed";
                }
            } catch (IOException | RuntimeException e) {
                error = String.valueOf(e.getMessage());
            }
            final String failure = error;
            if (failure != null) {
                part.delete();
            } else {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(PREF_IN_PLACE_URI).apply();
            }
            ui.post(() -> {
                copying = false;
                if (wakeLock != null && wakeLock.isHeld()) {
                    wakeLock.release();
                }
                if (failure != null) {
                    status.setText(tr("Copy failed: ", "Echec de la copie : ") + failure);
                }
                refresh();
                if (failure != null) {
                    status.setText(tr("Copy failed: ", "Echec de la copie : ") + failure);
                }
            });
        }, "ut3-copy").start();
    }

    private void report(long done, long size) {
        ui.post(() -> {
            if (size > 0) {
                progress.setProgress((int) (done * 1000 / size));
                status.setText(String.format(Locale.US, tr("Copying the disc: %.1f / %.1f GB",
                        "Copie du disque : %.1f / %.1f Go"), done / 1e9, size / 1e9));
            } else {
                status.setText(String.format(Locale.US, tr("Copying the disc: %.1f GB",
                        "Copie du disque : %.1f Go"), done / 1e9));
            }
        });
    }

    private void startGame() {
        Intent intent = new Intent(this, Ut3Activity.class);
        File dir = filesDir();
        File image = new File(dir, "game.iso");
        if (!image.isFile()) {
            image = new File(dir, "game.xiso");
        }
        if (!image.isFile() && !new File(dir, "game/default.xex").isFile()
                && !new File(dir, "game/game.iso").isFile()) {
            // Played from where it is.
            Uri uri = inPlaceUri();
            if (uri == null) {
                refresh();
                return;
            }
            try {
                if (sOpenGame != null) {
                    sOpenGame.close();
                }
                sOpenGame = getContentResolver().openFileDescriptor(uri, "r");
                intent.putExtra(EXTRA_GAME_ROOT, "/proc/self/fd/" + sOpenGame.getFd());
            } catch (IOException | RuntimeException e) {
                status.setText(tr("The disc image can no longer be opened: ",
                                  "L'image disque ne peut plus etre ouverte : ") + e.getMessage());
                return;
            }
        }
        startActivity(intent);
    }
}
