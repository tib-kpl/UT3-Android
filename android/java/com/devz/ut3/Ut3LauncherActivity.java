package com.devz.ut3;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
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
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;

/**
 * Entry point of the app. The game is the owner's own Xbox 360 disc.
 *
 * At each start the launcher checks that the game's files are all there and, if
 * so, starts {@link Ut3Activity} straight away. Otherwise (first launch, files
 * missing, or the player came here from the game's menu) it shows the install
 * screen: the disc image is copied as it is or extracted, onto the phone's
 * storage or the SD card, or played from where it is.
 */
public class Ut3LauncherActivity extends Activity {
    static final String EXTRA_GAME_ROOT = "com.devz.ut3.GAME_ROOT";
    /** Open the install screen even if the game is ready (set by the game's menu). */
    static final String EXTRA_MANAGE = "com.devz.ut3.MANAGE";
    static final String PREF_BOOT_PENDING = "boot_pending";

    private static final int REQUEST_INSTALL = 1;
    private static final int REQUEST_IN_PLACE = 2;
    private static final int REQUEST_DRIVER = 4;
    private static final String PREF_EXTRACT = "install_extract";
    private static final String PREF_SD = "install_sd";

    // Descriptor of a disc image played from where it is. It must stay open for
    // as long as the game runs, so it lives with the process.
    private static ParcelFileDescriptor sOpenGame;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status;
    private ProgressBar progress;
    private Button play;
    private Button choose;
    private Button choosePlace;
    private Button cancel;
    private RadioGroup modeGroup;
    private RadioGroup destinationGroup;
    private RadioButton modeIso;
    private RadioButton modeExtract;
    private RadioButton destInternal;
    private RadioButton destSd;
    private Button importDriver;
    private Button systemDriver;
    private TextView driverStatus;
    private volatile boolean busy;
    private volatile XisoExtractor extractor;
    private volatile boolean cancelRequested;
    private PowerManager.WakeLock wakeLock;
    private String bootMessage;

    private static boolean french() {
        return Locale.getDefault().getLanguage().equals("fr");
    }

    private static String tr(String en, String fr) {
        return french() ? fr : en;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
        boolean manage = getIntent().getBooleanExtra(EXTRA_MANAGE, false);
        boolean failedBoot = getSharedPreferences(GameFiles.PREFS, MODE_PRIVATE)
                .getBoolean(PREF_BOOT_PENDING, false);
        if (failedBoot) {
            getSharedPreferences(GameFiles.PREFS, MODE_PRIVATE).edit().remove(PREF_BOOT_PENDING).apply();
            if (DriverManager.activeName(this) != null) {
                bootMessage = tr("The last start did not get going. If you imported a Vulkan driver, go back to the phone's own.",
                        "Le dernier lancement n'a pas abouti. Si vous avez importe un pilote Vulkan, revenez a celui du telephone.");
            } else {
                // Only an imported driver can keep the game from starting: with the
                // phone's own, a game closed in its first seconds is no reason to
                // bring up the install screen.
                failedBoot = false;
            }
        }
        if (manage || failedBoot) {
            refresh();
        } else {
            checkAndStart();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!busy) {
            refreshDriver();
        }
    }

    // ---- Start-up check ---------------------------------------------------------------------

    /** Verifies the game's files off the main thread, then starts the game or shows the install screen. */
    private void checkAndStart() {
        busy = true;
        status.setText(tr("Checking the game files...", "Verification des fichiers du jeu..."));
        setControlsEnabled(false);
        new Thread(() -> {
            GameFiles.Location location = GameFiles.find(this);
            ui.post(() -> {
                busy = false;
                if (location != null) {
                    startGame(location);
                } else {
                    refresh();
                }
            });
        }, "ut3-check").start();
    }

    private void startGame(GameFiles.Location location) {
        Intent intent = new Intent(this, Ut3Activity.class);
        if (location.kind == GameFiles.Kind.IN_PLACE) {
            try {
                if (sOpenGame != null) {
                    sOpenGame.close();
                }
                sOpenGame = getContentResolver().openFileDescriptor(Uri.parse(location.root), "r");
                intent.putExtra(EXTRA_GAME_ROOT, "/proc/self/fd/" + sOpenGame.getFd());
            } catch (IOException | RuntimeException e) {
                status.setText(tr("The disc image can no longer be opened: ",
                                  "L'image disque ne peut plus etre ouverte : ") + e.getMessage());
                refresh();
                return;
            }
        } else {
            intent.putExtra(EXTRA_GAME_ROOT, location.root);
        }
        getSharedPreferences(GameFiles.PREFS, MODE_PRIVATE).edit().putBoolean(PREF_BOOT_PENDING, true).apply();
        startActivity(intent);
        finish();
    }

