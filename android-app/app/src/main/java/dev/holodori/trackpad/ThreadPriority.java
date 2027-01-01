package dev.holodori.trackpad;

import android.os.Process;

/** Best-effort thread scheduling priorities for latency-sensitive touch paths. */
final class ThreadPriority {
    private ThreadPriority() {
    }

    /** Highest unprivileged real-time-friendly nice level for input and transport loops. */
    static void raiseHotPath() {
        if (trySet(Process.THREAD_PRIORITY_URGENT_AUDIO)) return;
        if (trySet(Process.THREAD_PRIORITY_AUDIO)) return;
        trySet(Process.THREAD_PRIORITY_URGENT_DISPLAY);
    }

    /** Keeps liveness watchdogs ahead of normal background work. */
    static void raiseWatchdog() {
        trySet(Process.THREAD_PRIORITY_URGENT_DISPLAY);
    }

    /** Keeps background diagnostics out of input and writer scheduling. */
    static void lowerDiagnostic() {
        if (trySet(Process.THREAD_PRIORITY_LOWEST)) return;
        trySet(Process.THREAD_PRIORITY_BACKGROUND);
    }

    /** Keeps off-hot-path setup work (such as precomputing the next handshake) below gameplay. */
    static void lowerBackground() {
        trySet(Process.THREAD_PRIORITY_BACKGROUND);
    }

    private static boolean trySet(int priority) {
        try {
            Process.setThreadPriority(priority);
            return true;
        } catch (IllegalArgumentException | SecurityException ignored) {
            return false;
        }
    }
}
