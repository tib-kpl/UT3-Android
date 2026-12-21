package com.devz.ut3;

import android.os.Bundle;
import android.system.Os;
import android.view.WindowManager;

import org.libsdl.app.SDLActivity;

/**
 * The game. SDLActivity loads the libraries named by getLibraries(), then runs
 * SDL_main of the last one (libmain.so, the recompiled game and its app class).
 */
public class Ut3Activity extends SDLActivity {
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
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        super.onCreate(savedInstanceState);
    }
}
