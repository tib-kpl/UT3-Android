package com.devz.ut3;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.RelativeLayout;
import android.widget.TextView;

import org.libsdl.app.SDLActivity;

/**
 * The game. SDLActivity loads the libraries named by getLibraries(), then runs
 * SDL_main of the last one (libmain.so, the recompiled game and its app class).
 *
 * On top of the game sits the Android menu (Ut3SettingsPanel): Select + Start
 * with a controller, or a gear icon on the touch screen while no controller is
 * connected.
 */
public class Ut3Activity extends SDLActivity implements Ut3SettingsPanel.Host {
    private static final int REQUEST_DRIVER = 41;
    // The launcher starts the game straight away only if the previous start got
    // going: this flag is cleared once the game has run for a while.
    private static final long BOOT_OK_DELAY_MS = 15_000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private GameMenuShortcut shortcut;
    private Ut3SettingsPanel panel;
    private TextView gear;
    private FpsOverlay fpsOverlay;
    private WifiManager.MulticastLock multicastLock;

    /** Rate the game's frames are being presented at, measured by the GPU plugin (librexgpu-xenos). */
    static native float nativeGetFps();

    /** On-screen gamepad mode (0 auto, 1 always, 2 never), applied to the running game at once. */
    static native void nativeSetTouchMode(int mode);

