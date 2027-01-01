package dev.holodori.trackpad;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Explicit setup/pairing front end and latency-sensitive play surface. */
public final class MainActivity extends Activity implements
        TouchTransport.Listener,
        SetupView.Listener {
    private static final long RECONNECT_MIN_MILLIS = 4;
    private static final long RECONNECT_MAX_MILLIS = 64;
    private static final int EXPORT_DIAGNOSTICS_REQUEST = 502;

    private TouchTransport transport;
    private TrackpadView trackpadView;
    private SetupView setupView;
    private final Handler reconnectHandler = new Handler(Looper.getMainLooper());
    private long reconnectDelayMillis = RECONNECT_MIN_MILLIS;
    private boolean reconnectScheduled;
    private boolean playing;
    private boolean destroyed;

    private final Runnable reconnectRunnable = () -> {
        reconnectScheduled = false;
        if (destroyed || !playing || transport == null || transport.isRunning()) return;
        transport.open();
        if (!transport.isRunning()) scheduleReconnect();
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        ThreadPriority.raiseHotPath();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUi();
        showSetup();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (playing && trackpadView != null && trackpadView.dispatchLockedTouch(event)) {
            return true;
        }
        return super.dispatchTouchEvent(event);
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUi();
        if (playing) {
            ThreadPriority.raiseHotPath();
            if (transport != null && !transport.isRunning()) {
                transport.open();
            }
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && playing) {
            // Re-assert after Android's top-app boost resets the UI thread to -10.
            ThreadPriority.raiseHotPath();
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        stopCurrent();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (playing || transport instanceof SecureTransport) {
            stopCurrent();
            showSetup();
            return;
        }
        if (setupView != null && setupView.getVisibility() == View.VISIBLE
                && setupView.handleBack()) {
            return;
        }
        super.onBackPressed();
    }

    private void showSetup() {
        playing = false;
        trackpadView = null;
        preferFastestDisplayMode(false);
        SetupView view = new SetupView(this, this);
        view.setVisibility(View.INVISIBLE);
        setupView = view;
        setContentView(view);
        Thread loader = new Thread(() -> {
            boolean paired = false;
            String errorMessage = null;
            try {
                paired = new CredentialStore(this).isPaired();
            } catch (CredentialStore.CredentialException error) {
                errorMessage = error.getMessage();
            }
            boolean isPaired = paired;
            String message = errorMessage;
            runOnUiThread(() -> {
                if (destroyed || setupView != view) return;
                view.setPaired(isPaired);
                if (message != null) view.finishPairing(false, message);
                view.setVisibility(View.VISIBLE);
            });
        }, "Load pairing state");
        loader.setDaemon(true);
        loader.start();
    }

    /**
     * Many phones tie the touch scan rate to the display refresh rate, and the
     * locked play view is renderless, so adaptive refresh may idle it low.
     * Pin the highest-refresh mode at the current resolution during play.
     */
    private void preferFastestDisplayMode(boolean play) {
        WindowManager.LayoutParams attributes = getWindow().getAttributes();
        int modeId = 0;
        Display display = getWindowManager().getDefaultDisplay();
        if (play && display != null) {
            Display.Mode current = display.getMode();
            float fastest = 0f;
            for (Display.Mode mode : display.getSupportedModes()) {
                if (mode.getPhysicalWidth() == current.getPhysicalWidth()
                        && mode.getPhysicalHeight() == current.getPhysicalHeight()
                        && mode.getRefreshRate() > fastest) {
                    fastest = mode.getRefreshRate();
                    modeId = mode.getModeId();
                }
            }
        }
        if (attributes.preferredDisplayModeId == modeId) return;
        attributes.preferredDisplayModeId = modeId;
        getWindow().setAttributes(attributes);
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        );
    }

    @Override
    public void onPairRequested(SetupView.Selection selection) {
        stopCurrent();
        setupView.startPairing();
        SecureTransport secure = new SecureTransport(this, this, selection.transport);
        transport = secure;
        secure.startPairing(pairingListenerFor(secure));
    }

    @Override
    public void onPairCancelled() {
        if (transport instanceof SecureTransport) {
            ((SecureTransport) transport).cancelPairing();
        }
        transport = null;
        setupView.finishPairing(false, "Pairing cancelled");
    }

    @Override
    public void onStartRequested(SetupView.Selection selection) {
        stopCurrent();
        transport = selection.legacyV4
                ? new UdpTransport(this, this)
                : new SecureTransport(this, this, selection.transport);
        trackpadView = new TrackpadView(
                this,
                transport,
                selection.thumbMode,
                selection.thumbGap
        );
        setupView = null;
        playing = true;
        ThreadPriority.raiseHotPath();
        reconnectDelayMillis = RECONNECT_MIN_MILLIS;
        setContentView(trackpadView);
        preferFastestDisplayMode(true);
        if (!transport.open()) scheduleReconnect();
    }

    @Override
    public void onForgetRequested() {
        try {
            new CredentialStore(this).forgetDevice();
            setupView.setPaired(false);
            setupView.showToast("Forgotten. Forget this phone on your PC too.");
        } catch (CredentialStore.CredentialException error) {
            setupView.showToast(error.getMessage());
        }
    }

    @Override
    public void onPatternEntered(int[] lanes) {
        if (!(transport instanceof SecureTransport)
                || !((SecureTransport) transport).submitPairingPattern(lanes)) {
            setupView.finishPairing(false, "Pairing attempt is no longer active");
        }
    }

    @Override
    public void onConnectionChanged(boolean connected, String message) {
        runOnUiThread(() -> {
            if (!playing || trackpadView == null || transport == null) return;
            boolean transportRunning = transport.isRunning();
            boolean liveConnection = connected && transportRunning;
            trackpadView.setConnectionStatus(liveConnection, playStatus(liveConnection, message));
            if (liveConnection) {
                cancelReconnect();
                reconnectDelayMillis = RECONNECT_MIN_MILLIS;
            } else if (!transport.shouldReconnect()) {
                cancelReconnect();
            } else if (!destroyed && !transportRunning
                    && (message == null || !message.startsWith("Searching for"))) {
                scheduleReconnect();
            }
        });
    }

    /** Short status line for the pad; transport diagnostics stay in the log. */
    private static String playStatus(boolean connected, String message) {
        if (connected) return "Connected";
        if (message == null) return "Looking for your PC…";
        if (message.startsWith("Searching for")) return "Looking for your PC…";
        if (message.contains("lost") || message.contains("interrupted")) return "Reconnecting…";
        if (message.startsWith("Pair this phone")) return "Pair this phone first.";
        return message;
    }

    @Override
    public void onHostLaneCountChanged(int laneCount) {
        runOnUiThread(() -> {
            if (trackpadView != null) trackpadView.setLaneCount(laneCount);
        });
    }

    private SecureTransport.PairingListener pairingListenerFor(SecureTransport owner) {
        return new SecureTransport.PairingListener() {
            private void update(Runnable action) {
                runOnUiThread(() -> {
                    if (transport == owner && setupView != null) action.run();
                });
            }

            @Override
            public void onPairingStatus(String message) {
                update(() -> setupView.setPairingStatus(message));
            }

            @Override
            public void onPatternReady() {
                update(() -> setupView.showPatternInput());
            }

            @Override
            public void onPatternMatched() {
                update(() -> setupView.showPatternMatched());
            }

            @Override
            public void onQuality(String message) {
                update(() -> setupView.setQuality(message));
            }

            @Override
            public void onPairingComplete() {
                update(() -> {
                    transport = null;
                    setupView.finishPairing(true, null);
                });
            }

            @Override
            public void onPairingFailed(String message) {
                update(() -> {
                    transport = null;
                    setupView.finishPairing(false, message);
                });
            }
        };
    }

    private void scheduleReconnect() {
        if (destroyed || !playing || reconnectScheduled
                || transport == null || transport.isRunning()) {
            return;
        }
        reconnectScheduled = true;
        reconnectHandler.postDelayed(reconnectRunnable, reconnectDelayMillis);
        reconnectDelayMillis = Math.min(
                RECONNECT_MAX_MILLIS,
                reconnectDelayMillis * 2
        );
    }

    private void cancelReconnect() {
        reconnectHandler.removeCallbacks(reconnectRunnable);
        reconnectScheduled = false;
    }

    private void stopCurrent() {
        cancelReconnect();
        if (transport != null) transport.close();
        transport = null;
    }

    @Override
    public void onExportDiagnostics() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, "doritrack-android-diagnostics.zip");
        startActivityForResult(intent, EXPORT_DIAGNOSTICS_REQUEST);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != EXPORT_DIAGNOSTICS_REQUEST || resultCode != RESULT_OK
                || data == null || data.getData() == null) return;
        Uri destination = data.getData();
        new Thread(() -> {
            boolean exported;
            try {
                exportDiagnostics(destination);
                exported = true;
            } catch (IOException | RuntimeException error) {
                exported = false;
            }
            String message = exported ? "Reports exported" : "Could not export reports";
            int length = exported ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG;
            runOnUiThread(() -> Toast.makeText(this, message, length).show());
        }, "Export diagnostic reports").start();
    }

    private void exportDiagnostics(Uri destination) throws IOException {
        OutputStream output = getContentResolver().openOutputStream(destination);
        if (output == null) throw new IOException("Export destination is unavailable");
        File[] reports = DiagnosticWorker.directory(this)
                .listFiles((dir, name) -> DiagnosticWorker.isReport(name));
        byte[] buffer = new byte[8192];
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            if (reports == null) return;
            for (File report : reports) {
                if (!report.isFile()) continue;
                zip.putNextEntry(new ZipEntry(report.getName()));
                try (InputStream input = new FileInputStream(report)) {
                    int n;
                    while ((n = input.read(buffer)) >= 0) zip.write(buffer, 0, n);
                }
                zip.closeEntry();
            }
        }
    }
}
