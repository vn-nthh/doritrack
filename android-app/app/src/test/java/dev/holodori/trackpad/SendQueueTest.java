package dev.holodori.trackpad;

import static org.junit.Assert.*;
import org.junit.Test;

public final class SendQueueTest {
    @Test
    public void interleavedNewPairCannotHideAnEarlierRepairDeadline() {
        SendQueue queue = new SendQueue(4, 32);
        SendQueue.Frame a = queue.add(41, 30, 0);
        assertSame(a, queue.next(0, 4));
        assertSame(a, queue.next(0, 4));
        SendQueue.Frame b = queue.add(42, 30, 1_000_000);
        assertSame(b, queue.next(1_000_000, 4));
        assertSame(b, queue.next(1_000_000, 4));
        assertSame(a, queue.next(2_000_000, 4));
        SendQueue.Frame c = queue.add(43, 30, 2_900_000);
        assertSame(c, queue.next(2_900_000, 4));
        assertSame(c, queue.next(2_900_000, 4));
        assertSame(b, queue.next(3_000_000, 4));
        assertEquals(1_000_000, queue.nanosUntilSend(3_000_000, 4));
        assertNull(queue.next(3_999_999, 4));
        assertSame(a, queue.next(4_000_000, 4));
        assertEquals(0, a.repairLatenessNanos);
        assertEquals(900_000, queue.nanosUntilSend(4_000_000, 4));
        assertSame(c, queue.next(4_900_000, 4));
        assertSame(b, queue.next(5_000_000, 4));
    }

    @Test
    public void earliestRepairSkipsHeldSlotsAcrossRingAndClockWrap() {
        SendQueue queue = new SendQueue(4, 32);
        for (int i = 0; i < 3; i++) {
            queue.add(i, 30, 0);
            queue.removeFirst();
        }
        long start = Long.MAX_VALUE - 100;
        for (int i = 0; i < 3; i++) {
            long at = start + 200L * i;
            SendQueue.Frame frame = queue.add(3 + i, 30, at);
            assertSame(frame, queue.next(at, 4));
            assertSame(frame, queue.next(at, 4));
        }
        queue.markHeld(4);
        assertEquals(3, queue.nextBatch(start + 2_000_500, 4, 16, 1104).sequence);
        assertEquals(1, queue.batchSize());
        assertEquals(0, queue.nanosUntilSend(start + 2_000_500, 4));
        assertEquals(5, queue.next(start + 2_000_500, 4).sequence);
    }

    @Test
    public void immediatePairAndTwoMillisecondRepairUseTheSameFrame() {
        SendQueue queue = new SendQueue(4, 32);
        SendQueue.Frame frame = queue.add(9, 8, 100);
        frame.writer.putLong(123);
        assertSame(frame, queue.next(100, 4));
        assertSame(frame, queue.next(101, 4));
        assertNull(queue.next(2_000_100L, 4));
        assertEquals(1, queue.nanosUntilSend(2_000_100L, 4));
        assertSame(frame, queue.next(2_000_101L, 4));
        assertEquals(123, frame.writer.getLong(0));
    }

    @Test
    public void oldGapRepairCannotBeStarvedByNewImmediatePairs() {
        SendQueue queue = new SendQueue(128, 16);
        SendQueue.Frame old = queue.add(0, 8, 0);
        queue.next(0, 128);
        queue.next(0, 128);
        for (int sequence = 1; sequence < 128; sequence++) queue.add(sequence, 8, 2_000_000);
        assertSame(old, queue.next(2_000_000, 128));
        assertEquals(1, queue.next(2_000_000, 128).sequence);
        // The next due repair again goes ahead of the next first copy.
        assertSame(old, queue.next(4_000_000, 128));
        assertEquals(2, queue.next(4_000_000, 128).sequence);
        assertEquals(3, queue.next(4_000_000, 128).sequence);
    }

    @Test
    public void windowCapacityAcknowledgementAndRingReusePreserveOrder() {
        SendQueue queue = new SendQueue(4, 16);
        for (int round = 0; round < 1_000; round++) {
            for (int index = 0; index < 4; index++) assertNotNull(queue.add(round * 4L + index, 8, 0));
            assertNull(queue.add(99, 8, 0));
            assertEquals(round * 4L, queue.next(0, 1).sequence);
            assertEquals(round * 4L, queue.next(0, 1).sequence);
            assertNull(queue.next(0, 1));
            for (int index = 0; index < 4; index++) queue.removeFirst();
            assertTrue(queue.isEmpty());
        }
        queue.clear();
        assertEquals(Long.MAX_VALUE, queue.nanosUntilSend(0, 4));
    }

