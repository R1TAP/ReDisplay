package com.redisplay.client;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.res.Configuration;
import android.graphics.Color;
import android.view.Gravity;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;

public class MainActivity extends Activity implements SurfaceHolder.Callback, NetworkServer.StatusListener {
    private static final String TAG = "ReDisplay_Main";

    private DisplaySurfaceView surfaceView;
    private FrameLayout rootLayout;
    private WaitingView waitingPanel;
    private TextView statsOverlay;
    private KeyguardManager keyguard;
    private volatile boolean cachedDeviceLocked;
    private PointerSender gestureSender;
    private boolean remoteGesture, resumed, showingStats;
    private float decodedFps;
    private int bitrateKbps;

    private final BroadcastReceiver lockReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshDeviceLockedCache();
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        public void onDisplayAdded(int id) {}
        public void onDisplayRemoved(int id) {}
        public void onDisplayChanged(int id) { if (id == Display.DEFAULT_DISPLAY) updateTiming(); }
    };

    private void refreshDeviceLockedCache() {
        cachedDeviceLocked = keyguard != null && keyguard.isDeviceLocked();
    }

    private float queryCurrentRefreshRate() {
        Display display = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? getDisplay()
                : getWindowManager().getDefaultDisplay();
        if (display == null) return 0f;
        Display.Mode mode = display.getMode();
        return mode != null ? mode.getRefreshRate() : display.getRefreshRate();
    }

    private void updateTiming() {
        float hz = queryCurrentRefreshRate();
        decoder.setPanelRefreshRate(hz);
        if (displayTiming != null)
            displayTiming.setEnabled(resumed && hasWindowFocus() && streamFps > 0 && Math.abs(hz - streamFps) <= 0.5f);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private PointerSender pointers() {
        return server == null ? null : server.pointers();
    }

    private boolean touchEnabled() {
        PointerSender sender = pointers();
        return sender != null && sender.isEnabled();
    }

    private void cancelInput() {
        if (gestureSender != null) gestureSender.cancel();
        gestureSender = null;
    }

    private GradientDrawable panelBackground(int color, int radius) {
        GradientDrawable panel = new GradientDrawable();
        panel.setColor(color);
        panel.setCornerRadius(dp(radius));
        return panel;
    }

    private TextView statusText(int size, int color) {
        TextView text = new TextView(this);
        text.setTextColor(color);
        text.setTextSize(size);
        return text;
    }

    private void createStatusViews() {
        waitingPanel = new WaitingView(this);
        rootLayout.addView(waitingPanel, new FrameLayout.LayoutParams(-1, -1));

        statsOverlay = statusText(13, 0xfff1f5ff);
        statsOverlay.setGravity(Gravity.CENTER);
        statsOverlay.setPadding(dp(16), dp(9), dp(16), dp(9));
        statsOverlay.setBackground(panelBackground(0xf2222939, 18));
        statsOverlay.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statsOverlay.setVisibility(View.GONE);
        FrameLayout.LayoutParams overlayParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        overlayParams.setMargins(dp(16), dp(16), dp(16), dp(16));
        rootLayout.addView(statsOverlay, overlayParams);
    }

    private VideoDecoder decoder;
    private NetworkServer server;
    private DisplayService displayService;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private GestureDetector gestureDetector;
    private Runnable hideOverlayRunnable;
    private Intent serviceIntent;
    private boolean serviceBound;
    private boolean destroyed;
    private int streamFps;
    private DisplayTiming displayTiming;

    // Lightweight per-VSync phase and real SF latch lead synchronization (zero allocation).
    @android.annotation.TargetApi(Build.VERSION_CODES.TIRAMISU)
    private static final class DisplayTiming implements Choreographer.VsyncCallback {
        private final Choreographer choreographer = Choreographer.getInstance();
        private final VideoDecoder decoder;
        private boolean enabled;

        DisplayTiming(VideoDecoder decoder) {
            this.decoder = decoder;
        }

        void setEnabled(boolean next) {
            if (enabled == next) return;
            enabled = next;
            if (enabled) {
                choreographer.postVsyncCallback(this);
            } else {
                choreographer.removeVsyncCallback(this);
                decoder.setDisplayTimeline(0, 0);
            }
        }

        @Override
        public void onVsync(Choreographer.FrameData frame) {
            if (!enabled) return;
            Choreographer.FrameTimeline timeline = frame.getPreferredFrameTimeline();
            decoder.setDisplayTimeline(timeline.getExpectedPresentationTimeNanos(), timeline.getDeadlineNanos());
            choreographer.postVsyncCallback(this);
        }
    }

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            displayService = ((DisplayService.LocalBinder) binder).getService();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            displayService = null;
        }
    };

    private View blackCover;
    private long saverDelayMs, idleSinceMs;
    private boolean consumeWakeGesture, touching;
    private float previousBrightness;
    private boolean coverRequested;

    private void showCover(boolean show) {
        if (blackCover == null) return;
        boolean visible = blackCover.getVisibility() == View.VISIBLE;
        if (show == coverRequested && (resumed || !visible)) return;
        coverRequested = show;
        blackCover.animate().cancel();
        if (show) {
            cancelInput();
            if (!visible) previousBrightness = getWindow().getAttributes().screenBrightness;
            blackCover.setVisibility(View.VISIBLE);
        } else {
            setWindowBrightness(previousBrightness);
            if (!resumed || destroyed) {
                blackCover.setAlpha(0f);
                blackCover.setVisibility(View.GONE);
                return;
            }
        }
        // Delay panel dimming until opaque. A wake mid-fade reverses from the current alpha.
        float target = show ? 1f : 0f;
        long duration = Math.round(400 * Math.abs(target - blackCover.getAlpha()));
        blackCover.animate().alpha(target).setDuration(duration)
                .setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator())
                .withEndAction(() -> {
                    if (destroyed || coverRequested != show) return;
                    if (show) setWindowBrightness(0.01f);
                    else blackCover.setVisibility(View.GONE);
                }).start();
        Log.i(TAG, show ? "Screen saver entered" : "Screen saver exited");
    }

    private void setWindowBrightness(float value) {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        if (lp.screenBrightness == value) return;
        lp.screenBrightness = value;
        getWindow().setAttributes(lp);
    }

    private final Runnable checkSaver = new Runnable() {
        @Override public void run() {
            if (!resumed || destroyed || saverDelayMs == 0 || server == null) return;
            if (touching) return; // ACTION_UP or CANCEL starts a fresh idle interval.
            long last = Math.max(idleSinceMs, server.lastMotionMs());
            long remaining = saverDelayMs - (SystemClock.elapsedRealtime() - last);
            if (remaining > 0) handler.postDelayed(this, remaining);
            else showCover(true); // Once covered, only explicit interaction can wake us.
        }
    };

    private void resetSaver() {
        handler.removeCallbacks(checkSaver);
        showCover(false);
        idleSinceMs = SystemClock.elapsedRealtime();
        if (resumed && !waitingForHost && saverDelayMs > 0) handler.postDelayed(checkSaver, saverDelayMs);
    }

    @Override public void onDisplayActivity(NetworkServer source) {
        handler.post(() -> {
            if (source == server && resumed && !destroyed && saverDelayMs > 0) resetSaver();
        });
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            consumeWakeGesture = blackCover != null && blackCover.getVisibility() == View.VISIBLE;
            touching = true;
            if (saverDelayMs > 0) resetSaver();
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            touching = false;
            if (saverDelayMs > 0) resetSaver();
        }
        if (!consumeWakeGesture) return super.dispatchTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) consumeWakeGesture = false;
        return true;
    }

    private String activeEndpoint;
    private int problem;
    private boolean waitingForHost = true;
    private final Runnable releaseScreen = () -> {
        if (waitingForHost && !destroyed) {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            Log.i(TAG, "Waiting timeout: released keep-screen-on");
        }
    };

    private void watchConnection() {
        waitingForHost = true;
        handler.removeCallbacks(checkSaver);
        showCover(false);
        handler.removeCallbacks(releaseScreen);
        handler.postDelayed(releaseScreen, 600_000L);
    }

    // Only shell/system broadcasts for this attempt can change the waiting text.
    private final BroadcastReceiver failureReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (destroyed || activeEndpoint == null || !activeEndpoint.equals(intent.getStringExtra("endpoint"))) return;
            String code = intent.getStringExtra("code");
            if (code == null || !code.matches("[A-Z_]{1,28}")) return;
            int hint = R.string.host_problem;
            if (code.equals("ENC_VERSION")) hint = R.string.host_driver;
            else if (code.equals("GPU") || code.startsWith("ENC_")) hint = R.string.host_encoder;
            else if (code.startsWith("DISPLAY") || code.startsWith("CAPTURE")) hint = R.string.host_display;
            else if (code.equals("DECODER")) hint = R.string.host_decoder;
            problem = hint;
            if (waitingForHost) waitingPanel.setProblem(problem);
        }
    };

    private void startSessionFromIntent(Intent intent) {
        if (intent == null) return;
        String endpoint = intent.getStringExtra("endpoint");
        String bootstrap = intent.getStringExtra("bootstrap");
        intent.removeExtra("bootstrap");
        if (endpoint == null || bootstrap == null) return;
        if (server != null) {
            server.stop();
            server = null;
        }
        activeEndpoint = endpoint;
        problem = 0;
        watchConnection();
        saverDelayMs = Math.max(0, Math.min(600, intent.getIntExtra("saverSeconds", 0))) * 1000L;
        server = new NetworkServer(decoder, this, (DisplayManager) getSystemService(DISPLAY_SERVICE),
                endpoint, bootstrap, saverDelayMs > 0);
        resetSaver();
        waitingPanel.setStatus(R.string.waiting);
        waitingPanel.setVisibility(View.VISIBLE);
        server.start();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        startSessionFromIntent(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            getWindow().setAttributes(lp);
        }

        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power != null && power.isSustainedPerformanceModeSupported()) {
            try {
                getWindow().setSustainedPerformanceMode(true);
            } catch (RuntimeException ignored) {}
        }

        decoder = new VideoDecoder();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) displayTiming = new DisplayTiming(decoder);

        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundColor(Color.BLACK);

        surfaceView = new DisplaySurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        FrameLayout.LayoutParams svParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                android.view.Gravity.CENTER
        );
        rootLayout.addView(surfaceView, svParams);

        createStatusViews();
        blackCover = new View(this);
        blackCover.setBackgroundColor(Color.BLACK);
        blackCover.setAlpha(0f);
        blackCover.setVisibility(View.GONE);
        rootLayout.addView(blackCover, new FrameLayout.LayoutParams(-1, -1));
        setContentView(rootLayout);
        keyguard = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        refreshDeviceLockedCache();
        IntentFilter lockFilter = new IntentFilter();
        lockFilter.addAction(Intent.ACTION_USER_PRESENT);
        lockFilter.addAction(Intent.ACTION_SCREEN_OFF);
        lockFilter.addAction(Intent.ACTION_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(lockReceiver, lockFilter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(lockReceiver, lockFilter);
        }

        IntentFilter failures = new IntentFilter("com.redisplay.client.FAILURE");
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(failureReceiver, failures, "android.permission.DUMP", null, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(failureReceiver, failures, "android.permission.DUMP", null);
        }
        watchConnection();
        hideOverlayRunnable = () -> {
            statsOverlay.setVisibility(View.GONE);
            showingStats = false;
        };

        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) { return true; }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (!touchEnabled()) toggleStatsOverlay();
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (touchEnabled() || streamFps <= 0) return true;
                DisplaySurfaceView.ScaleMode newMode = surfaceView.toggleScaleMode();
                showTemporaryMessage(getString(R.string.scale_mode, scaleLabel(newMode)), 1800);
                return true;
            }
        });

        surfaceView.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                PointerSender sender = pointers();
                remoteGesture = sender != null && sender.isEnabled();
                if (remoteGesture && resumed && hasWindowFocus()) {
                    if (keyguard.isDeviceLocked()) {
                        showTemporaryMessage(getString(R.string.unlock), 1800);
                    } else {
                        gestureSender = sender;
                    }
                }
            }
            if (!remoteGesture) return gestureDetector.onTouchEvent(event);
            if (gestureSender != null) {
                gestureSender.motion(event, v.getWidth(), v.getHeight());
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) gestureSender = null;
            }
            return true;
        });
        rootLayout.setOnTouchListener((v, event) -> touchEnabled() || gestureDetector.onTouchEvent(event));

        serviceIntent = new Intent(this, DisplayService.class);
        startForegroundService(serviceIntent);
        serviceBound = bindService(serviceIntent, serviceConn, Context.BIND_AUTO_CREATE);
        ((DisplayManager) getSystemService(DISPLAY_SERVICE)).registerDisplayListener(displayListener, handler);
        startSessionFromIntent(getIntent());
    }

    private String scaleLabel(DisplaySurfaceView.ScaleMode mode) {
        switch (mode) {
            case FIT: return getString(R.string.scale_fit);
            case FILL: return getString(R.string.scale_fill);
            default: return getString(R.string.scale_stretch);
        }
    }

    private void applyStreamRefreshRate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || streamFps <= 0) return;
        Display display = getDisplay();
        if (display == null) return;

        Display.Mode current = display.getMode();
        Display.Mode best = current;
        double bestScore = Double.MAX_VALUE;
        for (Display.Mode mode : display.getSupportedModes()) {
            if (mode.getPhysicalWidth() != current.getPhysicalWidth() ||
                    mode.getPhysicalHeight() != current.getPhysicalHeight()) continue;
            float refresh = mode.getRefreshRate();
            double score = Math.abs(refresh - streamFps);
            if (refresh < streamFps - 0.5f) score += 1000;
            if (score < bestScore) {
                best = mode;
                bestScore = score;
            }
        }

        WindowManager.LayoutParams params = getWindow().getAttributes();
        params.preferredDisplayModeId = best.getModeId();
        getWindow().setAttributes(params);
        Surface surface = surfaceView.getHolder().getSurface();
        if (surface.isValid()) {
            try {
                float target = Math.min(streamFps, best.getRefreshRate());
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    surface.setFrameRate(target, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                            Surface.CHANGE_FRAME_RATE_ALWAYS);
                } else {
                    surface.setFrameRate(target, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Display refresh hint unavailable", e);
            }
        }
        Log.i(TAG, "Refresh request: stream " + streamFps + " Hz, panel mode " + best.getRefreshRate() + " Hz");
    }

    private void applyFullscreenImmersive() {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
            );
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyFullscreenImmersive();
            refreshDeviceLockedCache();
        } else cancelInput();
        if (decoder != null) updateTiming();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        resetSaver();
        refreshDeviceLockedCache();
        applyFullscreenImmersive();
        applyStreamRefreshRate();
        updateTiming();
    }

    @Override
    protected void onPause() {
        resumed = false;
        touching = consumeWakeGesture = false;
        resetSaver();
        cancelInput();
        if (displayTiming != null) displayTiming.setEnabled(false);
        super.onPause();
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        cancelInput();
        applyFullscreenImmersive();
        applyStreamRefreshRate();
        updateTiming();
    }

    private void toggleStatsOverlay() {
        if (streamFps == 0) return;
        if (statsOverlay.getVisibility() == View.VISIBLE) {
            handler.removeCallbacks(hideOverlayRunnable);
            hideOverlayRunnable.run();
            return;
        }
        showTemporaryMessage(statsText(), 3500);
        showingStats = true;
    }

    private String statsText() {
        return getString(R.string.stream_stats, decodedFps, bitrateKbps / 1000.0f, scaleLabel(surfaceView.getScaleMode()));
    }

    private void showTemporaryMessage(String msg, long durationMs) {
        showingStats = false;
        handler.removeCallbacks(hideOverlayRunnable);
        statsOverlay.setText(msg);
        statsOverlay.setVisibility(View.VISIBLE);
        handler.postDelayed(hideOverlayRunnable, durationMs);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        Log.i(TAG, "Surface created, attaching to decoder");
        applyStreamRefreshRate();
        decoder.setSurface(holder.getSurface());
        updateTiming();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        Log.i(TAG, "Surface changed: " + width + "x" + height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Log.i(TAG, "Surface destroyed, detaching from decoder");
        cancelInput();
        decoder.setSurface(null);
    }

    @Override
    public boolean isDeviceLockedCached() {
        return cachedDeviceLocked;
    }

    @Override
    public void onConnected(NetworkServer source, boolean inputEnabled) {
        handler.post(() -> {
            if (destroyed || source != server) return;
            waitingForHost = false;
            handler.removeCallbacks(releaseScreen);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            resetSaver();
            waitingPanel.setVisibility(View.GONE);
            if (!inputEnabled) showTemporaryMessage(getString(R.string.connected, streamFps), 1800);
            if (displayService != null) {
                displayService.updateNotificationText(getString(R.string.stream_running));
            }
        });
    }

    @Override
    public void onInputModeChanged(boolean enabled) {
        handler.post(() -> {
            if (destroyed) return;
            handler.removeCallbacks(hideOverlayRunnable);
            hideOverlayRunnable.run();
        });
    }

    @Override
    public void onDisconnected(NetworkServer source, boolean wasConnected) {
        handler.post(() -> {
            if (destroyed || source != server) return;
            handler.removeCallbacks(hideOverlayRunnable);
            streamFps = 0;
            cancelInput();
            if (displayTiming != null) displayTiming.setEnabled(false);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams params = getWindow().getAttributes();
                params.preferredDisplayModeId = 0;
                getWindow().setAttributes(params);
                Surface surface = surfaceView.getHolder().getSurface();
                if (surface.isValid()) {
                    try {
                        surface.setFrameRate(0, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "Could not clear the display refresh hint", e);
                    }
                }
            }
            hideOverlayRunnable.run();
            watchConnection();
            waitingPanel.setStatus(wasConnected ? R.string.disconnected : R.string.connection_failed);
            if (problem != 0) waitingPanel.setProblem(problem);
            waitingPanel.setVisibility(View.VISIBLE);
            if (displayService != null) {
                displayService.updateNotificationText(getString(R.string.waiting_notification));
            }
        });
    }

    @Override
    public void onResolutionChanged(int width, int height, int fps) {
        handler.post(() -> {
            if (destroyed) return;
            streamFps = fps;
            applyStreamRefreshRate();
            updateTiming();
            surfaceView.setVideoSize(width, height);
            if (height > width) {
                setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
            } else {
                setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            }
        });
    }

    @Override
    public void onStatsUpdate(float fps, int bitrateKbps) {
        handler.post(() -> {
            if (destroyed) return;
            decodedFps = fps;
            this.bitrateKbps = bitrateKbps;
            if (showingStats) statsOverlay.setText(statsText());
        });
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (blackCover != null) blackCover.animate().cancel();
        try { unregisterReceiver(failureReceiver); } catch (IllegalArgumentException ignored) {}
        try { unregisterReceiver(lockReceiver); } catch (IllegalArgumentException ignored) {}
        ((DisplayManager) getSystemService(DISPLAY_SERVICE)).unregisterDisplayListener(displayListener);
        if (displayTiming != null) displayTiming.setEnabled(false);
        handler.removeCallbacksAndMessages(null);
        if (server != null) server.stop();
        if (decoder != null) decoder.release();
        if (serviceBound) unbindService(serviceConn);
        if (serviceIntent != null) stopService(serviceIntent);
        super.onDestroy();
    }
}
