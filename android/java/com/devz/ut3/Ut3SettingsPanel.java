package com.devz.ut3;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.text.InputFilter;
import android.view.WindowManager;
import android.widget.EditText;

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

        /** The FPS counter's on/off state or place changed: show it as it now is. */
        void fpsOverlayChanged();

        /** Restarts the app in a new process; manage opens the launcher's install screen. */
        void restart(boolean manage);
    }

    private static final String[] TOUCH = {"auto", "on", "off"};
    // Guest video mode: the game renders at this size and the phone scales it up.
    private static final String[] RESOLUTIONS = {"", "1024x576", "960x540", "854x480"};
    // anisotropic_override: 0 off, 2 = 2x, 3 = 4x (default).
    private static final int[] ANISOTROPIC = {0, 2, 3};

    private final Activity activity;
    private final boolean french;
    private final Host host;
    private final GameSettingsMenu menu;
    private int fps;
    private int resolution;
    private int anisotropic;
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
        this.activity = activity;
        this.host = host;
        french = Locale.getDefault().getLanguage().equals("fr");
        fps = "30".equals(Ut3Config.get(this, "framerate_limit", "60")) ? 1 : 0;
        String saved = Ut3Config.get(this, "resolution", "");
        for (int i = 0; i < RESOLUTIONS.length; i++) {
            if (RESOLUTIONS[i].equals(saved)) {
                resolution = i;
            }
        }
        anisotropic = 2;
        int aniso = 3;
        try {
            aniso = Integer.parseInt(Ut3Config.get(this, "anisotropic_override", "3").trim());
        } catch (NumberFormatException ignored) {
        }
        for (int i = 0; i < ANISOTROPIC.length; i++) {
            if (ANISOTROPIC[i] == aniso) {
                anisotropic = i;
            }
        }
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
        menu.page(text("Profil", "Profile"), this::profile);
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
        menu.section(text("Compteur de FPS", "FPS counter"));
        SharedPreferences prefs = getSharedPreferences(GameFiles.PREFS, MODE_PRIVATE);
        menu.choice(text("Afficher le compteur", "Show the counter"),
                new String[]{text("Non", "Off"), text("Oui", "On")},
                prefs.getBoolean(FpsOverlay.PREF_ENABLED, false) ? 1 : 0, 0, index -> {
                    prefs.edit().putBoolean(FpsOverlay.PREF_ENABLED, index == 1).apply();
                    host.fpsOverlayChanged();
                });
        menu.button(text("Remettre le compteur en haut au centre", "Put the counter back at the top centre"), () -> {
            FpsOverlay.resetPlace(prefs);
            host.fpsOverlayChanged();
        });
        menu.note(text("Fermez ce menu puis faites glisser le compteur avec le doigt pour le deplacer. Effet immediat.",
                "Close this menu, then drag the counter with a finger to move it. Applies at once."));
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
        menu.section(text("Qualite", "Quality"));
        menu.choice(text("Resolution du jeu", "Game resolution"),
                new String[]{"720p", "576p", "540p", "480p"}, resolution, 0, index -> {
                    resolution = index;
                    Ut3Config.set(this, "resolution", "\"" + RESOLUTIONS[index] + "\"");
                    needsRestart = true;
                });
        if (GameQuality.available(this)) {
            final int[] percents = {100, 85, 75, 66, 50};
            int current = GameQuality.screenPercentage(this);
            int selected = 0;
            for (int i = 0; i < percents.length; i++) {
                if (Math.abs(percents[i] - current) < Math.abs(percents[selected] - current)) {
                    selected = i;
                }
            }
            menu.choice(text("Taille du rendu 3D", "3D render size"),
                    new String[]{"100 %", "85 %", "75 %", "66 %", "50 %"}, selected, 0, index -> {
                        if (GameQuality.setScreenPercentage(this, percents[index])) {
                            needsRestart = true;
                        }
                    });
            menu.note(text("Le jeu dessine la scene 3D a cette part de sa taille puis l'agrandit : l'image est plus douce mais bien plus fluide dans les scenes lourdes en pixels. L'interface reste nette. Prend effet apres relance.",
                    "The game draws the 3D scene at this share of its size and scales it up: a softer image, but much smoother in pixel-heavy scenes. The interface stays sharp. Applies after a restart."));
        }
        menu.choice(text("Filtrage anisotrope", "Anisotropic filtering"),
                new String[]{text("Desactive", "Off"), "2x", "4x"}, anisotropic, 2, index -> {
                    anisotropic = index;
                    Ut3Config.set(this, "anisotropic_override", String.valueOf(ANISOTROPIC[index]));
                    needsRestart = true;
                });
        menu.note(text("Si le jeu saccade : baissez la taille du rendu 3D (ci-dessus) et desactivez le filtrage. La resolution du jeu ne change que l'affichage final. Prend effet apres relance.",
                "If the game stutters: lower the 3D render size (above) and turn filtering off. The game resolution only changes the final display. Applies after a restart."));
        restartButton();
    }

    private void controls() {
        menu.section(text("Manette tactile", "On-screen gamepad"));
        menu.choice(text("Affichage", "Display"),
                new String[]{"Auto", text("Toujours", "Always"), text("Jamais", "Never")},
                touch, 0, index -> {
                    touch = index;
                    Ut3Config.set(this, "touch_controls", "\"" + TOUCH[index] + "\"");
                    try {
                        Ut3Activity.nativeSetTouchMode(index);  // Applies at once.
                    } catch (Throwable t) {
                        needsRestart = true;  // The game is not running (launcher).
                    }
                });
        menu.note(text("Auto : la manette tactile se cache quand vous appuyez sur un bouton de manette et revient au toucher. Select + Start ouvre ce menu a la manette ; le rouage n'apparait qu'en mode tactile sans manette.",
                "Auto: the on-screen gamepad hides when you press a controller button and returns when you touch the screen. Select + Start opens this menu with a controller; the gear icon only shows in touch mode without a controller."));
        restartButton();
    }

    private void profile() {
        menu.section(text("Joueur", "Player"));
        String name = Ut3Config.get(this, "user_name", "User");
        menu.button(text("Pseudo : ", "Name: ") + name, this::askName);
        menu.note(text("Le pseudo du joueur dans le jeu (15 caracteres : lettres, chiffres, espace, _ - .). Les sauvegardes sont conservees. Prend effet apres relance.",
                "The player's name in the game (15 characters: letters, digits, space, _ - .). Saves are kept. Applies after a restart."));
        restartButton();
    }

    private void askName() {
        EditText input = new EditText(activity);
        input.setSingleLine(true);
        input.setText(Ut3Config.get(this, "user_name", "User"));
        input.setSelection(input.getText().length());
        input.setFilters(new InputFilter[]{
                new InputFilter.LengthFilter(15),
                (source, start, end, dest, dstart, dend) -> {
                    StringBuilder kept = new StringBuilder();
                    for (int i = start; i < end; i++) {
                        char c = source.charAt(i);
                        if (Character.isLetterOrDigit(c) && c < 128 || c == ' ' || c == '_' || c == '-' || c == '.') {
                            kept.append(c);
                        }
                    }
                    return kept.length() == end - start ? null : kept.toString();
                }});
        AlertDialog dialog = new AlertDialog.Builder(activity, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle(text("Pseudo du joueur", "Player name"))
                .setView(input)
                .setNegativeButton(text("Annuler", "Cancel"), null)
                .setPositiveButton("OK", (d, which) -> {
                    String value = input.getText().toString().trim();
                    Ut3Config.set(this, "user_name", "\"" + (value.isEmpty() ? "User" : value) + "\"");
                    needsRestart = true;
                    menu.refresh();
                }).create();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        dialog.show();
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