    @Test
    public void queuedFramesShareEachCopyAndEachRepair() {
        SendQueue queue = new SendQueue(8, 64);
        for (int sequence = 0; sequence < 3; sequence++) queue.add(sequence, 40, 0);
        assertEquals(0, queue.nextBatch(0, 8, 16, 1_000).sequence);
        assertEquals(3, queue.batchSize());
        assertEquals(2, queue.batchFrame(2).sequence);
        assertEquals(0, queue.nextBatch(0, 8, 16, 1_000).sequence);
        assertEquals(3, queue.batchSize());
        assertNull(queue.nextBatch(1_999_999, 8, 16, 1_000));
        assertEquals(0, queue.nextBatch(2_000_000, 8, 16, 1_000).sequence);
        assertEquals(3, queue.batchSize());
    }

    @Test
    public void aNewFirstCopyGoesBeforeOlderTwinsThenTwinsShareOneRecord() {
        SendQueue queue = new SendQueue(8, 64);
        queue.add(0, 40, 0);
        queue.add(1, 40, 0);
        queue.nextBatch(0, 8, 16, 1_000);
        queue.add(2, 40, 0);
        assertEquals("fresh input first", 2, queue.nextBatch(0, 8, 16, 1_000).sequence);
        assertEquals(1, queue.batchSize());
        assertEquals(0, queue.nextBatch(0, 8, 16, 1_000).sequence);
        assertEquals("every owed twin in one record", 3, queue.batchSize());
        assertNull(queue.nextBatch(0, 8, 16, 1_000));
    }

    @Test
    public void batchesRespectFrameByteAndWindowLimits() {
        SendQueue queue = new SendQueue(8, 64);
        for (int sequence = 0; sequence < 6; sequence++) queue.add(sequence, 40, 0);
        queue.nextBatch(0, 8, 2, 1_000);
        assertEquals(2, queue.batchSize());
        assertEquals("first copies go first", 2, queue.nextBatch(0, 8, 16, 80).sequence);
        assertEquals(2, queue.batchSize());
        // Twins 0..3 are owed; a window of three stops the twin record at 2.
        assertEquals(0, queue.nextBatch(0, 3, 16, 1_000).sequence);
        assertEquals("the window ends the batch", 3, queue.batchSize());
    }

    @Test
    public void framesTheHostHoldsAreNeverRepaired() {
        SendQueue queue = new SendQueue(8, 64);
        for (int sequence = 0; sequence < 3; sequence++) queue.add(sequence, 40, 0);
        queue.nextBatch(0, 8, 16, 1_000);
        queue.nextBatch(0, 8, 16, 1_000);
        queue.markHeld(1);
        assertEquals(0, queue.nextBatch(2_000_000, 8, 16, 1_000).sequence);
        assertEquals("a held frame ends the repair batch", 1, queue.batchSize());
        assertEquals(2, queue.nextBatch(2_000_000, 8, 16, 1_000).sequence);
        assertEquals(1, queue.batchSize());
        queue.markHeld(0);
        queue.markHeld(2);
        assertNull(queue.nextBatch(10_000_000, 8, 16, 1_000));
        assertEquals(Long.MAX_VALUE, queue.nanosUntilSend(10_000_000, 8));
    }

    @Test
    public void aSingleCopyFrameSendsOnceThenRepairsAtHeartbeatInterval() {
        SendQueue queue = new SendQueue(4, 64);
        SendQueue.Frame heartbeat = queue.add(5, 40, 0);
        heartbeat.singleCopy = true;
        assertSame(heartbeat, queue.next(0, 4));
        assertNull(queue.next(0, 4));
        assertEquals(SendQueue.HEARTBEAT_REPAIR_NANOS, queue.nanosUntilSend(0, 4));
        assertNull(queue.next(SendQueue.HEARTBEAT_REPAIR_NANOS - 1, 4));
        assertSame(heartbeat, queue.next(SendQueue.HEARTBEAT_REPAIR_NANOS, 4));
        assertEquals(0, heartbeat.repairLatenessNanos);
    }

    @Test
    public void twoMillisecondGameplayRepairPreemptsEarlierQueuedFiveMillisecondHeartbeat() {
        SendQueue queue = new SendQueue(4, 64);
        SendQueue.Frame hb = queue.add(10, 40, 0);
        hb.singleCopy = true;
        assertSame(hb, queue.next(0, 4));
        SendQueue.Frame touch = queue.add(11, 40, 1_000_000);
        assertSame(touch, queue.next(1_000_000, 4));
        assertSame(touch, queue.next(1_000_000, 4));
        // Healthy heartbeat keeps its 5 ms timer (avoiding spurious 2 ms retries
        // during 120 Hz slides); gameplay touch repair is due first at 3 ms.
        assertEquals(2_000_000, queue.nanosUntilSend(1_000_000, 4));
        assertNull(queue.next(2_999_999, 4));
        assertSame(touch, queue.next(3_000_000, 4));
        assertEquals(0, touch.repairLatenessNanos);
        // Touch repaired at 3 ms -> next due at 5 ms; hb also due at 5 ms -> tie goes to seq 10.
        assertEquals(2_000_000, queue.nanosUntilSend(3_000_000, 4));
        assertSame(hb, queue.next(5_000_000, 4));
    }