    // ---- UI ---------------------------------------------------------------------------------

    private RadioButton radio(String text, int id) {
        RadioButton button = new RadioButton(this);
        button.setText(text);
        button.setId(id);
        button.setTextColor(Color.WHITE);
        return button;
    }

    private TextView heading(String text, int pad) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextColor(Color.rgb(235, 40, 30));
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setTextSize(12);
        view.setPadding(0, pad, 0, pad / 4);
        return view;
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

        cancel = new Button(this);
        cancel.setText(tr("Cancel", "Annuler"));
        cancel.setVisibility(View.GONE);
        cancel.setOnClickListener(v -> {
            cancelRequested = true;
            XisoExtractor running = extractor;
            if (running != null) {
                running.cancel();
            }
        });
        column.addView(cancel);

        play = new Button(this);
        play.setText(tr("Play", "Jouer"));
        play.setOnClickListener(v -> {
            GameFiles.Location location = GameFiles.find(this);
            if (location != null) {
                startGame(location);
            } else {
                refresh();
            }
        });
        column.addView(play);

        column.addView(heading(tr("INSTALL THE GAME", "INSTALLER LE JEU"), pad));

        modeGroup = new RadioGroup(this);
        modeIso = radio(tr("Copy the ISO as it is", "Copier l'ISO telle quelle"), 101);
        modeExtract = radio(tr("Extract the game files (smoother, about 6 GB)",
                               "Extraire les fichiers du jeu (plus fluide, environ 6 Go)"), 102);
        modeGroup.addView(modeIso);
        modeGroup.addView(modeExtract);
        column.addView(modeGroup);

        destinationGroup = new RadioGroup(this);
        destInternal = radio(tr("Phone storage", "Memoire du telephone"), 201);
        destSd = radio(tr("SD card", "Carte SD"), 202);
        destinationGroup.addView(destInternal);
        destinationGroup.addView(destSd);
        column.addView(destinationGroup);

        choose = new Button(this);
        choose.setText(tr("Choose the disc image and install", "Choisir l'image disque et installer"));
        choose.setOnClickListener(v -> pickImage(REQUEST_INSTALL));
        column.addView(choose);

        choosePlace = new Button(this);
        choosePlace.setText(tr("Play the disc image from where it is (experimental)",
                               "Lire l'image disque sur place (experimental)"));
        choosePlace.setOnClickListener(v -> pickImage(REQUEST_IN_PLACE));
        column.addView(choosePlace);

        column.addView(heading(tr("VULKAN DRIVER", "PILOTE VULKAN"), pad));

        driverStatus = new TextView(this);
        driverStatus.setTextColor(Color.LTGRAY);
        driverStatus.setGravity(Gravity.CENTER);
        column.addView(driverStatus);

        importDriver = new Button(this);
        importDriver.setText(tr("Import a Vulkan driver (.zip, Turnip...)",
                                "Importer un pilote Vulkan (.zip, Turnip...)"));
        importDriver.setOnClickListener(v -> pickImage(REQUEST_DRIVER));
        column.addView(importDriver);

        systemDriver = new Button(this);
        systemDriver.setText(tr("Use the phone's own Vulkan driver", "Utiliser le pilote Vulkan du telephone"));
        systemDriver.setOnClickListener(v -> {
            DriverManager.useSystemDriver(this);
            refreshDriver();
        });
        column.addView(systemDriver);

