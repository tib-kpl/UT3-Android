package com.devz.ut3;

import android.app.Activity;
import android.content.ContextWrapper;

import java.io.File;
import java.util.Locale;

/**
 * The Android menu of the game: Select + Start with a controller, or the gear
 * icon on a touch screen without a controller. Display and touch controls
 * (written to ut3.toml, applied at the next start), the Vulkan driver import,
 * and the game files (the install choices of the first launch).
 */
final class Ut3SettingsPanel extends ContextWrapper {
    /** What the menu asks the activity to do. */
    interface Host {
        /** Opens the file picker for a driver zip; the result comes back to {@link #driverImported}. */
        void pickDriver();

        /** Restarts the app in a new process; manage opens the launcher's install screen. */
        void restart(boolean manage);
    }

    private static final String[] TOUCH = {"auto", "on", "off"};

    private final boolean french;
    private final Host host;
    private final GameSettingsMenu menu;
    private int fps;
    private int touch;
    private String driverMessage;
    private boolean needsRestart;

    static Ut3SettingsPanel open(Activity activity, Host host, Runnable closed) {
        return new Ut3SettingsPanel(activity, host, closed);
    }

    private String text(String fr, String en) {
        return french ? fr : en;
    }

    private Ut3SettingsPanel(Activity activity, Host host, Runnable closed) {
        super(activity);
        this.host = host;
        french = Locale.getDefault().getLanguage().equals("fr");
        fps = "30".equals(Ut3Config.get(this, "framerate_limit", "60")) ? 1 : 0;
        String mode = Ut3Config.get(this, "touch_controls", "auto");
        touch = Math.max(0, java.util.Arrays.asList(TOUCH).indexOf(mode));
        menu = new GameSettingsMenu(activity, true, 0, french);
        menu.setOnDismissListener(dialog -> {
            if (!activity.isFinishing()) {
                closed.run();
            }
        });
        menu.page(text("Affichage", "Display"), this::display);
        menu.page(text("Commandes", "Controls"), this::controls);
        menu.page(text("Pilote Vulkan", "Vulkan driver"), this::driver);
        menu.page(text("Fichiers du jeu", "Game data"), this::data);
        menu.show("UNREAL TOURNAMENT 3", text("REGLAGES ANDROID  /  UT3", "ANDROID SETTINGS  /  UT3"), -1);
    }

    /** Called by the activity when the file picker returned: null is success. */
    void driverImported(String error) {
        driverMessage = error == null ? null : error;
        needsRestart = error == null;
        menu.refresh();
    }

    private void display() {
        menu.section(text("Fluidite", "Smoothness"));
        menu.choice(text("Cadence", "Frame rate"),
                new String[]{text("60 images/s", "60 FPS"), text("30 images/s (comme la console)", "30 FPS (like the console)")},
                fps, 0, index -> {
                    fps = index;
                    Ut3Config.set(this, "guest_vblank_rate", index == 1 ? "60" : "120");
                    Ut3Config.set(this, "framerate_limit", index == 1 ? "30" : "60");
                    needsRestart = true;
                });
        menu.note(text("Un 30 images/s stable est souvent plus agreable qu'un 60 qui n'est pas tenu. Prend effet apres relance du jeu.",
                "A steady 30 FPS often feels better than a 60 that is not held. Applies after the game restarts."));
        restartButton();
    }

    private void controls() {
        menu.section(text("Manette tactile", "On-screen gamepad"));
        menu.choice(text("Affichage", "Display"),
                new String[]{text("Auto (sans manette)", "Auto (no controller)"), text("Toujours", "Always"), text("Jamais", "Never")},
                touch, 0, index -> {
                    touch = index;
                    Ut3Config.set(this, "touch_controls", "\"" + TOUCH[index] + "\"");
                    needsRestart = true;
                });
        menu.note(text("Select + Start ouvre ce menu a la manette ; le rouage n'apparait qu'en mode tactile sans manette. Prend effet apres relance.",
                "Select + Start opens this menu with a controller; the gear icon only shows in touch mode without a controller. Applies after a restart."));
        restartButton();
    }

    private void driver() {
        menu.section(text("Pilote graphique", "Graphics driver"));
        String name = DriverManager.activeName(this);
        menu.path(name != null ? name : text("Pilote Vulkan du telephone", "The phone's own Vulkan driver"));
        menu.button(text("Importer un pilote (.zip)...", "Import a driver (.zip)..."), host::pickDriver);
        if (name != null) {
            menu.button(text("Revenir au pilote du telephone", "Back to the phone's own driver"), () -> {
                DriverManager.useSystemDriver(this);
                needsRestart = true;
                menu.refresh();
            });
        }
        if (driverMessage != null) {
            menu.note(text("Echec de l'import : ", "Import failed: ") + driverMessage);
        }
        menu.note(text("Choisissez le zip d'un pilote Turnip (Adreno) : il contient meta.json et la bibliotheque du pilote. Si le jeu ne demarre plus avec lui, revenez au pilote du telephone depuis l'ecran de gestion des fichiers. Prend effet apres relance.",
                "Pick the zip of a Turnip (Adreno) driver: it holds meta.json and the driver library. If the game no longer starts with it, go back to the phone's driver from the game data screen. Applies after a restart."));
        restartButton();
    }

    private void data() {
        menu.section(text("Emplacement du jeu", "Game location"));
        GameFiles.Location location = GameFiles.find(this);
        File shown = location != null && location.kind != GameFiles.Kind.IN_PLACE ? new File(location.root) : null;
        menu.path(shown != null ? shown.getAbsolutePath()
                : location != null ? text("Image lue sur place", "Disc image played from where it is")
                : text("Aucun jeu", "No game"));
        menu.button(text("Gerer les fichiers du jeu...", "Manage the game files..."), () ->
                menu.confirm(text("Quitter la partie et ouvrir l'installation du jeu (copie de l'ISO ou extraction, memoire interne ou carte SD) ? Les fichiers actuels sont conserves tant que vous n'en installez pas d'autres.",
                        "Leave the match and open the game install screen (copy the ISO or extract it, internal storage or SD card)? Current files are kept until you install others."),
                        text("Continuer", "Continue"), () -> {
                            menu.dismiss();
                            host.restart(true);
                        }));
    }

    private void restartButton() {
        menu.button(text("Appliquer et relancer le jeu...", "Apply and restart the game..."), () ->
                menu.confirm(text("Quitter la partie et relancer le jeu avec ces reglages ?", "Leave the match and restart the game with these settings?"),
                        text("Continuer", "Continue"), () -> {
                            menu.dismiss();
                            host.restart(false);
                        }));
    }
}