    @Test
    public void selectiveAckTriggersSingleImmediateFastRepairForEarlierHole() {
        SendQueue queue = new SendQueue(4, 64);
        SendQueue.Frame hb = queue.add(10, 40, 0);
        hb.singleCopy = true;
        assertSame(hb, queue.next(0, 4));
        SendQueue.Frame touch = queue.add(11, 40, 300_000);
        assertSame(touch, queue.next(300_000, 4));
        assertSame(touch, queue.next(350_000, 4));
        // Host reports holding seq 11 at 1.4 ms while seq 10 is missing.
        assertTrue(queue.markHeld(11));
        assertEquals(0, queue.nanosUntilSend(1_400_000, 4));
        assertSame(hb, queue.next(1_400_000, 4));
        assertEquals(0, hb.repairLatenessNanos);
        // Duplicate SACK must not trigger a retransmit storm; next repair is 5 ms later.
        assertFalse(queue.markHeld(11));
        assertEquals(SendQueue.HEARTBEAT_REPAIR_NANOS, queue.nanosUntilSend(1_400_000, 4));
        assertNull(queue.next(6_399_999, 4));
        assertSame(hb, queue.next(6_400_000, 4));
    }

    @Test
    public void qualityProbeUsesTheGameplayRepairDeadline() {
        SendQueue queue = new SendQueue(4, 32);
        SendQueue.Frame probe = queue.add(4, 32, 100);
        probe.sendCount = SendQueue.IMMEDIATE_COPIES;
        probe.lastSentNanos = 100;
        assertNull(queue.next(2_000_099, 4));
        assertSame(probe, queue.next(2_000_100, 4));
    }

    @Test
    public void dueRepairBatchExpandsBackwardAndForwardInSequenceOrder() {
        SendQueue queue = new SendQueue(8, 64);
        // Simulate a stall where 230..234 are all due, with 232 having the
        // earliest lastSentNanos (so repairCandidate() picks 232).
        SendQueue.Frame f230 = queue.add(230, 30, 0);
        SendQueue.Frame f231 = queue.add(231, 30, 0);
        SendQueue.Frame f232 = queue.add(232, 30, 0);
        SendQueue.Frame f233 = queue.add(233, 30, 0);
        SendQueue.Frame f234 = queue.add(234, 30, 0);
        f230.sendCount = SendQueue.IMMEDIATE_COPIES;
        f231.sendCount = SendQueue.IMMEDIATE_COPIES;
        f232.sendCount = SendQueue.IMMEDIATE_COPIES;
        f233.sendCount = SendQueue.IMMEDIATE_COPIES;
        f234.sendCount = SendQueue.IMMEDIATE_COPIES;
        // 232 is earliest (100), 230..231 and 233..234 are also already due at now=2_000_500.
        f230.lastSentNanos = 300;
        f231.lastSentNanos = 200;
        f232.lastSentNanos = 100;
        f233.lastSentNanos = 250;
        f234.lastSentNanos = 400;

        SendQueue.Frame first = queue.nextBatch(2_000_500, 8, 16, 1_000);
        assertSame(f230, first);
        assertEquals("all five consecutive due repairs share one record", 5, queue.batchSize());
        assertSame(f232, queue.batchFrame(2));
        assertSame(f234, queue.batchFrame(4));
        assertNull(queue.nextBatch(2_000_500, 8, 16, 1_000));
    }

    @Test
    public void backwardRepairExpansionStopsAtHeldFramesAndLimits() {
        SendQueue queue = new SendQueue(8, 64);
        SendQueue.Frame[] f = new SendQueue.Frame[5];
        for (int i = 0; i < 5; i++) {
            f[i] = queue.add(10 + i, 40, 0);
            f[i].sendCount = SendQueue.IMMEDIATE_COPIES;
        }
        // Frame 13 is earliest (100); frame 11 is held so backward expansion stops at 12.
        f[0].lastSentNanos = 200;
        f[1].lastSentNanos = 200;
        f[2].lastSentNanos = 200;
        f[3].lastSentNanos = 100;
        f[4].lastSentNanos = 250;
        queue.markHeld(11);

        // With byte limit 120 (3 frames of 40B), expanding from 13 picks [12, 13, 14].
        SendQueue.Frame first = queue.nextBatch(2_000_500, 8, 16, 120);
        assertSame(f[2], first);
        assertEquals(3, queue.batchSize());
        assertSame(f[3], queue.batchFrame(1));
        assertSame(f[4], queue.batchFrame(2));

        // Frame 10 remains due and is sent next; held frame 11 is skipped.
        SendQueue.Frame second = queue.nextBatch(2_000_500, 8, 16, 120);
        assertSame(f[0], second);
        assertEquals(1, queue.batchSize());
        assertNull(queue.nextBatch(2_000_500, 8, 16, 120));
    }