        TextView help = new TextView(this);
        help.setTextColor(Color.GRAY);
        help.setTextSize(12);
        help.setGravity(Gravity.CENTER);
        help.setPadding(0, pad, 0, 0);
        help.setText(tr(
                "You need your own copy of the game: a disc image (ISO/XISO) of Unreal Tournament 3 "
                        + "for Xbox 360. Copying the ISO needs about 7.5 GB, extracting about 6 GB; "
                        + "playing from where the file is needs none.\n\n"
                        + "You can also put game.iso, or the extracted disc in a game folder, in:\n"
                        + GameFiles.internalDir(this).getAbsolutePath(),
                "Il faut votre propre copie du jeu : une image disque (ISO/XISO) d'Unreal Tournament 3 "
                        + "pour Xbox 360. Copier l'ISO demande environ 7,5 Go, l'extraire environ 6 Go ; "
                        + "la lecture sur place n'en demande pas.\n\n"
                        + "Vous pouvez aussi deposer game.iso, ou le disque extrait dans un dossier game, ici :\n"
                        + GameFiles.internalDir(this).getAbsolutePath()));
        column.addView(help);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(16, 16, 18));
        scroll.setFillViewport(true);
        scroll.addView(column);
        setContentView(scroll);

        android.content.SharedPreferences prefs = getSharedPreferences(GameFiles.PREFS, MODE_PRIVATE);
        modeGroup.check(prefs.getBoolean(PREF_EXTRACT, false) ? 102 : 101);
        destinationGroup.check(prefs.getBoolean(PREF_SD, false) && GameFiles.sdDir(this) != null ? 202 : 201);
        modeGroup.setOnCheckedChangeListener((g, id) -> prefs.edit().putBoolean(PREF_EXTRACT, id == 102).apply());
        destinationGroup.setOnCheckedChangeListener((g, id) -> prefs.edit().putBoolean(PREF_SD, id == 202).apply());
    }

    private void setControlsEnabled(boolean enabled) {
        choose.setEnabled(enabled);
        choosePlace.setEnabled(enabled);
        importDriver.setEnabled(enabled);
        systemDriver.setEnabled(enabled);
        play.setEnabled(enabled);
        for (int i = 0; i < modeGroup.getChildCount(); i++) {
            modeGroup.getChildAt(i).setEnabled(enabled);
        }
        for (int i = 0; i < destinationGroup.getChildCount(); i++) {
            destinationGroup.getChildAt(i).setEnabled(enabled);
        }
    }

    private void refreshDriver() {
        String name = DriverManager.activeName(this);
        driverStatus.setText(name != null
                ? tr("Vulkan driver: ", "Pilote Vulkan : ") + name
                : tr("Vulkan driver: the phone's own", "Pilote Vulkan : celui du telephone"));
        systemDriver.setVisibility(name != null ? View.VISIBLE : View.GONE);
    }

    private void refresh() {
        boolean sd = GameFiles.sdDir(this) != null;
        destSd.setVisibility(sd ? View.VISIBLE : View.GONE);
        if (!sd) {
            destinationGroup.check(201);
        }
        refreshDriver();
        if (busy) {
            return;
        }
        setControlsEnabled(true);
        progress.setVisibility(View.GONE);
        cancel.setVisibility(View.GONE);
        GameFiles.Location location = GameFiles.find(this);
        play.setVisibility(location != null ? View.VISIBLE : View.GONE);
        String text = location != null
                ? tr("Game found.", "Jeu trouve.")
                : tr("No game yet. Choose your disc image.", "Pas encore de jeu. Choisissez votre image disque.");
        if (bootMessage != null) {
            text = bootMessage + "\n\n" + text;
        }
        status.setText(text);
    }

    // ---- Picking and installing ------------------------------------------------------------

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
        } else if (requestCode == REQUEST_INSTALL) {
            install(uri);
        } else if (requestCode == REQUEST_DRIVER) {
            String error = DriverManager.importZip(this, uri);
            if (error != null) {
                driverStatus.setText(tr("Driver import failed: ", "Echec de l'import du pilote : ")
                        + ("NO_DRIVER".equals(error)
                        ? tr("no Vulkan driver (.so) in this zip.", "pas de pilote Vulkan (.so) dans ce zip.")
                        : error));
            } else {
                refreshDriver();
            }
        }
    }

    private void notDisc() {
        status.setText(tr("This file is not an Xbox 360 disc image.",
                          "Ce fichier n'est pas une image de disque Xbox 360."));
    }

    private void useInPlace(Uri uri, Intent data) {
        if (!GameFiles.isDisc(this, uri)) {
            notDisc();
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
        // The in-place choice replaces any copy made earlier.
        GameFiles.clearInstalls(GameFiles.internalDir(this));
        GameFiles.clearInstalls(GameFiles.sdDir(this));
        getSharedPreferences(GameFiles.PREFS, MODE_PRIVATE).edit()
                .putString(GameFiles.PREF_IN_PLACE_URI, uri.toString()).apply();
        refresh();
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

    private void install(Uri uri) {
        if (!GameFiles.isDisc(this, uri)) {
            notDisc();
            return;
        }
        boolean extract = modeGroup.getCheckedRadioButtonId() == 102;
        boolean toSd = destinationGroup.getCheckedRadioButtonId() == 202;
        File dir = toSd ? GameFiles.sdDir(this) : GameFiles.internalDir(this);
        if (dir == null) {
            status.setText(tr("No SD card found.", "Aucune carte SD trouvee."));
            return;
        }
        File other = toSd ? GameFiles.internalDir(this) : GameFiles.sdDir(this);
        busy = true;
        cancelRequested = false;
        progress.setVisibility(View.VISIBLE);
        progress.setProgress(0);
        cancel.setVisibility(View.VISIBLE);
        setControlsEnabled(false);
        play.setVisibility(View.GONE);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ut3:install");
        wakeLock.acquire(6 * 60 * 60 * 1000L);

        new Thread(() -> {
            String error = extract ? extractDisc(uri, dir) : copyDisc(uri, dir);
            boolean cancelled = cancelRequested;
            if (error == null && !cancelled) {
                // The new install replaces the others, so the check finds this one.
                GameFiles.clearInstalls(other);
                if (extract) {
                    new File(dir, "game.iso").delete();
                    new File(dir, "game.xiso").delete();
                } else {
                    GameFiles.deleteRecursively(new File(dir, "game"));
                }
                GameFiles.forgetInPlace(this);
            }
            final String failure = error;
            ui.post(() -> {
                busy = false;
                extractor = null;
                if (wakeLock != null && wakeLock.isHeld()) {
                    wakeLock.release();
                }
                refresh();
                if (failure != null) {
                    status.setText(tr("Install failed: ", "Echec de l'installation : ") + failure);
                } else if (cancelled) {
                    status.setText(tr("Install cancelled.", "Installation annulee."));
                } else {
                    // Everything is in place and checks out: start the game.
                    GameFiles.Location location = GameFiles.find(this);
                    if (location != null) {
                        startGame(location);
                    }
                }
            });
        }, "ut3-install").start();
    }

    /** Copies the image as it is. Returns an error message, or null. */
    private String copyDisc(Uri uri, File dir) {
        long size = sizeOf(uri);
        long free = new StatFs(dir.getAbsolutePath()).getAvailableBytes();
        File existing = new File(dir, "game.iso");
        long reusable = existing.isFile() ? existing.length() : 0;
        if (size > 0 && free + reusable < size + (64L << 20)) {
            return String.format(Locale.US, tr("Not enough space: %.1f GB needed, %.1f GB free.",
                    "Pas assez de place : %.1f Go necessaires, %.1f Go libres."), size / 1e9, free / 1e9);
        }
        File part = new File(dir, "game.iso.part");
        File target = new File(dir, "game.iso");
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(part)) {
            byte[] buffer = new byte[4 << 20];
            long done = 0;
            long lastReport = 0;
            int n;
            while ((n = in.read(buffer)) > 0) {
                if (cancelRequested) {
                    part.delete();
                    return null;
                }
                out.write(buffer, 0, n);
                done += n;
                long now = System.nanoTime();
                if (now - lastReport > 250_000_000L) {
                    lastReport = now;
                    report(tr("Copying the disc", "Copie du disque"), done, size);
                }
            }
            out.flush();
        } catch (IOException | RuntimeException e) {
            part.delete();
            return String.valueOf(e.getMessage());
        }
        target.delete();
        if (!part.renameTo(target)) {
            part.delete();
            return "rename failed";
        }
        return null;
    }

    /** Unpacks the disc's files into dir/game. Returns an error message, or null. */
    private String extractDisc(Uri uri, File dir) {
        File part = new File(dir, "game.part");
        GameFiles.deleteRecursively(part);
        part.mkdirs();
        try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
             FileInputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            XisoExtractor reader = new XisoExtractor(in.getChannel());
            extractor = reader;
            List<XisoExtractor.Entry> files = reader.list();
            long total = XisoExtractor.totalSize(files);
            long free = new StatFs(dir.getAbsolutePath()).getAvailableBytes();
            File old = new File(dir, "game");
            if (free < total + (64L << 20)) {
                GameFiles.deleteRecursively(part);
                return String.format(Locale.US, tr("Not enough space: %.1f GB needed, %.1f GB free.",
                        "Pas assez de place : %.1f Go necessaires, %.1f Go libres."), total / 1e9, free / 1e9);
            }
            boolean done = reader.extract(files, part, (written, all) ->
                    report(tr("Extracting the game", "Extraction du jeu"), written, all));
            if (!done) {
                GameFiles.deleteRecursively(part);
                return null;
            }
            GameFiles.writeMarker(part, files.size(), total);
            GameFiles.deleteRecursively(old);
            if (!part.renameTo(old)) {
                GameFiles.deleteRecursively(part);
                return "rename failed";
            }
            return null;
        } catch (IOException | RuntimeException e) {
            GameFiles.deleteRecursively(part);
            return String.valueOf(e.getMessage());
        }
    }

    private void report(String what, long done, long size) {
        ui.post(() -> {
            if (size > 0) {
                progress.setProgress((int) (done * 1000 / size));
                status.setText(String.format(Locale.US, "%s : %.1f / %.1f %s", what, done / 1e9, size / 1e9,
                        french() ? "Go" : "GB"));
            } else {
                status.setText(String.format(Locale.US, "%s : %.1f %s", what, done / 1e9, french() ? "Go" : "GB"));
            }
        });
    }
}
