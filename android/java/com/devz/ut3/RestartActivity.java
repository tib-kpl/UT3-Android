package com.devz.ut3;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

/**
 * Restarts the app in a fresh process. The game's native code runs inside the
 * app's process and starts only once, so a new Vulkan driver or new game files
 * need a new process. This activity lives in its own process (":restart"): it
 * ends the game's process, then starts the launcher.
 */
public class RestartActivity extends Activity {
    private static final String EXTRA_PID = "pid";

    /** Ends this app's process and opens the launcher (in its manage screen). */
    static void restart(Activity from, boolean manage) {
        Intent intent = new Intent(from, RestartActivity.class);
        intent.putExtra(EXTRA_PID, Process.myPid());
        intent.putExtra(Ut3LauncherActivity.EXTRA_MANAGE, manage);
        from.startActivity(intent);
        from.finish();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final int pid = getIntent().getIntExtra(EXTRA_PID, 0);
        final boolean manage = getIntent().getBooleanExtra(Ut3LauncherActivity.EXTRA_MANAGE, false);
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (pid > 0) {
                Process.killProcess(pid);
            }
            Intent launcher = new Intent(this, Ut3LauncherActivity.class);
            launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            launcher.putExtra(Ut3LauncherActivity.EXTRA_MANAGE, manage);
            startActivity(launcher);
            finish();
            Process.killProcess(Process.myPid());
        }, 400);
    }
}