    @Override
    protected String[] getLibraries() {
        // The runtime holds SDL (and its JNI entry points) statically, so it is
        // loaded first and by name: JNI_OnLoad is only called for libraries
        // System.loadLibrary was asked for. The GPU plugin is loaded by the
        // runtime itself with dlopen; naming it here keeps it resolvable from
        // the app's library directory.
        return new String[] {"rexruntime", "rexgpu-xenos", "main"};
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Game location chosen by the launcher; the native side reads it.
        String root = getIntent().getStringExtra(Ut3LauncherActivity.EXTRA_GAME_ROOT);
        if (root != null) {
            try {
                Os.setenv("UT3_GAME_ROOT", root, true);
            } catch (Exception ignored) {
            }
        }
        // Custom Vulkan driver imported in the menu: the native side opens
        // it with libadrenotools before the renderer starts.
        String driver = DriverManager.activeLibrary(this);
        if (driver != null) {
            try {
                Os.setenv("UT3_VK_DRIVER_DIR", DriverManager.dir(this).getAbsolutePath() + "/", true);
                Os.setenv("UT3_VK_DRIVER_NAME", driver, true);
                Os.setenv("UT3_VK_HOOK_DIR", getApplicationInfo().nativeLibraryDir + "/", true);
                java.io.File tmp = new java.io.File(getCacheDir(), "vk_tmp");
                tmp.mkdirs();
                Os.setenv("UT3_VK_TMP_DIR", tmp.getAbsolutePath() + "/", true);
            } catch (Exception ignored) {
            }
        }
        // Driver tuning for testing: files/env.txt holds KEY=VALUE lines (for example
        // TU_DEBUG=sysmem for a Turnip driver), set before the renderer starts.
        try {
            java.io.File envFile = new java.io.File(getExternalFilesDir(null), "env.txt");
            if (envFile.isFile()) {
                for (String line : new String(java.nio.file.Files.readAllBytes(envFile.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
                    int eq = line.indexOf('=');
                    if (eq > 0 && !line.startsWith("#")) {
                        Os.setenv(line.substring(0, eq).trim(), line.substring(eq + 1).trim(), true);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        // Quality preset: files/quality.txt (KEY=VALUE lines of the game's [SystemSettings]) is
        // applied by the native file system when the game reads its Coalesced.ini.
        try {
            java.io.File quality = new java.io.File(getExternalFilesDir(null), "quality.txt");
            if (quality.isFile() && quality.length() > 0) {
                Os.setenv("UT3_QUALITY_FILE", quality.getAbsolutePath(), true);
            }
        } catch (Exception ignored) {
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        super.onCreate(savedInstanceState);

        shortcut = new GameMenuShortcut(this::openMenu, this::superDispatch);
        addGear();
        addFpsOverlay();
        // System link finds games by UDP broadcast: some Wi-Fi chips drop those unless asked.
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("ut3-system-link");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (RuntimeException ignored) {
        }
        handler.postDelayed(this::bootSucceeded, BOOT_OK_DELAY_MS);
    }

    private void bootSucceeded() {
        getSharedPreferences(GameFiles.PREFS, MODE_PRIVATE).edit().remove(Ut3LauncherActivity.PREF_BOOT_PENDING).apply();
    }

    private boolean superDispatch(KeyEvent event) {
        return super.dispatchKeyEvent(event);
    }

    // ---- Menu -----------------------------------------------------------------------------

    /** The touch screen's way into the menu: a gear in the top right corner, no controller connected. */
    private void addGear() {
        if (mLayout == null) {
            return;
        }
        gear = new TextView(this);
        gear.setText("⚙");
        gear.setTextSize(22);
        gear.setTextColor(Color.WHITE);
        gear.setGravity(Gravity.CENTER);
        gear.setAlpha(0.6f);
        GradientDrawable disc = new GradientDrawable();
        disc.setShape(GradientDrawable.OVAL);
        disc.setColor(0x66000000);
        gear.setBackground(disc);
        gear.setContentDescription("Settings");
        int size = Math.round(44 * getResources().getDisplayMetrics().density);
        RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(size, size);
        lp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
        lp.addRule(RelativeLayout.ALIGN_PARENT_RIGHT);
        lp.setMargins(0, size / 4, size / 4, 0);
        gear.setOnClickListener(v -> openMenu());
        mLayout.addView(gear, lp);
        gear.post(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                gear.setVisibility(touchOnly() ? View.VISIBLE : View.GONE);
                gear.postDelayed(this, 750);
            }
        });
    }

    /** The frame-rate readout; the menu turns it on and off, and it is dragged to where it suits. */
    private void addFpsOverlay() {
        if (mLayout == null) {
            return;
        }
        fpsOverlay = new FpsOverlay(this);
        mLayout.addView(fpsOverlay, new RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.WRAP_CONTENT, RelativeLayout.LayoutParams.WRAP_CONTENT));
    }

    @Override
    protected void onDestroy() {
        if (multicastLock != null && multicastLock.isHeld()) {
            multicastLock.release();
        }
        super.onDestroy();
    }

    @Override
    public void fpsOverlayChanged() {
        if (fpsOverlay != null) {
            fpsOverlay.reload();
        }
    }

    private static boolean isController(InputDevice device) {
        int sources = device.getSources();
        return (sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    /** No controller and no keyboard: the player is using the touch screen. */
    private boolean touchOnly() {
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice device = InputDevice.getDevice(id);
            if (device == null || device.isVirtual()) {
                continue;
            }
            if (isController(device)) {
                return false;
            }
            if ((device.getSources() & InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
                    && device.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
                return false;
            }
        }
        return true;
    }

    private void openMenu() {
        if (isFinishing() || (panel != null)) {
            return;
        }
        // The player got into the game: this start worked.
        bootSucceeded();
        shortcut.reset();
        panel = Ut3SettingsPanel.open(this, this, () -> panel = null);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // Select + Start, in either order, opens the menu; a lone press goes to the game.
        if (panel == null && shortcut != null && shortcut.key(event)) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus && shortcut != null) {
            shortcut.reset();
        }
    }

    // ---- Ut3SettingsPanel.Host ------------------------------------------------------------

    @Override
    public void pickDriver() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQUEST_DRIVER);
    }

    @Override
    public void restart(boolean manage) {
        RestartActivity.restart(this, manage);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_DRIVER && resultCode == RESULT_OK && data != null && data.getData() != null
                && panel != null) {
            panel.driverImported(DriverManager.importZip(this, data.getData()));
        }
    }
}
