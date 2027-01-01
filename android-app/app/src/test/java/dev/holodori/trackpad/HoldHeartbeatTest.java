package dev.holodori.trackpad;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class HoldHeartbeatTest {
    @Test public void continuousSlideAt120HzAnd90HzDefersTheHeartbeatUntilTheFingerRests() {
        HoldHeartbeat heartbeat = new HoldHeartbeat();
        long now = 0;
        // 120 Hz (8.333 ms) slide
        for (int sequence = 1; sequence <= 240; sequence++) {
            heartbeat.onFirstSend(now, sequence);
            now += 8_333_333L;
            assertEquals(3_666_667L, heartbeat.remainingNanos(now));
        }
        // 90 Hz (11.111 ms) slide
        for (int sequence = 241; sequence <= 360; sequence++) {
            heartbeat.onFirstSend(now, sequence);
            now += 11_111_111L;
            assertEquals(888_889L, heartbeat.remainingNanos(now));
        }
        now += 888_889L;
        assertEquals(1, heartbeat.remainingNanos(now - 1));
        assertEquals(0, heartbeat.remainingNanos(now));
        heartbeat.onFirstSend(now, 361);
        assertEquals(HoldHeartbeat.INTERVAL_NANOS, heartbeat.remainingNanos(now));
        assertEquals(0, heartbeat.remainingNanos(now + HoldHeartbeat.INTERVAL_NANOS + 1));
    }

    @Test public void freshCancelNeverDelaysReconstructionButPackedSnapshotCounts() {
        HoldHeartbeat heartbeat = new HoldHeartbeat();
        heartbeat.onFirstSend(1, 42);
        heartbeat.onFirstSend(2, 0);
        assertEquals(0, heartbeat.remainingNanos(2));
        // CANCEL plus the retained snapshot in one v6 record ends at sequence 1.
        heartbeat.onFirstSend(3, 1);
        assertEquals(HoldHeartbeat.INTERVAL_NANOS, heartbeat.remainingNanos(3));
    }
}
