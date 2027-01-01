package dev.holodori.trackpad;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Bounded retained frames awaiting acknowledgement, in sequence order. Its owner
 * supplies synchronization and the monotonic clock.
 *
 * <p>Each frame is sent as an immediate pair (or once, if {@link Frame#singleCopy}), then
 * repaired every {@link #REPAIR_NANOS} on USB, {@link #WIFI_REPAIR_NANOS} on Wi-Fi, or
 * {@link #HEARTBEAT_REPAIR_NANOS} for single-copy heartbeats until acknowledged. A new frame's
 * first copy goes ahead of older frames' still-owed twins, so fresh input never waits behind
 * insurance. {@link #nextBatch} packs already-queued consecutive frames in the same state into
 * one datagram; it never waits for more frames to arrive.
 */
final class SendQueue {
    static final long REPAIR_NANOS = 2_000_000L;
    /**
     * Healthy local 5 GHz Wi-Fi RTT sits around 3.0-4.0 ms (p50 ~3.2-3.5 ms,
     * p75 ~3.6-3.8 ms), so a 2 ms or 3.5 ms gameplay repair still fires before
     * many healthy ACKs return. Using 4.0 ms on Wi-Fi keeps immediate Copy 2
     * (zero 1-copy-loss penalty) and SACK-accelerated hole repair while cutting
     * spurious Wi-Fi repairs nearly in half vs 3.5 ms, preserving full slide
     * conservation and staying inside the 8.333 ms two-copy-loss budget. USB
     * stays at {@link #REPAIR_NANOS} (2 ms).
     */
    static final long WIFI_REPAIR_NANOS = 4_000_000L;
    /**
     * Stationary-hold heartbeats sustain the 32 ms host watchdog rather than
     * carrying new note transitions. Repairing single-copy heartbeats at 5 ms
     * stays inside the 8.333 ms frame budget and 6x inside the watchdog while
     * avoiding spurious 2 ms repairs on healthy 2.3-4.3 ms USB/Wi-Fi RTTs.
     */
    static final long HEARTBEAT_REPAIR_NANOS = 5_000_000L;
    static final int IMMEDIATE_COPIES = 2;

    static final class Frame {
        long sequence;
        final byte[] payload;
        final ByteBuffer writer;
        int payloadLength;
        long queuedNanos;
        long lastSentNanos;
        long firstSelectedNanos;
        long repairLatenessNanos;
        /** Immediate copies sent so far, plus one once repaired. */
        int sendCount;
        long sendAttempts;
        /** Sent once instead of as a pair; a lost copy is repaired like any other. */
        boolean singleCopy;
        /** The receiver reported holding this frame (selective ACK), so it is never repaired. */
        boolean held;
        /**
         * One-shot fast repair triggered when a selective ACK proves the host
         * already holds a strictly later frame while this earlier hole is missing.
         */
        boolean fastRepairDue;

        Frame(int payloadCapacity) {
            payload = new byte[payloadCapacity];
            writer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    private final Frame[] frames;
    private final long repairNanos;
    private long head;
    private long tail;
    /** First frame that may still owe an immediate copy. */
    private long immediate;
    private boolean lastWasRepair;
    private long batchStart;
    private int batchSize;

    SendQueue(int capacity, int payloadCapacity) {
        this(capacity, payloadCapacity, REPAIR_NANOS);
    }

    SendQueue(int capacity, int payloadCapacity, long repairNanos) {
        if (repairNanos <= 0) {
            throw new IllegalArgumentException("repair interval must be positive");
        }
        this.repairNanos = repairNanos;
        frames = new Frame[capacity];
        for (int index = 0; index < capacity; index++) frames[index] = new Frame(payloadCapacity);
    }

    int size() { return (int) (tail - head); }
    boolean isEmpty() { return head == tail; }
    Frame peekFirst() { return isEmpty() ? null : at(head); }
    Frame peekLast() { return isEmpty() ? null : at(tail - 1); }

    Frame add(long sequence, int payloadLength, long now) {
        if (size() == frames.length) return null;
        Frame frame = at(tail++);
        frame.sequence = sequence;
        frame.payloadLength = payloadLength;
        frame.queuedNanos = now;
        frame.lastSentNanos = 0;
        frame.firstSelectedNanos = 0;
        frame.repairLatenessNanos = 0;
        frame.sendCount = 0;
        frame.sendAttempts = 0;
        frame.singleCopy = false;
        frame.held = false;
        frame.fastRepairDue = false;
        frame.writer.clear();
        return frame;
    }

    void removeFirst() {
        if (!isEmpty()) head++;
        immediate = Math.max(head, immediate);
    }

    void clear() {
        head = tail = immediate = 0;
        lastWasRepair = false;
        batchSize = 0;
    }

    /**
     * Selective ACK. Requires consecutive sequences, as gameplay frames have.
     * Returns {@code true} if marking this frame held accelerated an earlier
     * unheld hole for immediate single-shot repair.
     */
    boolean markHeld(long sequence) {
        if (isEmpty()) return false;
        long offset = sequence - at(head).sequence;
        if (offset < 0 || offset >= size()) return false;
        long targetIndex = head + offset;
        Frame target = at(targetIndex);
        if (target.held) return false;
        target.held = true;
        target.fastRepairDue = false;
        boolean accelerated = false;
        // If an earlier unheld frame already finished its immediate sends strictly
        // before this now-held frame was first selected, the host is head-of-line
        // blocked on that hole; schedule one immediate repair instead of waiting
        // out the full repair timer.
        for (long index = head; index < targetIndex; index++) {
            Frame hole = at(index);
            if (!hole.held
                    && !hole.fastRepairDue
                    && hole.sendCount >= IMMEDIATE_COPIES
                    && (hole.lastSentNanos - target.firstSelectedNanos) < 0) {
                hole.fastRepairDue = true;
                accelerated = true;
            }
        }
        return accelerated;
    }

    /** The next single frame to send; quality probes are never batched. */
    Frame next(long now, int window) {
        return nextBatch(now, window, 1, Integer.MAX_VALUE);
    }

    /**
     * Selects and marks sent the next datagram's frames: up to {@code maxFrames}
     * consecutive frames totalling at most {@code maxBytes} of payload. Returns the
     * first, or null if nothing is due; {@link #batchFrame} returns the rest.
     */
    Frame nextBatch(long now, int window, int maxFrames, int maxBytes) {
        long end = Math.min(tail, head + window);
        advanceImmediate(end);
        // Frames owing a twin precede frames owing a first copy, and the former
        // are few (one record's worth at most in steady play).
        long start = immediate;
        while (start < end && at(start).sendCount != 0) start++;
        if (start == end) start = immediate;
        Frame fresh = start < end ? at(start) : null;
        // A due repair goes ahead of a first copy, alternating, so a missing
        // old sequence cannot be starved by a burst; twins are sent first.
        long retry = fresh == null || (!lastWasRepair && fresh.sendCount == 0)
                ? repairCandidate() : -1;
        if (retry >= 0 && isRepairDue(at(retry), now)) {
            long first = retry;
            int count = 1;
            int bytes = at(retry).payloadLength;
            // Expand backward first so consecutive already-due older holes share
            // this datagram in chronological sequence order (closing oldest hole first).
            while (count < maxFrames && first > head) {
                Frame prev = at(first - 1);
                if (prev.held || !isRepairDue(prev, now)
                        || bytes + prev.payloadLength > maxBytes) {
                    break;
                }
                first--;
                count++;
                bytes += prev.payloadLength;
            }
            while (count < maxFrames && first + count < immediate) {
                Frame next = at(first + count);
                if (next.held || !isRepairDue(next, now)
                        || bytes + next.payloadLength > maxBytes) {
                    break;
                }
                count++;
                bytes += next.payloadLength;
            }
            lastWasRepair = true;
            return markBatch(first, count, now);
        }
        if (fresh != null) {
            // A first copy batches with other first copies, a twin with other twins.
            int count = 1;
            int bytes = fresh.payloadLength;
            for (; count < maxFrames && start + count < end; count++) {
                Frame next = at(start + count);
                if (next.sendCount != fresh.sendCount || bytes + next.payloadLength > maxBytes) break;
                bytes += next.payloadLength;
            }
            lastWasRepair = false;
            return markBatch(start, count, now);
        }
        batchSize = 0;
        return null;
    }

    int batchSize() { return batchSize; }

    Frame batchFrame(int offset) { return at(batchStart + offset); }

    /**
     * Aligns the repair timer anchor with the actual monotonic send timestamp
     * stamped on the wire when scheduling or preemption delayed sealing past
     * selection. Guarantees any subsequent scheduled repair carries a wire
     * timestamp at least one full repair interval after the previous attempt.
     */
    void recordActualSendTime(long firstSequence, int count, long sendStartedNanos) {
        if (isEmpty() || count <= 0) return;
        long baseSequence = at(head).sequence;
        long currentSize = size();
        for (int offset = 0; offset < count; offset++) {
            long indexOffset = (firstSequence + offset) - baseSequence;
            if (indexOffset < 0 || indexOffset >= currentSize) continue;
            Frame frame = at(head + indexOffset);
            if (sendStartedNanos - frame.lastSentNanos > 0) {
                frame.lastSentNanos = sendStartedNanos;
            }
        }
    }

    long nanosUntilSend(long now, int window) {
        if (isEmpty()) return Long.MAX_VALUE;
        long end = Math.min(tail, head + window);
        advanceImmediate(end);
        if (immediate < end) return 0;
        long retry = repairCandidate();
        if (retry < 0) return Long.MAX_VALUE;
        return Math.max(0L, repairDeadlineNanos(at(retry)) - now);
    }

    private void advanceImmediate(long end) {
        while (immediate < end && at(immediate).sendCount >= IMMEDIATE_COPIES) immediate++;
    }

    /** Shared by selection and sleep. New twins can finish between repairs,
     * and single-copy heartbeats use a longer repair interval than gameplay
     * frames, so compare true repair deadlines and break ties in sequence order. */
    private long repairCandidate() {
        long earliest = -1;
        long earliestDeadline = 0;
        for (long index = head; index < immediate; index++) {
            Frame frame = at(index);
            if (!frame.held) {
                long deadline = repairDeadlineNanos(frame);
                if (earliest < 0 || deadline - earliestDeadline < 0) {
                    earliest = index;
                    earliestDeadline = deadline;
                }
            }
        }
        return earliest;
    }

    /**
     * Stationary-hold heartbeats sustain the 32 ms host watchdog rather than
     * carrying new note transitions, so single-copy heartbeats repair at 5 ms
     * instead of the gameplay repair interval (avoiding spurious repairs on
     * healthy USB/Wi-Fi RTTs). If a heartbeat is actually lost before a later
     * frame, the host's selective ACK triggers immediate single-shot
     * {@code fastRepairDue} repair without waiting out the 5 ms timer.
     */
    private long repairIntervalNanos(Frame frame) {
        return frame.singleCopy ? HEARTBEAT_REPAIR_NANOS : repairNanos;
    }

    private long repairDeadlineNanos(Frame frame) {
        return frame.fastRepairDue
                ? frame.lastSentNanos
                : frame.lastSentNanos + repairIntervalNanos(frame);
    }

    private boolean isRepairDue(Frame frame, long now) {
        return frame.fastRepairDue
                || now - frame.lastSentNanos >= repairIntervalNanos(frame);
    }

    private Frame markBatch(long start, int count, long now) {
        batchStart = start;
        batchSize = count;
        for (int offset = 0; offset < count; offset++) markSent(at(start + offset), now);
        return at(start);
    }

    private Frame at(long index) { return frames[(int) (index % frames.length)]; }

    private void markSent(Frame frame, long now) {
        if (frame.sendCount == 0) frame.firstSelectedNanos = now;
        frame.repairLatenessNanos = frame.sendCount >= IMMEDIATE_COPIES && !frame.fastRepairDue
                ? Math.max(0L, now - frame.lastSentNanos - repairIntervalNanos(frame)) : 0;
        frame.fastRepairDue = false;
        frame.lastSentNanos = now;
        if (frame.sendAttempts < Long.MAX_VALUE) frame.sendAttempts++;
        if (frame.sendCount == 0 && frame.singleCopy) frame.sendCount = IMMEDIATE_COPIES;
        else if (frame.sendCount <= IMMEDIATE_COPIES) frame.sendCount++;
    }
}
