package dev.holodori.trackpad;

/**
 * Guarded by the transport's queue lock. Every fresh full snapshot sustains a hold.
 * 12 ms stays well below the 32 ms host watchdog (even with a 5 ms heartbeat repair)
 * while preventing phantom heartbeats from firing just before 120 Hz (8.33 ms) or
 * 90 Hz (11.11 ms) slide callbacks.
 */
final class HoldHeartbeat {
    static final long INTERVAL_NANOS = 12_000_000L;
    private long dueNanos;

    // Only first copies advance the deadline. Sequence zero alone is the
    // session-start CANCEL, so a retained hold still needs immediate restoration.
    void onFirstSend(long now, long lastSequence) {
        dueNanos = lastSequence == 0 ? now : now + INTERVAL_NANOS;
    }

    long remainingNanos(long now) {
        return Math.max(0L, dueNanos - now);
    }
}