    @Test
    public void wifiRepairIntervalWaitsThreePointFiveMillisecondsWhilePreservingImmediatePair() {
        SendQueue queue = new SendQueue(4, 64, SendQueue.WIFI_REPAIR_NANOS);
        SendQueue.Frame touch = queue.add(20, 40, 100);
        assertSame(touch, queue.next(100, 4));
        assertSame(touch, queue.next(150, 4));
        assertEquals(SendQueue.WIFI_REPAIR_NANOS, queue.nanosUntilSend(150, 4));
        assertNull(queue.next(2_000_150, 4));
        assertNull(queue.next(3_500_149, 4));
        assertEquals(1, queue.nanosUntilSend(3_500_149, 4));
        assertSame(touch, queue.next(3_500_150, 4));
        assertEquals(0, touch.repairLatenessNanos);

        // Single-copy heartbeats still keep their 5 ms interval on Wi-Fi.
        SendQueue.Frame hb = queue.add(21, 40, 4_000_000);
        hb.singleCopy = true;
        assertSame(hb, queue.next(4_000_000, 4));
        assertNull(queue.next(4_000_000, 4));
        // Touch repaired at 3_500_150 -> next due at 7_000_150; hb due at 9_000_000.
        assertEquals(3_000_150, queue.nanosUntilSend(4_000_000, 4));
        assertSame(touch, queue.next(7_000_150, 4));
        assertSame(hb, queue.next(9_000_000, 4));
    }

    @Test
    public void wifiSelectiveAckStillTriggersImmediateFastRepairForEarlierHole() {
        SendQueue queue = new SendQueue(4, 64, SendQueue.WIFI_REPAIR_NANOS);
        SendQueue.Frame slide1 = queue.add(30, 40, 0);
        assertSame(slide1, queue.next(0, 4));
        assertSame(slide1, queue.next(50_000, 4));
        SendQueue.Frame slide2 = queue.add(31, 40, 300_000);
        assertSame(slide2, queue.next(300_000, 4));
        assertSame(slide2, queue.next(350_000, 4));

        // Host reports holding seq 31 at 1.5 ms -> seq 30 repairs immediately
        // instead of waiting for the 3.5 ms Wi-Fi timer.
        assertTrue(queue.markHeld(31));
        assertEquals(0, queue.nanosUntilSend(1_500_000, 4));
        assertSame(slide1, queue.next(1_500_000, 4));
        assertEquals(0, slide1.repairLatenessNanos);
        assertEquals(SendQueue.WIFI_REPAIR_NANOS, queue.nanosUntilSend(1_500_000, 4));
    }

    @Test
    public void actualSendTimeAnchorsWifiRepairPastPreemptionDelay() {
        SendQueue queue = new SendQueue(4, 64, SendQueue.WIFI_REPAIR_NANOS);
        SendQueue.Frame touch = queue.add(40, 40, 0);
        // Copy 1 selected at t = 0, Copy 2 selected at t = 100 us.
        assertSame(touch, queue.next(0, 4));
        assertSame(touch, queue.next(100_000, 4));
        // Preemption delays Copy 2's actual wire timestamp to t = 2.1 ms (+2.0 ms).
        long actualCopy2Send = 2_100_000L;
        queue.recordActualSendTime(40, 1, actualCopy2Send);

        // At t = 3.6 ms (3.5 ms after selection, only 1.5 ms after actual wire send),
        // repair must NOT fire prematurely inside the host's 2 ms Wi-Fi holdoff.
        assertNull(queue.next(3_600_000L, 4));
        assertEquals(2_000_000L, queue.nanosUntilSend(3_600_000L, 4));

        // Repair fires cleanly 3.5 ms after Copy 2's actual wire timestamp (t = 5.6 ms),
        // preserving full 3.5 ms authenticated wire separation.
        assertNull(queue.next(actualCopy2Send + SendQueue.WIFI_REPAIR_NANOS - 1, 4));
        assertSame(touch, queue.next(actualCopy2Send + SendQueue.WIFI_REPAIR_NANOS, 4));
        assertEquals(0, touch.repairLatenessNanos);
    }
}
