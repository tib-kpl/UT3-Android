package com.devz.ut3;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.RelativeLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * The frames-per-second readout: small white text on a translucent black plate, over the game. It follows the game's
 * own frame rate ({@link Ut3Activity#nativeGetFps}), is moved by dragging it, and its on/off state and place are
 * the app's preferences, so the next start has it where it was left.
 */
final class FpsOverlay extends TextView {
    static final String PREF_ENABLED = "fpsOverlay", PREF_X = "fpsX", PREF_Y = "fpsY";
    static final float DEFAULT_X = 0.5f, DEFAULT_Y = 0.02f;

    private static final long PERIOD_MS = 250L;

    private final SharedPreferences prefs;
    // Where the plate is, as a fraction of the room it has to move in: 0 at the left or top edge, 1 at the right or
    // bottom one, so the same place suits every screen and orientation.
    private float fx, fy;
    private float downX, downY, startFx, startFy;
    private boolean dragging;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            update();
            if (isShown()) postDelayed(this, PERIOD_MS);
        }
    };

    FpsOverlay(Context context) {
        super(context);
        prefs = context.getSharedPreferences(GameFiles.PREFS, Context.MODE_PRIVATE);
        setTextColor(Color.WHITE);
        setBackgroundColor(0x99000000);
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        setTextSize(12f);
        setGravity(Gravity.CENTER);
        int h = Math.round(7f * context.getResources().getDisplayMetrics().density);
        int v = Math.round(3f * context.getResources().getDisplayMetrics().density);
        setPadding(h, v, h, v);
        setText("-- FPS");
        reload();
    }

    /** Takes the saved on/off state and place. */
    void reload() {
        fx = clamp(prefs.getFloat(PREF_X, DEFAULT_X));
        fy = clamp(prefs.getFloat(PREF_Y, DEFAULT_Y));
        setVisibility(prefs.getBoolean(PREF_ENABLED, false) ? View.VISIBLE : View.GONE);
        place();
        removeCallbacks(tick);
        if (getVisibility() == View.VISIBLE) post(tick);
    }

    static void resetPlace(SharedPreferences prefs) {
        prefs.edit().putFloat(PREF_X, DEFAULT_X).putFloat(PREF_Y, DEFAULT_Y).apply();
    }

    private static float clamp(float v) { return Math.max(0f, Math.min(1f, v)); }

    private void update() {
        float fps;
        try { fps = Ut3Activity.nativeGetFps(); } catch (Throwable t) { fps = 0f; }
        setText(fps > 0f ? String.format(Locale.US, "%.0f FPS", fps) : "-- FPS");
    }

    /** Puts the plate at its saved place inside the parent (the game's RelativeLayout). */
    private void place() {
        View parent = (View) getParent();
        if (parent == null || !(getLayoutParams() instanceof RelativeLayout.LayoutParams)) return;
        RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) getLayoutParams();
        int roomX = Math.max(0, parent.getWidth() - getWidth()), roomY = Math.max(0, parent.getHeight() - getHeight());
        lp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
        lp.addRule(RelativeLayout.ALIGN_PARENT_LEFT);
        lp.leftMargin = Math.round(fx * roomX);
        lp.topMargin = Math.round(fy * roomY);
        setLayoutParams(lp);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (changed && !dragging) post(new Runnable() { @Override public void run() { place(); } });
    }

    private final View.OnLayoutChangeListener parentResized = new View.OnLayoutChangeListener() {
        @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
            if (!dragging && (r - l != or - ol || b - t != ob - ot)) place();
        }
    };

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (getParent() instanceof View) ((View) getParent()).addOnLayoutChangeListener(parentResized);
        if (getVisibility() == View.VISIBLE) post(tick);
    }

    @Override protected void onDetachedFromWindow() {
        if (getParent() instanceof View) ((View) getParent()).removeOnLayoutChangeListener(parentResized);
        super.onDetachedFromWindow();
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        View parent = (View) getParent();
        if (parent == null) return false;
        int roomX = Math.max(1, parent.getWidth() - getWidth()), roomY = Math.max(1, parent.getHeight() - getHeight());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = true;
                downX = e.getRawX();
                downY = e.getRawY();
                startFx = fx;
                startFy = fy;
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                fx = clamp(startFx + (e.getRawX() - downX) / roomX);
                fy = clamp(startFy + (e.getRawY() - downY) / roomY);
                place();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                prefs.edit().putFloat(PREF_X, fx).putFloat(PREF_Y, fy).apply();
                return true;
            default:
                return true;
        }
    }
}
