package dev.holodori.trackpad;

import android.content.Context;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.util.Log;

import com.southernstorm.noise.protocol.CipherStatePair;
import com.southernstorm.noise.protocol.HandshakeState;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashSet;
import dev.holodori.trackpad.SendQueue.Frame;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.locks.LockSupport;

/** Authenticated protocol-v6 transport for pairing and lossless touch input. */
final class SecureTransport implements TouchTransport {
    interface PairingListener {
        void onPairingStatus(String message);

        void onPatternReady();

        void onPatternMatched();

        void onQuality(String message);

        void onPairingComplete();

        void onPairingFailed(String message);
    }

    private static final String TAG = "HolodoriSecure";
    private static final String XX_NAME = "Noise_XX_25519_ChaChaPoly_BLAKE2s";
    private static final long DISCOVERY_INTERVAL_NANOS = 100_000_000L;
    // A paired phone's IK retry starts fast so an in-game recovery is not
    // held behind a lost first datagram, then backs off to discovery pace.
    private static final long REMEMBERED_FIRST_RETRY_NANOS = 4_000_000L;
    // Cap IK retry spacing at 32 ms for the first 500 ms after a live session
    // drops so 140-200 ms Wi-Fi radio blackouts never hit a 100 ms dead gap.
    private static final long ACTIVE_RECOVERY_WINDOW_NANOS = 500_000_000L;
    private static final long ACTIVE_RECOVERY_RETRY_CAP_NANOS = 32_000_000L;
    private static final long RECONNECT_MIN_BACKOFF_NANOS = 4_000_000L;
    private static final long RECONNECT_MAX_BACKOFF_NANOS = 64_000_000L;
    private static final long APPLICATION_RETRY_NANOS = 100_000_000L;
    private static final long HANDSHAKE_TIMEOUT_NANOS = 5_000_000_000L;
    private static final long PAIRING_TIMEOUT_NANOS = 60_000_000_000L;
    private static final long INTERFACE_REVALIDATE_NANOS = 500_000_000L;
    static final long IDLE_PING_NANOS = 500_000_000L;
    /**
     * Many Android Wi-Fi firmwares drop into 802.11 Power Save after 100-200 ms
     * of radio silence even while {@code WIFI_MODE_FULL_LOW_LATENCY} is held,
     * causing 15-25 ms wakeup stalls on the next tap. Keeping Wi-Fi idle pings
     * at 80 ms during an active Start session keeps the radio awake across
     * inter-note gaps; USB stays at {@link #IDLE_PING_NANOS} (500 ms).
     */
    static final long WIFI_IDLE_PING_NANOS = 80_000_000L;
    private static final long IDLE_HOST_TIMEOUT_NANOS = 2_000_000_000L;
    private static final long ACTIVE_HOST_TIMEOUT_NANOS = 64_000_000L;
    private static final long MAX_GAMEPLAY_BACKLOG_NANOS = 64_000_000L;
    private static final int INITIAL_SEND_COPIES = 2;
    private static final int DEFAULT_HOST_WINDOW = 64;
    private static final int MAX_HOST_WINDOW = 256;
    private static final int MAX_TOUCH_FRAME = SecureProtocol.TOUCH_FRAME_HEADER_SIZE
            + TouchSample.MAX_CONTACTS * SecureProtocol.CONTACT_SIZE;

    private final Context context;
    private final TouchTransport.Listener listener;
    private final SecureProtocol.TransportKind transport;
    private final CredentialStore credentials;
    private final WifiManager wifiManager;
    private final SecureRandom random = new SecureRandom();
    private final Object lifecycleLock = new Object();
    private final Object queueLock = new Object();
    private final Object ikLock = new Object();
    private final SendQueue unacknowledged;
    private final ArrayBlockingQueue<int[]> submittedPattern = new ArrayBlockingQueue<>(1);
    /** The latest complete snapshot: every queued frame, heartbeat, and reconstruction. */
    private final ContactSnapshot retained = new ContactSnapshot();

    private volatile int generation;
    private volatile int sessionEpoch;
    private volatile boolean running;
    private volatile boolean pairing;
    private volatile NetworkBinding binding;
    private volatile SecureProtocol.Channel channel;

    private volatile Thread controlThread;
    private volatile Thread writerThread;
    private volatile Thread watchdogThread;
    private Thread pairingThread;
    private PreparedIk preparedIk;
    /** Generation whose worker is building an IK request, or -1. */
    private int preparingIkGeneration = -1;
    private volatile boolean nonRetryableFailure;
    private boolean sessionStarted;
    private int hostWindow = DEFAULT_HOST_WINDOW;
    private int hostLaneCount = 6;
    private long sessionId;
    private long nextSequence;
    private long highestAcknowledged = SecureProtocol.NO_ACK;
    private final HoldHeartbeat heartbeat = new HoldHeartbeat();
    private long lastPingNanos;
    private long nextPingId;
    private long lastPongId = SecureProtocol.NO_ACK;
    private long lastIdleResponseNanos;
    private long lastHostSendNanos;
    private long lastControlReceiveNanos;
    private long lastAcknowledgementProgressNanos;
    private long activePathStartedNanos;
    private int activeContactCount;
    private boolean queueOverflowed;
    private final DiagnosticWorker diagnostics;
    // Unwrapped once per Start: reconnects must not repeat a Keystore unwrap
    // (one of which ran on the UI thread). Destroyed by close(); Forget is
    // only reachable after Stop, and every open() still checks pairing.
    private final Object identityLock = new Object();
    private CredentialStore.Identity rememberedIdentity;
    // Last authenticated host on this Start. IK is unicast there first so a
    // reconnect does not depend on Wi-Fi broadcast delivery (basic rate,
    // no MAC retry, held to DTIM for power-saving receivers).
    private volatile InetSocketAddress lastHost;

    SecureTransport(
            Context context,
            TouchTransport.Listener listener,
            SecureProtocol.TransportKind transport
    ) {
        this.context = context.getApplicationContext() == null
                ? context
                : context.getApplicationContext();
        this.listener = listener;
        this.transport = transport;
        long gameplayRepairNanos = transport == SecureProtocol.TransportKind.WIFI
                ? SendQueue.WIFI_REPAIR_NANOS
                : SendQueue.REPAIR_NANOS;
        unacknowledged = new SendQueue(MAX_HOST_WINDOW, MAX_TOUCH_FRAME, gameplayRepairNanos);
        credentials = new CredentialStore(this.context);
        wifiManager = (WifiManager) this.context.getSystemService(Context.WIFI_SERVICE);
        diagnostics = this.context.getSharedPreferences("trackpad", Context.MODE_PRIVATE)
                .getBoolean("diagnostics", false)
                ? new DiagnosticWorker(this.context, transport, () -> binding) : null;
    }

    boolean startPairing(PairingListener callback) {
        if (callback == null) throw new IllegalArgumentException("Pairing listener is required");
        close();
        submittedPattern.clear();
        synchronized (lifecycleLock) {
            pairing = true;
            int pairGeneration = ++generation;
            pairingThread = new Thread(
                    () -> pairingLoop(pairGeneration, callback),
                    "Secure pairing"
            );
            pairingThread.start();
        }
        return true;
    }

    boolean submitPairingPattern(int[] pattern) {
        if (!pairing || pattern == null || pattern.length != 8) return false;
        int[] copy = pattern.clone();
        for (int lane : copy) {
            if (lane < 1 || lane > 6) return false;
        }
        return submittedPattern.offer(copy);
    }

    void cancelPairing() {
        close();
    }

    @Override
    public boolean open() {
        closeInternal(0, false);
        if (diagnostics != null) diagnostics.start();
        synchronized (queueLock) {
            resetSessionStateLocked();
        }
        int sessionGeneration;
        synchronized (lifecycleLock) {
            nonRetryableFailure = false;
            running = true;
            sessionGeneration = ++generation;
            controlThread = new Thread(
                    traced(() -> controlLoop(sessionGeneration)),
                    "Secure handshake and ACKs"
            );
            writerThread = new Thread(
                    traced(() -> writerLoop(sessionGeneration)),
                    "Secure touch writer"
            );
            watchdogThread = new Thread(
                    traced(() -> watchdogLoop(sessionGeneration)),
                    "Secure liveness watchdog"
            );
            controlThread.start();
            writerThread.start();
            watchdogThread.start();
        }
        if (isGameplayActive(sessionGeneration)) {
            listener.onConnectionChanged(
                    false,
                    "Searching for the paired host over " + transportLabel()
            );
        }
        return true;
    }

    @Override
    public boolean shouldReconnect() {
        return !nonRetryableFailure;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void offerFrame(
            int action,
            int actionPointerId,
            boolean locked,
            long eventNanos,
            long callbackNanos,
            boolean historical,
            int contactCount,
            int[] pointerIds,
            float[] x,
            float[] y,
            float[] pressure,
            float[] touchMajor,
            boolean[] touching,
            boolean moreFollow
    ) {
        if (contactCount < 0 || contactCount > TouchSample.MAX_CONTACTS) {
            throw new IllegalArgumentException("Unsupported contact count: " + contactCount);
        }
        boolean wakeWriter = false;
        boolean wakeWatchdog = false;
        synchronized (queueLock) {
            boolean wasActiveDataPath = hasActiveDataPathLocked();
            retained.copyFrom(contactCount, pointerIds, x, y, 0, pressure, touchMajor, touching);
            activeContactCount = retained.activeCount();
            int frameFlags = (locked ? TouchSample.FRAME_FLAG_LOCKED : 0)
                    | (historical ? TouchSample.FRAME_FLAG_HISTORICAL : 0);
            // Handshake and sequence-zero CANCEL form a hard boundary. Keep
            // only the latest snapshot until the host commits that boundary.
            if (!running || !sessionStarted) {
                if (diagnostics != null) recordLocked(DiagnosticRecorder.NOT_QUEUED, callbackNanos, -1,
                        eventNanos, historical ? 1 : 0, 1, 0, 0, 0, 0, 0);
                return;
            }
            long now = System.nanoTime();
            Frame added = enqueueFrameLocked(action, actionPointerId, frameFlags, eventNanos,
                    callbackNanos, now, contactCount, pointerIds, x, y, 0, pressure, touchMajor, touching);
            boolean overflow = added == null;
            wakeWatchdog = updateActivePathStateLocked(wasActiveDataPath, now) || overflow;
            // The rest of this MotionEvent's samples are already in hand and
            // follow within microseconds; waking once lets one sealed record
            // carry them all instead of sealing each sample separately.
            wakeWriter = !moreFollow || overflow;
        }
        // Unpark after releasing queueLock so writer/watchdog never wake straight
        // into monitor contention with the UI thread.
        if (wakeWriter) wakeWriter();
        if (wakeWatchdog) notifyWatchdog();
    }

    @Override
    public void offerMoveBatch(
            int sampleCount,
            long[] eventNanos,
            long callbackNanos,
            int contactCount,
            int[] pointerIds,
            float[] x,
            float[] y,
            float[] pressure,
            float[] touchMajor
    ) {
        if (sampleCount <= 0) return;
        if (contactCount < 0 || contactCount > TouchSample.MAX_CONTACTS) {
            throw new IllegalArgumentException("Unsupported contact count: " + contactCount);
        }
        int lastOffset = (sampleCount - 1) * contactCount;
        boolean wakeWatchdog = false;
        // Enqueue every sample already delivered in this MotionEvent under one
        // lock so an active writer cannot split them across separate records.
        synchronized (queueLock) {
            boolean wasActiveDataPath = hasActiveDataPathLocked();
            retained.copyFrom(contactCount, pointerIds, x, y, lastOffset, pressure, touchMajor, null);
            activeContactCount = contactCount;
            if (!running || !sessionStarted) {
                if (diagnostics != null) {
                    for (int sample = 0; sample < sampleCount; sample++) {
                        boolean historical = sample < sampleCount - 1;
                        recordLocked(DiagnosticRecorder.NOT_QUEUED, callbackNanos, -1,
                                eventNanos[sample], historical ? 1 : 0, 1, 0, 0, 0, 0, 0);
                    }
                }
                return;
            }
            long now = System.nanoTime();
            boolean overflow = false;
            for (int sample = 0; sample < sampleCount; sample++) {
                boolean historical = sample < sampleCount - 1;
                int frameFlags = TouchSample.FRAME_FLAG_LOCKED
                        | (historical ? TouchSample.FRAME_FLAG_HISTORICAL : 0);
                if (enqueueFrameLocked(TouchSample.ACTION_MOVE, 0, frameFlags, eventNanos[sample],
                        callbackNanos, now, contactCount, pointerIds, x, y,
                        sample * contactCount, pressure, touchMajor, null) == null) {
                    overflow = true;
                }
            }
            wakeWatchdog = updateActivePathStateLocked(wasActiveDataPath, now) || overflow;
        }
        wakeWriter();
        if (wakeWatchdog) notifyWatchdog();
    }

    /** Queues one frame from a snapshot; returns null, flagging overflow, when full. */
    private Frame enqueueFrameLocked(
            int action,
            int actionPointerId,
            int frameFlags,
            long eventNanos,
            long callbackNanos,
            ContactSnapshot contacts
    ) {
        return enqueueFrameLocked(action, actionPointerId, frameFlags, eventNanos, callbackNanos,
                System.nanoTime(), contacts.count, contacts.pointerIds, contacts.x, contacts.y, 0,
                contacts.pressure, contacts.touchMajor, contacts.touching);
    }

    /** Queues one frame; returns null, flagging overflow, when the window is full. */
    private Frame enqueueFrameLocked(
            int action,
            int actionPointerId,
            int frameFlags,
            long eventNanos,
            long callbackNanos,
            long queuedNanos,
            int contactCount,
            int[] pointerIds,
            float[] x,
            float[] y,
            int offset,
            float[] pressure,
            float[] touchMajor,
            boolean[] touchingFlags
    ) {
        boolean historical = (frameFlags & TouchSample.FRAME_FLAG_HISTORICAL) != 0;
        if (unacknowledged.size() >= MAX_HOST_WINDOW) {
            // Never evict or coalesce gameplay. The watchdog turns this into
            // a clean authenticated-session failure and the retained snapshot
            // is reconstructed only after a fresh IK + sequence-zero CANCEL.
            queueOverflowed = true;
            if (diagnostics != null) recordLocked(DiagnosticRecorder.NOT_QUEUED, callbackNanos, -1,
                    eventNanos, historical ? 1 : 0, 2, unacknowledged.size(), hostWindow, 0, 0, 0);
            return null;
        }
        long sequence = nextSequence++;
        int payloadLength = SecureProtocol.TOUCH_FRAME_HEADER_SIZE
                + contactCount * SecureProtocol.CONTACT_SIZE;
        Frame pending = unacknowledged.add(sequence, payloadLength, queuedNanos);
        ByteBuffer packet = pending.writer;
        packet.putLong(eventNanos);
        packet.putLong(callbackNanos);
        packet.put((byte) action);
        packet.put((byte) (actionPointerId & 0xFF));
        packet.put((byte) contactCount);
        packet.put((byte) frameFlags);
        if (diagnostics != null) recordLocked(DiagnosticRecorder.QUEUED,
                pending.queuedNanos, sequence, eventNanos, callbackNanos,
                diagnosticFlags(action, frameFlags), unacknowledged.size(), hostWindow, 0, 0, 0);
        for (int index = 0; index < contactCount; index++) {
            int slot = offset + index;
            float localX = x[slot];
            float localY = y[slot];
            boolean touching = touchingFlags == null || touchingFlags[index];
            boolean inside = localX >= 0f && localX <= 1f
                    && localY >= 0f && localY <= 1f;
            int contactFlags = inside ? TouchSample.CONTACT_FLAG_INSIDE : 0;
            if (touching) contactFlags |= TouchSample.CONTACT_FLAG_TIP;
            packet.put((byte) (pointerIds[index] & 0xFF));
            packet.put((byte) contactFlags);
            packet.putShort((short) clampFixed(localX));
            packet.putShort((short) clampFixed(localY));
            packet.putShort((short) normalizeUnsigned(pressure[slot]));
            packet.putShort((short) normalizeUnsigned(touchMajor[slot]));
        }
        return pending;
    }

    private void controlLoop(int sessionGeneration) {
        ThreadPriority.raiseHotPath();
        CredentialStore.Identity identity = null;
        long retryBackoffNanos = RECONNECT_MIN_BACKOFF_NANOS;
        boolean establishedOnce = false;
        try {
            identity = rememberedIdentity(sessionGeneration);
            if (!isGameplayActive(sessionGeneration)) return;
            if (identity == null || !identity.hasPairedHost()) {
                nonRetryableFailure = true;
                if (closeSession(sessionGeneration)) {
                    listener.onConnectionChanged(false, "Pair this phone before Start");
                }
                return;
            }
            SecureProtocol.HostControl control = new SecureProtocol.HostControl();
            SecureProtocol.RecordHeader header = new SecureProtocol.RecordHeader();
            byte[] controlPayload = new byte[SecureProtocol.CONTROL_PAYLOAD_SIZE];
            byte[] receiveBytes = new byte[SecureProtocol.MAX_DATAGRAM_SIZE];
            ByteBuffer directIn = ByteBuffer.allocateDirect(SecureProtocol.MAX_DATAGRAM_SIZE);

            while (isGameplayActive(sessionGeneration)) {
                NetworkBinding sessionBinding = null;
                int currentEpoch = sessionEpoch;
                boolean hadLiveSession = false;
                try {
                    sessionBinding = openOrRecoverBinding(sessionGeneration);
                    if (sessionBinding == null) return;
                    currentEpoch = sessionEpoch;
                    EstablishedChannel established = establishRemembered(
                            sessionGeneration,
                            currentEpoch,
                            sessionBinding,
                            identity,
                            control,
                            establishedOnce
                    );
                    if (!installChannel(sessionGeneration, currentEpoch, established.channel)) {
                        established.channel.close();
                        continue;
                    }
                    startSession(sessionGeneration, currentEpoch, control, established.receivedNanos);
                    hadLiveSession = true;
                    establishedOnce = true;
                    retryBackoffNanos = RECONNECT_MIN_BACKOFF_NANOS;
                    // Precompute the next fresh IK message 1, warm ART JIT once,
                    // and stage a standby UDP channel off the hot path so any
                    // transient stall recovery skips crypto and socket setup.
                    schedulePreparedIk(sessionGeneration, sessionBinding);
                    // Block in receive() during gameplay instead of waking on 4 ms
                    // SocketTimeoutExceptions; watchdogThread enforces liveness deadlines
                    // and interruptSession()/closeInternal() closes the socket on boundary.
                    sessionBinding.socket().setSoTimeout(0);

                    while (isGameplayActive(sessionGeneration) && sessionEpoch == currentEpoch) {
                        boolean received = receiveAuthenticated(
                                sessionGeneration,
                                currentEpoch,
                                sessionBinding,
                                established.channel,
                                directIn,
                                receiveBytes,
                                header,
                                controlPayload
                        );
                        if (received) {
                            handleHostControl(
                                    sessionGeneration, currentEpoch, header, controlPayload, control);
                        }
                    }
                } catch (HostAbortException abort) {
                    interruptSession(
                            sessionGeneration,
                            currentEpoch,
                            false,
                            abort,
                            "Authenticated " + shortTransportLabel() + " session lost; restarting"
                    );
                } catch (Exception error) {
                    if (!isGameplayActive(sessionGeneration)) return;
                    if (hadLiveSession) {
                        interruptSession(
                                sessionGeneration,
                                currentEpoch,
                                true,
                                error,
                                "Authenticated " + shortTransportLabel() + " session lost; restarting"
                        );
                    } else {
                        clearProvisionalBinding(sessionGeneration, sessionBinding);
                        if (establishedOnce) {
                            listener.onConnectionChanged(
                                    false,
                                    "Searching for the paired host over " + transportLabel()
                            );
                        }
                        LockSupport.parkNanos(this, retryBackoffNanos);
                        if (Thread.interrupted() && !isGameplayActive(sessionGeneration)) return;
                        retryBackoffNanos = Math.min(RECONNECT_MAX_BACKOFF_NANOS, retryBackoffNanos * 2);
                    }
                }
            }
        } catch (CredentialStore.CredentialException error) {
            nonRetryableFailure = true;
            if (closeSession(sessionGeneration)) {
                listener.onConnectionChanged(false, error.getMessage());
            }
        } catch (Exception error) {
            failGameplay(sessionGeneration, error);
        } finally {
            if (identity != null) identity.destroy();
        }
    }

    /**
     * Reuses the validated network and Wi-Fi low-latency lock across in-transport
     * session recovery with a fresh ephemeral socket, or opens a fresh binding.
     */
    private NetworkBinding openOrRecoverBinding(int sessionGeneration) throws IOException {
        NetworkBinding previous;
        synchronized (lifecycleLock) {
            if (!isGameplayActive(sessionGeneration)) return null;
            previous = binding;
        }
        if (previous != null) {
            NetworkBinding recovered = null;
            try {
                recovered = previous.reopenForRecovery();
            } catch (IOException ignored) {
                recovered = null;
            }
            if (recovered != null) {
                if (replaceBinding(sessionGeneration, previous, recovered)) return recovered;
                return null;
            }
            // Selected interface changed or socket reopen failed; drop cached peer
            // and release the old binding/lock before full discovery.
            lastHost = null;
            clearProvisionalBinding(sessionGeneration, previous);
        }
        NetworkBinding fresh = NetworkBinding.open(context, transport);
        if (!installBinding(sessionGeneration, fresh)) return null;
        return fresh;
    }

    private boolean replaceBinding(
            int expectedGeneration,
            NetworkBinding expectedPrevious,
            NetworkBinding next
    ) {
        synchronized (lifecycleLock) {
            if (!isActive(expectedGeneration) || binding != expectedPrevious) {
                next.close();
                return false;
            }
            binding = next;
            return true;
        }
    }

    private void clearProvisionalBinding(int expectedGeneration, NetworkBinding failed) {
        if (failed == null) return;
        boolean owned;
        synchronized (lifecycleLock) {
            owned = isActive(expectedGeneration) && binding == failed;
            if (owned) binding = null;
        }
        if (owned) failed.close();
    }

    /** Precomputed fresh Noise IK message 1 for one upcoming reconnect attempt. */
    private static final class PreparedIk {
        final byte[] exchangeId;
        final FastNoiseIk handshake;
        final byte[] request;

        PreparedIk(byte[] exchangeId, FastNoiseIk handshake, byte[] request) {
            this.exchangeId = exchangeId;
            this.handshake = handshake;
            this.request = request;
        }

        void destroy() {
            Arrays.fill(exchangeId, (byte) 0);
            Arrays.fill(request, (byte) 0);
            handshake.destroy();
        }
    }

    private PreparedIk buildPreparedIk(CredentialStore.Identity identity) throws Exception {
        byte[] exchangeId = new byte[16];
        byte[] message = null;
        byte[] prologue = null;
        FastNoiseIk handshake = null;
        boolean success = false;
        try {
            random.nextBytes(exchangeId);
            prologue = SecureProtocol.prologue(transport, exchangeId);
            handshake = new FastNoiseIk(
                    identity.privateKey,
                    identity.pairedHostPublicKey,
                    prologue,
                    null,
                    random
            );
            message = handshake.writeMessage1();
            byte[] request = SecureProtocol.encodePairEnvelope(
                    SecureProtocol.IK_MESSAGE_1,
                    exchangeId,
                    1,
                    transport,
                    message
            );
            PreparedIk built = new PreparedIk(exchangeId, handshake, request);
            success = true;
            return built;
        } finally {
            if (message != null) Arrays.fill(message, (byte) 0);
            if (prologue != null) Arrays.fill(prologue, (byte) 0);
            if (!success) {
                Arrays.fill(exchangeId, (byte) 0);
                if (handshake != null) handshake.destroy();
            }
        }
    }

    private void schedulePreparedIk(int expectedGeneration, NetworkBinding activeBinding) {
        boolean shouldPrepareIk;
        synchronized (ikLock) {
            if (!isGameplayActive(expectedGeneration)) return;
            shouldPrepareIk = preparedIk == null && preparingIkGeneration != expectedGeneration;
            if (shouldPrepareIk) preparingIkGeneration = expectedGeneration;
        }
        Thread worker = new Thread(() -> {
            ThreadPriority.lowerBackground();
            CredentialStore.Identity identity = null;
            PreparedIk built = null;
            try {
                if (activeBinding != null && isGameplayActive(expectedGeneration)) {
                    activeBinding.prepareStandbyChannel();
                }
                if (isGameplayActive(expectedGeneration)) {
                    FastNoiseIk.warmUpOnce();
                }
                if (shouldPrepareIk) {
                    identity = rememberedIdentity(expectedGeneration);
                    if (identity != null && identity.hasPairedHost()
                            && isGameplayActive(expectedGeneration)) {
                        built = buildPreparedIk(identity);
                    }
                }
            } catch (Exception ignored) {
                // Best effort: establishRemembered / reopenForRecovery fall back inline.
            } finally {
                if (identity != null) identity.destroy();
                if (shouldPrepareIk) {
                    synchronized (ikLock) {
                        if (preparingIkGeneration == expectedGeneration) preparingIkGeneration = -1;
                        if (built != null && isGameplayActive(expectedGeneration)
                                && preparedIk == null) {
                            preparedIk = built;
                            built = null;
                        }
                    }
                }
                if (built != null) built.destroy();
            }
        }, "Secure IK prepare");
        worker.setDaemon(true);
        worker.start();
    }

    private PreparedIk takePreparedIk() {
        synchronized (ikLock) {
            PreparedIk taken = preparedIk;
            preparedIk = null;
            return taken;
        }
    }

    private void destroyPreparedIk() {
        PreparedIk stale = takePreparedIk();
        if (stale != null) stale.destroy();
    }

    /** A remembered-peer channel and when its IK response arrived. */
    private static final class EstablishedChannel {
        final SecureProtocol.Channel channel;
        final long receivedNanos;

        EstablishedChannel(SecureProtocol.Channel channel, long receivedNanos) {
            this.channel = channel;
            this.receivedNanos = receivedNanos;
        }
    }

    /**
     * Runs Noise IK with the paired host. IK message 2 carries the host's session
     * parameters, decoded into {@code parameters}, so the session starts at once.
     */
    private EstablishedChannel establishRemembered(
            int sessionGeneration,
            int expectedEpoch,
            NetworkBinding sessionBinding,
            CredentialStore.Identity identity,
            SecureProtocol.HostControl parameters,
            boolean activeRecovery
    ) throws Exception {
        PreparedIk prepared = takePreparedIk();
        byte[] payload = new byte[SecureProtocol.MAX_DATAGRAM_SIZE];
        try {
            if (prepared == null) prepared = buildPreparedIk(identity);
            long started = System.nanoTime();
            long deadline = started + HANDSHAKE_TIMEOUT_NANOS;
            long activeRecoveryUntil = activeRecovery ? started + ACTIVE_RECOVERY_WINDOW_NANOS : 0L;
            long nextSend = 0;
            long retryInterval = REMEMBERED_FIRST_RETRY_NANOS;
            int sendAttempts = 0;
            int currentTimeoutMillis = -1;
            InetSocketAddress preferredHost = lastHost;
            DatagramPacket incoming = new DatagramPacket(
                    new byte[SecureProtocol.MAX_DATAGRAM_SIZE],
                    SecureProtocol.MAX_DATAGRAM_SIZE
            );
            while (isGameplayActive(sessionGeneration)
                    && sessionEpoch == expectedEpoch
                    && System.nanoTime() < deadline) {
                long now = System.nanoTime();
                if (now >= nextSend) {
                    // On the first attempt with a cached host IP, send unicast only so
                    // basic-rate Wi-Fi broadcasts do not delay or duplicate the reply.
                    sessionBinding.sendDiscovery(
                            prepared.request, preferredHost, sendAttempts > 0);
                    sendAttempts++;
                    nextSend = now + retryInterval;
                    retryInterval = nextRememberedRetry(
                            retryInterval, activeRecovery && now < activeRecoveryUntil);
                }
                long remainingNanos = Math.min(nextSend, deadline) - now;
                int timeoutMillis = (int) Math.max(1L, (remainingNanos + 999_999L) / 1_000_000L);
                if (timeoutMillis != currentTimeoutMillis) {
                    sessionBinding.socket().setSoTimeout(timeoutMillis);
                    currentTimeoutMillis = timeoutMillis;
                }
                incoming.setLength(incoming.getData().length);
                try {
                    sessionBinding.socket().receive(incoming);
                } catch (SocketTimeoutException ignored) {
                    continue;
                }
                long receivedNanos = System.nanoTime();
                InetSocketAddress source = (InetSocketAddress) incoming.getSocketAddress();
                SecureProtocol.PairEnvelope envelope;
                try {
                    envelope = SecureProtocol.decodePairEnvelope(
                            incoming.getData(),
                            incoming.getLength()
                    );
                } catch (SecureProtocol.ProtocolException ignored) {
                    continue;
                }
                if (envelope.transport != transport
                        || !Arrays.equals(envelope.exchangeId, prepared.exchangeId)
                        || envelope.kind != SecureProtocol.IK_CONTINUE
                        || envelope.step != 2
                        || !sessionBinding.acceptAndPin(source)) {
                    continue;
                }
                int decrypted = prepared.handshake.readMessage2(
                        envelope.payload,
                        0,
                        envelope.payload.length,
                        payload
                );
                if (decrypted != SecureProtocol.SESSION_PARAMETERS_SIZE) {
                    throw new IOException("Malformed Noise IK response");
                }
                SecureProtocol.decodeHostControl(payload, decrypted, MAX_HOST_WINDOW, parameters);
                SecureProtocol.Channel fastChannel = prepared.handshake.splitChannel();
                lastHost = source;
                return new EstablishedChannel(fastChannel, receivedNanos);
            }
            throw new IOException("Paired host not found on the selected interface");
        } finally {
            Arrays.fill(payload, (byte) 0);
            if (prepared != null) prepared.destroy();
        }
    }

    /**
     * Opens a fresh gameplay session: sequence zero is the session-start CANCEL,
     * then a reconstruction of any held contacts. The host applies sequences in
     * order, so neither waits for an ACK, and taps meanwhile are sent rather than
     * collapsing into the retained snapshot.
     */
    private void startSession(
            int sessionGeneration,
            int expectedEpoch,
            SecureProtocol.HostControl parameters,
            long receivedNanos
    ) {
        boolean started = false;
        synchronized (queueLock) {
            if (!isGameplayActive(sessionGeneration) || sessionEpoch != expectedEpoch) return;
            hostWindow = parameters.receiveWindow;
            hostLaneCount = parameters.laneCount;
            lastHostSendNanos = parameters.hostSendNanos;
            lastControlReceiveNanos = receivedNanos;
            lastIdleResponseNanos = receivedNanos;
            sessionId = nextSessionId();
            nextSequence = 0;
            highestAcknowledged = SecureProtocol.NO_ACK;
            clearUnacknowledgedLocked();
            long now = System.nanoTime();
            enqueueFrameLocked(TouchSample.ACTION_CANCEL, 0, TouchSample.FRAME_FLAG_SESSION_START,
                    now, now, ContactSnapshot.NONE);
            sessionStarted = true;
            if (activeContactCount > 0) {
                activePathStartedNanos = now;
                enqueueRetainedSnapshotLocked(now, false);
            }
            started = true;
        }
        if (!started) return;
        wakeWriter();
        notifyWatchdog();
        listener.onHostLaneCountChanged(hostLaneCount);
        listener.onConnectionChanged(true, "Authenticated " + transportLabel() + " connected");
    }

    private boolean receiveAuthenticated(
            int sessionGeneration,
            int expectedEpoch,
            NetworkBinding sessionBinding,
            SecureProtocol.Channel sessionChannel,
            ByteBuffer directIn,
            byte[] bytes,
            SecureProtocol.RecordHeader header,
            byte[] plaintext
    ) throws IOException {
        directIn.clear();
        if (sessionBinding.isConnected()) {
            if (sessionBinding.receiveDirect(directIn) <= 0) return false;
        } else {
            // Without a connected channel the kernel does not drop foreign senders.
            InetSocketAddress source = sessionBinding.receiveUnconnectedDirect(directIn);
            if (source == null || !sessionBinding.isPinnedPeer(source)) return false;
        }
        if (!isGameplayActive(sessionGeneration) || sessionEpoch != expectedEpoch) return false;
        directIn.flip();
        int length = directIn.remaining();
        directIn.get(bytes, 0, length);
        try {
            header.receivedNanos = System.nanoTime();
            sessionChannel.openInto(bytes, length, header, plaintext);
            return true;
        } catch (SecureProtocol.AuthenticationException ignored) {
            if (diagnostics != null) diagnostics.controlDrops.incrementAndGet(0);
            return false;
        } catch (SecureProtocol.ReplayException ignored) {
            if (diagnostics != null) diagnostics.controlDrops.incrementAndGet(1);
            return false;
        } catch (SecureProtocol.ProtocolException ignored) {
            if (diagnostics != null) diagnostics.controlDrops.incrementAndGet(2);
            // Header corruption is unauthenticated until AEAD succeeds. Drop it
            // silently and never let hostile traffic sustain liveness.
            return false;
        }
    }

    private void handleHostControl(
            int sessionGeneration,
            int expectedEpoch,
            SecureProtocol.RecordHeader header,
            byte[] payload,
            SecureProtocol.HostControl control
    ) throws IOException, HostAbortException {
        if (header.messageType == SecureProtocol.HOST_AUTH_ABORT) {
            // The host already released input; restart now rather than after
            // the 64 ms active or 2 s idle watchdog.
            throw new HostAbortException();
        }
        if (header.flags != 0 || header.payloadLength != SecureProtocol.CONTROL_PAYLOAD_SIZE) {
            throw new IOException("Malformed authenticated host control");
        }
        try {
            SecureProtocol.decodeHostControl(payload, header.payloadLength, MAX_HOST_WINDOW, control);
        } catch (SecureProtocol.ProtocolException error) {
            throw new IOException("Invalid authenticated host control values", error);
        }
        boolean wakeWriter = false;
        synchronized (queueLock) {
            if (!isGameplayActive(sessionGeneration) || sessionEpoch != expectedEpoch) return;
            if (header.sessionId != sessionId) {
                throw new IOException("Host control belongs to the wrong session");
            }
            long receiveNanos = header.receivedNanos;
            if (header.messageType == SecureProtocol.HOST_ACK) {
                boolean hadFramesBeyondWindow = unacknowledged.size() > hostWindow;
                boolean awaitingSessionStart = highestAcknowledged == SecureProtocol.NO_ACK;
                boolean progressed = acknowledgeLocked(
                        header.logicalId, receiveNanos, control.hostSendNanos);
                if (progressed) {
                    lastAcknowledgementProgressNanos = receiveNanos;
                    lastIdleResponseNanos = receiveNanos;
                    // The last ACK can expose a hold deadline earlier than the
                    // pending repair timer. Avoid waking on ordinary fast ACKs.
                    wakeWriter = awaitingSessionStart || hadFramesBeyondWindow
                            || (activeContactCount > 0 && unacknowledged.isEmpty()
                            && holdDeadlinePrecedesRepair(heartbeat.remainingNanos(receiveNanos)));
                }
                if (markHeldLocked(header.logicalId, control.selectiveAck)) {
                    wakeWriter = true;
                }
            } else if (header.messageType == SecureProtocol.HOST_PONG) {
                if (control.selectiveAck != 0
                        || Long.compareUnsigned(header.logicalId, nextPingId) >= 0) {
                    throw new IOException("Invalid authenticated PONG");
                }
                if (lastPongId == SecureProtocol.NO_ACK
                        || Long.compareUnsigned(header.logicalId, lastPongId) > 0) {
                    lastPongId = header.logicalId;
                    lastIdleResponseNanos = receiveNanos;
                }
            } else {
                throw new IOException("Unexpected authenticated host message");
            }
            lastHostSendNanos = control.hostSendNanos;
            lastControlReceiveNanos = receiveNanos;
        }
        if (wakeWriter) wakeWriter();
    }

    /** Selective ACK: stop repairing frames the host already holds behind a hole. */
    private boolean markHeldLocked(long cumulative, long selectiveAck) {
        boolean accelerated = false;
        // Bit i reports frame cumulative + 2 + i; NO_ACK (-1) makes that 1 + i.
        for (long remaining = selectiveAck; remaining != 0; remaining &= remaining - 1) {
            long sequence = cumulative + 2 + Long.numberOfTrailingZeros(remaining);
            if (Long.compareUnsigned(sequence, nextSequence) < 0) {
                accelerated |= unacknowledged.markHeld(sequence);
            }
        }
        return accelerated;
    }

    private void writerLoop(int sessionGeneration) {
        ThreadPriority.raiseHotPath();
        byte[] recordPayload = new byte[SecureProtocol.MAX_DATAGRAM_SIZE];
        ByteBuffer record = ByteBuffer.wrap(recordPayload).order(ByteOrder.LITTLE_ENDIAN);
        byte[] sendBuffer = new byte[SecureProtocol.MAX_DATAGRAM_SIZE];
        ByteBuffer directOut = ByteBuffer.allocateDirect(SecureProtocol.MAX_DATAGRAM_SIZE);
        BatchDiagnostics batch = new BatchDiagnostics();
        long cachedBatchSession = 0;
        long cachedBatchSequence = -1;
        int cachedBatchCount = 0;
        long cachedHostSendNanos = 0;
        long cachedControlReceiveNanos = 0;
        int cachedPayloadLength = 0;
        long pendingSendSession = 0;
        long pendingSendFirstSequence = -1;
        int pendingSendCount = 0;
        long pendingSendStartedNanos = 0;
        boolean recordWriter = diagnostics != null && diagnostics.recorder.writer.claimed.compareAndSet(false, true);
        if (diagnostics != null && !recordWriter) diagnostics.recorder.writerCoverageUnavailable++;
        try {
            while (isGameplayActive(sessionGeneration)) {
                NetworkBinding sessionBinding;
                SecureProtocol.Channel sessionChannel;
                int payloadLength = 0;
                int messageType = 0;
                long frameSession = 0;
                long logicalId = 0;
                int selectedCount = 0;
                int attemptEpoch;
                long parkDelay = 0;
                boolean shouldPark = false;
                synchronized (queueLock) {
                    if (!isGameplayActive(sessionGeneration)) break;
                    if (pendingSendCount > 0) {
                        if (sessionStarted && pendingSendSession == sessionId) {
                            unacknowledged.recordActualSendTime(
                                    pendingSendFirstSequence,
                                    pendingSendCount,
                                    pendingSendStartedNanos);
                        }
                        pendingSendCount = 0;
                    }
                    long now = System.nanoTime();
                    maybeEnqueueHeartbeatLocked(now);
                    sessionBinding = binding;
                    sessionChannel = channel;
                    attemptEpoch = sessionEpoch;
                    if (!sessionStarted || sessionBinding == null || sessionChannel == null) {
                        shouldPark = true;
                        parkDelay = Long.MAX_VALUE;
                    } else {
                        frameSession = sessionId;
                        Frame first = unacknowledged.nextBatch(now, hostWindow,
                                SecureProtocol.MAX_FRAMES_PER_RECORD, SecureProtocol.MAX_TOUCH_FRAME_BYTES);
                        if (first != null) {
                            int count = unacknowledged.batchSize();
                            if (first.sendAttempts == 1) {
                                heartbeat.onFirstSend(now, first.sequence + count - 1);
                            }
                            if (frameSession == cachedBatchSession
                                    && first.sequence == cachedBatchSequence
                                    && count == cachedBatchCount
                                    && lastHostSendNanos == cachedHostSendNanos
                                    && lastControlReceiveNanos == cachedControlReceiveNanos) {
                                payloadLength = cachedPayloadLength;
                                if (recordWriter) captureBatchDiagnosticsLocked(batch, count, now);
                            } else {
                                payloadLength = writeRecordLocked(record, recordWriter ? batch : null, now);
                                cachedBatchSession = frameSession;
                                cachedBatchSequence = first.sequence;
                                cachedBatchCount = count;
                                cachedHostSendNanos = lastHostSendNanos;
                                cachedControlReceiveNanos = lastControlReceiveNanos;
                                cachedPayloadLength = payloadLength;
                            }
                            logicalId = first.sequence;
                            selectedCount = count;
                            messageType = SecureProtocol.PHONE_TOUCH;
                        } else if (isPingDueLocked(now)) {
                            payloadLength = 0;
                            logicalId = nextPingId++;
                            lastPingNanos = now;
                            messageType = SecureProtocol.PHONE_PING;
                        } else {
                            parkDelay = writerDelayLocked(now);
                            shouldPark = true;
                        }
                    }
                }
                if (shouldPark) {
                    if (parkDelay == Long.MAX_VALUE) LockSupport.park(this);
                    else if (parkDelay > 0) LockSupport.parkNanos(this, parkDelay);
                    if (Thread.interrupted() && !isGameplayActive(sessionGeneration)) break;
                    continue;
                }
                boolean touch = messageType == SecureProtocol.PHONE_TOUCH;
                // USB idle pings (500 ms) keep two redundant copies; Wi-Fi idle
                // keepalives (80 ms, 25 chances inside the 2 s timeout) send one
                // copy so the host does not answer a single ping with four PONGs.
                // Touch twins are separate selections so a repair can slot between pairs.
                int copies = touch ? 1 : idlePingCopies(transport);
                try {
                    for (int copy = 0; copy < copies; copy++) {
                        long sendStarted = System.nanoTime();
                        if (touch) record.putLong(0, sendStarted);
                        boolean sendFailed = true;
                        try {
                            int sendLength = sessionChannel.sealInto(messageType, frameSession, logicalId, 0,
                                    recordPayload, payloadLength, sendBuffer);
                            directOut.clear();
                            directOut.put(sendBuffer, 0, sendLength);
                            directOut.flip();
                            sessionBinding.sendDirect(directOut);
                            sendFailed = false;
                            if (touch) {
                                pendingSendSession = frameSession;
                                pendingSendFirstSequence = logicalId;
                                pendingSendCount = selectedCount;
                                pendingSendStartedNanos = sendStarted;
                            }
                        } finally {
                            if (recordWriter && touch) {
                                batch.record(diagnostics.recorder.writer, frameSession, sendStarted, sendFailed);
                            }
                        }
                    }
                } catch (Exception error) {
                    if (!isGameplayActive(sessionGeneration)) break;
                    interruptSession(
                            sessionGeneration,
                            attemptEpoch,
                            false,
                            error,
                            "Authenticated " + shortTransportLabel() + " session lost; restarting"
                    );
                }
            }
        } catch (Exception error) {
            failGameplay(sessionGeneration, error);
        } finally {
            if (recordWriter) diagnostics.recorder.writer.claimed.set(false);
        }
    }

    /**
     * Copies the selected batch into one touch record: the per-datagram prefix,
     * then each frame. Returns the payload length; the send time is set per attempt.
     * {@code batch} is null when writer diagnostics are off.
     */
    private int writeRecordLocked(ByteBuffer record, BatchDiagnostics batch, long selectedAt) {
        int count = unacknowledged.batchSize();
        record.clear();
        record.putLong(0L);
        record.putLong(lastHostSendNanos);
        record.putLong(lastControlReceiveNanos);
        record.put((byte) count);
        while (record.position() < SecureProtocol.TOUCH_RECORD_PREFIX_SIZE) record.put((byte) 0);
        if (batch != null) {
            batch.count = count;
            batch.selectedAt = selectedAt;
        }
        for (int index = 0; index < count; index++) {
            Frame frame = unacknowledged.batchFrame(index);
            record.put(frame.payload, 0, frame.payloadLength);
            if (batch != null) batch.capture(index, frame);
        }
        return record.position();
    }

    private void captureBatchDiagnosticsLocked(BatchDiagnostics batch, int count, long selectedAt) {
        batch.count = count;
        batch.selectedAt = selectedAt;
        for (int index = 0; index < count; index++) {
            batch.capture(index, unacknowledged.batchFrame(index));
        }
    }

    private boolean isPingDueLocked(long now) {
        return !hasActiveDataPathLocked()
                // The host owns the session only once CANCEL commits.
                && highestAcknowledged != SecureProtocol.NO_ACK
                && idlePingRemainingLocked(now) <= 0;
    }

    /** How long the writer may sleep before a repair, heartbeat, or ping is due. */
    private long writerDelayLocked(long now) {
        long delay = unacknowledged.nanosUntilSend(now, hostWindow);
        if (unacknowledged.isEmpty()) {
            delay = Math.min(delay, activeContactCount > 0
                    ? heartbeat.remainingNanos(now)
                    : idlePingRemainingLocked(now));
        }
        return delay;
    }

    private long idlePingRemainingLocked(long now) {
        return idlePingRemainingNanos(
                transport,
                lastPingNanos,
                lastAcknowledgementProgressNanos,
                now
        );
    }

    static long idlePingIntervalNanos(SecureProtocol.TransportKind transport) {
        return transport == SecureProtocol.TransportKind.WIFI
                ? WIFI_IDLE_PING_NANOS
                : IDLE_PING_NANOS;
    }

    static int idlePingCopies(SecureProtocol.TransportKind transport) {
        return transport == SecureProtocol.TransportKind.WIFI ? 1 : INITIAL_SEND_COPIES;
    }

    /**
     * Remaining wait until the next idle ping. Anchors to whichever of the last
     * idle ping or last committed ACK progress is newer so lifting a finger does
     * not emit a redundant ping immediately after {@code ACTION_UP} or session-start
     * {@code CANCEL}, while still pacing pings cleanly if the host stops answering.
     */
    static long idlePingRemainingNanos(
            SecureProtocol.TransportKind transport,
            long lastPingNanos,
            long lastAckProgressNanos,
            long nowNanos
    ) {
        long anchor;
        if (lastPingNanos == 0) {
            anchor = lastAckProgressNanos;
        } else if (lastAckProgressNanos == 0) {
            anchor = lastPingNanos;
        } else {
            anchor = lastPingNanos - lastAckProgressNanos >= 0
                    ? lastPingNanos
                    : lastAckProgressNanos;
        }
        if (anchor == 0) return 0;
        long elapsed = nowNanos - anchor;
        long interval = idlePingIntervalNanos(transport);
        if (elapsed <= 0) return interval;
        return elapsed >= interval ? 0 : interval - elapsed;
    }

    /** Per-frame writer diagnostics for one batch, captured under the queue lock. */
    private static final class BatchDiagnostics {
        final long[] sequences = new long[SecureProtocol.MAX_FRAMES_PER_RECORD];
        final long[] queuedNanos = new long[SecureProtocol.MAX_FRAMES_PER_RECORD];
        final long[] ordinals = new long[SecureProtocol.MAX_FRAMES_PER_RECORD];
        final long[] repairLateness = new long[SecureProtocol.MAX_FRAMES_PER_RECORD];
        final int[] frameFlags = new int[SecureProtocol.MAX_FRAMES_PER_RECORD];
        int count;
        long selectedAt;

        void capture(int index, Frame frame) {
            sequences[index] = frame.sequence;
            queuedNanos[index] = frame.queuedNanos;
            ordinals[index] = frame.sendAttempts;
            repairLateness[index] = frame.repairLatenessNanos;
            int flags = Byte.toUnsignedInt(frame.payload[SecureProtocol.FRAME_FLAGS_OFFSET]);
            if (frame.singleCopy) flags |= DiagnosticRecorder.ATTEMPT_FLAG_SINGLE_COPY;
            frameFlags[index] = flags;
        }

        void record(DiagnosticRecorder.Ring writer, long session, long sendStarted, boolean failed) {
            long returned = System.nanoTime();
            for (int index = 0; index < count; index++) {
                writer.offer(DiagnosticRecorder.ATTEMPT, returned, session, sequences[index],
                        sendStarted, queuedNanos[index], ordinals[index], failed ? 1 : 0,
                        returned, repairLateness[index], selectedAt, frameFlags[index]);
            }
        }
    }

    private void maybeEnqueueHeartbeatLocked(long nowNanos) {
        if (!sessionStarted || activeContactCount == 0
                || !unacknowledged.isEmpty()
                || heartbeat.remainingNanos(nowNanos) > 0) {
            return;
        }
        // A heartbeat restates held contacts: one copy suffices. A lost one is
        // repaired at 5 ms, or at once when a selective ACK exposes the hole,
        // far inside the host's 32 ms watchdog.
        enqueueRetainedSnapshotLocked(nowNanos, true);
    }

    /** Full-state frame from the latest snapshot: heartbeat and fresh-session reconstruction. */
    private void enqueueRetainedSnapshotLocked(long nowNanos, boolean singleCopy) {
        Frame frame = enqueueFrameLocked(TouchSample.ACTION_HEARTBEAT, 0,
                TouchSample.FRAME_FLAG_LOCKED, nowNanos, nowNanos, retained);
        if (frame != null) frame.singleCopy = singleCopy;
    }

    private boolean acknowledgeLocked(long acknowledgedSequence, long receivedNanos, long ackHostSendNanos) {
        boolean future = acknowledgedSequence != SecureProtocol.NO_ACK
                && Long.compareUnsigned(acknowledgedSequence, nextSequence) >= 0;
        if (acknowledgedSequence == SecureProtocol.NO_ACK
                || (highestAcknowledged != SecureProtocol.NO_ACK
                && Long.compareUnsigned(acknowledgedSequence, highestAcknowledged) <= 0)
                || Long.compareUnsigned(acknowledgedSequence, nextSequence) >= 0) {
            diagnosticAckLocked(acknowledgedSequence, receivedNanos, future ? 2 : 0, ackHostSendNanos);
            return false;
        }
        diagnosticAckLocked(acknowledgedSequence, receivedNanos, 1, ackHostSendNanos);
        highestAcknowledged = acknowledgedSequence;
        while (!unacknowledged.isEmpty()) {
            Frame first = unacknowledged.peekFirst();
            if (Long.compareUnsigned(first.sequence, acknowledgedSequence) > 0) break;
            if (diagnostics != null) {
                recordFrameLocked(DiagnosticRecorder.RETIRED, receivedNanos, first, acknowledgedSequence);
            }
            unacknowledged.removeFirst();
        }
        if (!hasActiveDataPathLocked()) activePathStartedNanos = 0;
        return true;
    }

    private long checkHostTimeout(int sessionGeneration, long now) {
        boolean timedOut = false;
        boolean backlogExpired = false;
        boolean overflowed = false;
        int staleFrames = 0;
        int timedOutEpoch = 0;
        long nextCheckNanos = INTERFACE_REVALIDATE_NANOS;
        synchronized (queueLock) {
            if (!isGameplayActive(sessionGeneration) || !sessionStarted) {
                return INTERFACE_REVALIDATE_NANOS;
            }
            boolean active = hasActiveDataPathLocked();
            backlogExpired = gameplayBacklogExpiredLocked(now);
            overflowed = queueOverflowed;
            long progress = Math.max(lastAcknowledgementProgressNanos, activePathStartedNanos);
            if ((active && now - progress >= ACTIVE_HOST_TIMEOUT_NANOS)
                    || (!active && now - lastIdleResponseNanos >= IDLE_HOST_TIMEOUT_NANOS)
                    || backlogExpired || overflowed) {
                timedOut = true;
                timedOutEpoch = sessionEpoch;
                staleFrames = unacknowledged.size();
                if (diagnostics != null) recordLocked(DiagnosticRecorder.WATCHDOG,
                        now, highestAcknowledged, overflowed ? 3 : backlogExpired ? 2 : active ? 1 : 4,
                        progress, staleFrames, unacknowledged.peekFirst() == null ? 0 : unacknowledged.peekFirst().queuedNanos,
                        hostWindow, 0, 0, 0);
            } else {
                nextCheckNanos = active
                        ? ACTIVE_HOST_TIMEOUT_NANOS - (now - progress)
                        : IDLE_HOST_TIMEOUT_NANOS - (now - lastIdleResponseNanos);
                Frame oldest = unacknowledged.peekFirst();
                if (oldest != null) {
                    nextCheckNanos = Math.min(nextCheckNanos,
                            MAX_GAMEPLAY_BACKLOG_NANOS - (now - oldest.queuedNanos));
                }
            }
        }
        if (timedOut) {
            interruptSession(
                    sessionGeneration,
                    timedOutEpoch,
                    true,
                    null,
                    (overflowed
                            ? "Input queue overflowed; abandoned "
                            : backlogExpired
                            ? "Input backlog expired; dropped "
                            : "Host not responding; dropped ")
                            + staleFrames
                            + " stale frames; restarting authenticated session"
            );
            return INTERFACE_REVALIDATE_NANOS;
        }
        return Math.max(1L, nextCheckNanos);
    }

    private void watchdogLoop(int sessionGeneration) {
        ThreadPriority.raiseWatchdog();
        long lastInterfaceCheck = System.nanoTime();
        while (isGameplayActive(sessionGeneration)) {
            long now = System.nanoTime();
            long timeoutDelay = checkHostTimeout(sessionGeneration, now);
            if (!isGameplayActive(sessionGeneration)) return;
            long interfaceElapsed = now - lastInterfaceCheck;
            if (interfaceElapsed >= INTERFACE_REVALIDATE_NANOS) {
                NetworkBinding current = binding;
                int currentEpoch = sessionEpoch;
                if (current != null && !current.revalidate()) {
                    interruptSession(
                            sessionGeneration,
                            currentEpoch,
                            false,
                            new IOException("Selected network interface changed"),
                            "Authenticated " + shortTransportLabel() + " session lost; restarting"
                    );
                }
                lastInterfaceCheck = now;
                interfaceElapsed = 0;
            }
            long wakeupDeadline = now
                    + Math.min(timeoutDelay, INTERFACE_REVALIDATE_NANOS - interfaceElapsed);
            long remainingNanos = wakeupDeadline - System.nanoTime();
            if (remainingNanos > 0 && isGameplayActive(sessionGeneration)) {
                LockSupport.parkNanos(this, remainingNanos);
                if (Thread.interrupted() && !isGameplayActive(sessionGeneration)) return;
            }
        }
    }

    private void wakeWriter() {
        Thread writer = writerThread;
        if (writer != null) LockSupport.unpark(writer);
    }

    private void notifyWatchdog() {
        Thread watchdog = watchdogThread;
        if (watchdog != null) LockSupport.unpark(watchdog);
    }

    private void pairingLoop(int pairGeneration, PairingListener callback) {
        CredentialStore.Identity identity = null;
        try {
            callback.onPairingStatus("Opening selected " + transportLabel() + " interface");
            NetworkBinding pairBinding = NetworkBinding.open(context, transport);
            if (!installBinding(pairGeneration, pairBinding)) return;
            identity = credentials.loadOrCreate();
            runInitialPairing(pairGeneration, pairBinding, identity, callback);
            if (closeSession(pairGeneration)) callback.onPairingComplete();
        } catch (ComparisonException error) {
            if (closeSession(pairGeneration)) {
                callback.onPairingFailed("Pattern did not match. Press Pair for a new attempt.");
            }
        } catch (Exception error) {
            if (closeSession(pairGeneration)) {
                Log.e(TAG, "Secure pairing failed", error);
                callback.onPairingFailed(safePairingMessage(error));
            }
        } finally {
            if (identity != null) identity.destroy();
        }
    }

    private void runInitialPairing(
            int pairGeneration,
            NetworkBinding pairBinding,
            CredentialStore.Identity identity,
            PairingListener callback
    ) throws Exception {
        long pairingDeadline = System.nanoTime() + PAIRING_TIMEOUT_NANOS;
        byte[] exchangeId = new byte[16];
        byte[] hostPublicKey = new byte[32];
        byte[] handshakeHash = null;
        byte[] phoneRandom = null;
        byte[] phoneCommit = null;
        byte[] hostCommit = null;
        byte[] expectedHostCommit = null;
        int[] expectedPattern = null;
        random.nextBytes(exchangeId);
        try {
        byte[] probe = SecureProtocol.encodePairEnvelope(
                SecureProtocol.PAIR_PROBE,
                exchangeId,
                0,
                transport,
                new byte[0]
        );
        callback.onPairingStatus("Waiting for the host Pair window");
        SecureProtocol.PairEnvelope offer = waitForPairEnvelope(
                pairGeneration,
                pairBinding,
                pairingDeadline,
                pairingDeadline,
                exchangeId,
                SecureProtocol.PAIR_OFFER,
                1,
                probe,
                true
        );

        HandshakeState handshake = new HandshakeState(XX_NAME, HandshakeState.RESPONDER);
        byte[] handshakeBuffer = new byte[SecureProtocol.MAX_DATAGRAM_SIZE];
        byte[] payloadBuffer = new byte[SecureProtocol.MAX_DATAGRAM_SIZE];
        SecureProtocol.Channel pairChannel;
        try {
            handshake.getLocalKeyPair().setPrivateKey(identity.privateKey, 0);
            byte[] prologue = SecureProtocol.prologue(transport, exchangeId);
            handshake.setPrologue(prologue, 0, prologue.length);
            Arrays.fill(prologue, (byte) 0);
            handshake.start();
            int offerPayload = handshake.readMessage(
                    offer.payload,
                    0,
                    offer.payload.length,
                    payloadBuffer,
                    0
            );
            if (offerPayload != 0) throw new IOException("Malformed Noise XX offer");
            int messageTwoLength = handshake.writeMessage(
                    handshakeBuffer,
                    0,
                    null,
                    0,
                    0
            );
            byte[] messageTwo = SecureProtocol.encodePairEnvelope(
                    SecureProtocol.PAIR_CONTINUE,
                    exchangeId,
                    2,
                    transport,
                    Arrays.copyOf(handshakeBuffer, messageTwoLength)
            );
            sendPlainRedundant(pairBinding, messageTwo);
            SecureProtocol.PairEnvelope messageThree = waitForPairEnvelope(
                    pairGeneration,
                    pairBinding,
                    pairingDeadline,
                    System.nanoTime() + HANDSHAKE_TIMEOUT_NANOS,
                    exchangeId,
                    SecureProtocol.PAIR_CONTINUE,
                    3,
                    messageTwo,
                    false
            );
            int messageThreePayload = handshake.readMessage(
                    messageThree.payload,
                    0,
                    messageThree.payload.length,
                    payloadBuffer,
                    0
            );
            if (messageThreePayload != 0 || handshake.getAction() != HandshakeState.SPLIT) {
                throw new IOException("Malformed Noise XX continuation");
            }
            handshake.getRemotePublicKey().getPublicKey(hostPublicKey, 0);
            handshakeHash = handshake.getHandshakeHash().clone();
            pairChannel = new SecureProtocol.Channel(handshake.split(), handshakeHash);
        } finally {
            handshake.destroy();
            Arrays.fill(handshakeBuffer, (byte) 0);
            Arrays.fill(payloadBuffer, (byte) 0);
        }
        if (!installChannel(pairGeneration, pairChannel)) {
            return;
        }

        phoneRandom = new byte[32];
        random.nextBytes(phoneRandom);
        phoneCommit = SecureProtocol.sasCommit(1, handshakeHash, phoneRandom);
        sendRecordRedundant(
                pairBinding,
                pairChannel,
                SecureProtocol.PHONE_SAS_COMMITMENT,
                0,
                0,
                phoneCommit
        );
        SecureProtocol.OpenedRecord hostCommitRecord = waitForPairRecord(
                pairGeneration,
                pairBinding,
                pairChannel,
                pairingDeadline,
                SecureProtocol.HOST_SAS_COMMITMENT,
                SecureProtocol.PHONE_SAS_COMMITMENT,
                phoneCommit
        );
        requirePairRecord(hostCommitRecord, 32);
        hostCommit = hostCommitRecord.payload.clone();
        sendRecordRedundant(
                pairBinding,
                pairChannel,
                SecureProtocol.PHONE_SAS_REVEAL,
                0,
                0,
                phoneRandom
        );
        SecureProtocol.OpenedRecord hostRevealRecord = waitForPairRecord(
                pairGeneration,
                pairBinding,
                pairChannel,
                pairingDeadline,
                SecureProtocol.HOST_SAS_REVEAL,
                SecureProtocol.PHONE_SAS_REVEAL,
                phoneRandom
        );
        requirePairRecord(hostRevealRecord, 32);
        expectedHostCommit = SecureProtocol.sasCommit(
                2,
                handshakeHash,
                hostRevealRecord.payload
        );
        if (!MessageDigestSafe.equals(hostCommit, expectedHostCommit)) {
            sendAuthenticatedAbort(pairBinding, pairChannel, 2);
            throw new ComparisonException();
        }
        expectedPattern = SecureProtocol.sasPattern(SecureProtocol.sasDigest(
                handshakeHash,
                phoneRandom,
                hostRevealRecord.payload
        ));
        Arrays.fill(expectedHostCommit, (byte) 0);
        expectedHostCommit = null;
        callback.onPatternReady();
        callback.onQuality(currentSignalSummary());

        boolean patternConfirmed = false;
        long lastConfirmSend = 0;
        long lastInterfaceCheck = System.nanoTime();
        SendQueue repairs = new SendQueue(MAX_HOST_WINDOW, 32);
        HashSet<Long> qualitySeen = new HashSet<>();
        byte[] incomingBytes = new byte[SecureProtocol.MAX_DATAGRAM_SIZE];
        DatagramPacket incoming = new DatagramPacket(incomingBytes, incomingBytes.length);
        while (isPairingActive(pairGeneration) && System.nanoTime() < pairingDeadline) {
            long now = System.nanoTime();
            if (now - lastInterfaceCheck >= INTERFACE_REVALIDATE_NANOS) {
                requireCurrentPairingBinding(pairBinding);
                lastInterfaceCheck = now;
            }
            Frame repair;
            while ((repair = repairs.next(now, MAX_HOST_WINDOW)) != null) {
                sendQualityReply(pairBinding, pairChannel, repair, true);
                repairs.removeFirst();
                now = System.nanoTime();
            }

            int[] entered = submittedPattern.poll();
            if (entered != null && !patternConfirmed) {
                if (!Arrays.equals(entered, expectedPattern)) {
                    sendAuthenticatedAbort(pairBinding, pairChannel, 2);
                    throw new ComparisonException();
                }
                patternConfirmed = true;
                callback.onPatternMatched();
                sendRecordRedundant(
                        pairBinding,
                        pairChannel,
                        SecureProtocol.PHONE_PAIR_CONFIRM,
                        0,
                        0,
                        new byte[0]
                );
                lastConfirmSend = now;
            }
            if (patternConfirmed && now - lastConfirmSend >= APPLICATION_RETRY_NANOS) {
                sendRecordRedundant(
                        pairBinding,
                        pairChannel,
                        SecureProtocol.PHONE_PAIR_CONFIRM,
                        0,
                        0,
                        new byte[0]
                );
                lastConfirmSend = now;
            }

            pairBinding.socket().setSoTimeout(repairs.isEmpty() ? 4 : 1);
            incoming.setLength(incomingBytes.length);
            try {
                pairBinding.socket().receive(incoming);
            } catch (SocketTimeoutException ignored) {
                continue;
            }
            if (!pairBinding.isPinnedPeer((InetSocketAddress) incoming.getSocketAddress())) {
                continue;
            }
            SecureProtocol.OpenedRecord record;
            try {
                record = pairChannel.open(incomingBytes, incoming.getLength());
            } catch (SecureProtocol.AuthenticationException
                     | SecureProtocol.ReplayException ignored) {
                continue;
            } catch (SecureProtocol.ProtocolException ignored) {
                continue;
            }
            if (record.header.sessionId != 0) {
                throw new IOException("Pairing record used a gameplay session");
            }
            if (record.header.messageType == SecureProtocol.HOST_QUALITY_PROBE) {
                if (transport != SecureProtocol.TransportKind.WIFI
                        || record.payload.length != 8
                        || (record.header.flags & ~SecureProtocol.QUALITY_REPAIR_ONLY) != 0) {
                    throw new IOException("Malformed authenticated quality probe");
                }
                long received = System.nanoTime();
                if (!qualitySeen.add(record.header.logicalId)) continue;
                long hostSend = ByteBuffer.wrap(record.payload)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .getLong();
                boolean repairOnly = (record.header.flags & SecureProtocol.QUALITY_REPAIR_ONLY) != 0;
                Frame quality = repairOnly ? repairs.add(record.header.logicalId, 32, received)
                        : new Frame(32);
                if (quality == null) throw new IOException("Quality probe queue overflowed");
                quality.sequence = record.header.logicalId;
                quality.writer.putLong(0, hostSend);
                quality.writer.putLong(8, received);
                if (repairOnly) {
                    quality.sendCount = INITIAL_SEND_COPIES;
                    quality.lastSentNanos = received;
                } else {
                    sendQualityReply(pairBinding, pairChannel, quality, false);
                }
            } else if (record.header.messageType == SecureProtocol.HOST_PAIR_COMPLETE) {
                requirePairRecord(record, 0);
                if (!patternConfirmed) {
                    throw new IOException("Host completed pairing before phone confirmation");
                }
                credentials.savePairedHost(hostPublicKey);
                callback.onQuality(currentSignalSummary());
                return;
            } else if (record.header.messageType == SecureProtocol.HOST_AUTH_ABORT) {
                throw new IOException("Host cancelled pairing");
            } else if (record.header.messageType == SecureProtocol.HOST_SAS_REVEAL) {
                requirePairRecord(record, 32);
            } else {
                throw new IOException("Unexpected authenticated pairing record");
            }
        }
        sendAuthenticatedAbort(pairBinding, pairChannel, 3);
        throw new IOException("Pairing window expired");
        } finally {
            zeroPairingSecrets(
                    exchangeId,
                    hostPublicKey,
                    handshakeHash,
                    phoneRandom,
                    phoneCommit,
                    hostCommit,
                    expectedHostCommit,
                    expectedPattern
            );
        }
    }

    private SecureProtocol.PairEnvelope waitForPairEnvelope(
            int pairGeneration,
            NetworkBinding pairBinding,
            long pairingDeadline,
            long stepDeadline,
            byte[] exchangeId,
            int expectedKind,
            long expectedStep,
            byte[] retry,
            boolean discovery
    ) throws Exception {
        long deadline = Math.min(pairingDeadline, stepDeadline);
        long nextSend = 0;
        long lastInterfaceCheck = System.nanoTime();
        byte[] bytes = new byte[SecureProtocol.MAX_DATAGRAM_SIZE];
        DatagramPacket incoming = new DatagramPacket(bytes, bytes.length);
        while (isPairingActive(pairGeneration) && System.nanoTime() < deadline) {
            long now = System.nanoTime();
            if (now - lastInterfaceCheck >= INTERFACE_REVALIDATE_NANOS) {
                requireCurrentPairingBinding(pairBinding);
                lastInterfaceCheck = now;
            }
            if (now >= nextSend) {
                if (discovery) pairBinding.sendDiscovery(retry);
                else sendPlainRedundant(pairBinding, retry);
                nextSend = now + DISCOVERY_INTERVAL_NANOS;
            }
            incoming.setLength(bytes.length);
            try {
                pairBinding.socket().receive(incoming);
            } catch (SocketTimeoutException ignored) {
                continue;
            }
            InetSocketAddress source = (InetSocketAddress) incoming.getSocketAddress();
            SecureProtocol.PairEnvelope envelope;
            try {
                envelope = SecureProtocol.decodePairEnvelope(bytes, incoming.getLength());
            } catch (SecureProtocol.ProtocolException ignored) {
                continue;
            }
            if (envelope.transport != transport
                    || !Arrays.equals(envelope.exchangeId, exchangeId)) {
                continue;
            }
            if (discovery) {
                if (envelope.kind != expectedKind || envelope.step != expectedStep
                        || !pairBinding.acceptAndPin(source)) {
                    continue;
                }
            } else if (!pairBinding.isPinnedPeer(source)) {
                continue;
            }
            if (envelope.kind == SecureProtocol.PAIR_ABORT) {
                throw new IOException("Host cancelled pairing");
            }
            if (envelope.kind == expectedKind && envelope.step == expectedStep) {
                return envelope;
            }
        }
        throw new IOException("Noise pairing handshake timed out");
    }

    private SecureProtocol.OpenedRecord waitForPairRecord(
            int pairGeneration,
            NetworkBinding pairBinding,
            SecureProtocol.Channel pairChannel,
            long deadline,
            int expectedType,
            int retryType,
            byte[] retryPayload
    ) throws Exception {
        long nextRetry = System.nanoTime() + APPLICATION_RETRY_NANOS;
        long lastInterfaceCheck = System.nanoTime();
        byte[] bytes = new byte[SecureProtocol.MAX_DATAGRAM_SIZE];
        DatagramPacket incoming = new DatagramPacket(bytes, bytes.length);
        while (isPairingActive(pairGeneration) && System.nanoTime() < deadline) {
            long now = System.nanoTime();
            if (now - lastInterfaceCheck >= INTERFACE_REVALIDATE_NANOS) {
                requireCurrentPairingBinding(pairBinding);
                lastInterfaceCheck = now;
            }
            if (now >= nextRetry) {
                sendRecordRedundant(
                        pairBinding,
                        pairChannel,
                        retryType,
                        0,
                        0,
                        retryPayload
                );
                nextRetry = now + APPLICATION_RETRY_NANOS;
            }
            incoming.setLength(bytes.length);
            try {
                pairBinding.socket().receive(incoming);
            } catch (SocketTimeoutException ignored) {
                continue;
            }
            if (!pairBinding.isPinnedPeer((InetSocketAddress) incoming.getSocketAddress())) {
                continue;
            }
            SecureProtocol.OpenedRecord record;
            try {
                record = pairChannel.open(bytes, incoming.getLength());
            } catch (SecureProtocol.AuthenticationException
                     | SecureProtocol.ReplayException ignored) {
                continue;
            } catch (SecureProtocol.ProtocolException ignored) {
                continue;
            }
            if (record.header.messageType == SecureProtocol.HOST_AUTH_ABORT) {
                throw new IOException("Host cancelled pairing");
            }
            if (record.header.messageType == expectedType) return record;
        }
        throw new IOException("Authenticated pairing step timed out");
    }

    private static void requireCurrentPairingBinding(NetworkBinding pairBinding)
            throws IOException {
        if (!pairBinding.revalidate()) {
            throw new IOException("Selected network interface changed during pairing");
        }
    }

    private void sendQualityReply(
            NetworkBinding pairBinding,
            SecureProtocol.Channel pairChannel,
            Frame quality,
            boolean repairOnly
    ) throws Exception {
        SignalInfo signal = currentSignal();
        byte[] payload = quality.payload;
        ByteBuffer reply = quality.writer;
        reply.position(24);
        reply.put((byte) (repairOnly ? 1 : 0));
        reply.put((byte) signal.level);
        reply.putShort((short) signal.rssi);
        reply.putInt(signal.frequency);
        for (int copy = 0; copy < (repairOnly ? 1 : INITIAL_SEND_COPIES); copy++) {
            reply.putLong(16, System.nanoTime());
            byte[] encrypted = pairChannel.seal(
                    SecureProtocol.PHONE_QUALITY_REPLY,
                    0,
                    quality.sequence,
                    0,
                    payload
            );
            pairBinding.sendToPeer(encrypted);
        }
        Arrays.fill(payload, (byte) 0);
    }

    private static void requirePairRecord(SecureProtocol.OpenedRecord record, int payloadLength)
            throws IOException {
        if (record.header.sessionId != 0
                || record.header.logicalId != 0
                || record.header.flags != 0
                || record.payload.length != payloadLength) {
            throw new IOException("Malformed authenticated pairing control");
        }
    }

    private void sendPlainRedundant(NetworkBinding pairBinding, byte[] bytes)
            throws IOException {
        pairBinding.sendToPeer(bytes);
        pairBinding.sendToPeer(bytes);
    }

    private void sendRecordRedundant(
            NetworkBinding pairBinding,
            SecureProtocol.Channel pairChannel,
            int messageType,
            long logicalId,
            long flags,
            byte[] payload
    ) throws Exception {
        for (int copy = 0; copy < INITIAL_SEND_COPIES; copy++) {
            pairBinding.sendToPeer(pairChannel.seal(
                    messageType,
                    0,
                    logicalId,
                    flags,
                    payload
            ));
        }
    }

    private void sendAuthenticatedAbort(
            NetworkBinding pairBinding,
            SecureProtocol.Channel pairChannel,
            int reason
    ) {
        byte[] payload = ByteBuffer.allocate(2)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) reason)
                .array();
        try {
            sendRecordRedundant(
                    pairBinding,
                    pairChannel,
                    SecureProtocol.PHONE_AUTH_ABORT,
                    0,
                    0,
                    payload
            );
        } catch (Exception ignored) {
            // The socket may already be gone; cleanup remains the boundary.
        } finally {
            Arrays.fill(payload, (byte) 0);
        }
    }

    private boolean installBinding(int expectedGeneration, NetworkBinding next) {
        synchronized (lifecycleLock) {
            if (!isActive(expectedGeneration)) {
                next.close();
                return false;
            }
            binding = next;
            return true;
        }
    }

    private boolean installChannel(int expectedGeneration, SecureProtocol.Channel next) {
        synchronized (lifecycleLock) {
            if (!isActive(expectedGeneration)) {
                next.close();
                return false;
            }
            channel = next;
        }
        wakeWriter();
        return true;
    }

    private boolean installChannel(
            int expectedGeneration,
            int expectedEpoch,
            SecureProtocol.Channel next
    ) {
        synchronized (lifecycleLock) {
            if (!isGameplayActive(expectedGeneration) || sessionEpoch != expectedEpoch) {
                next.close();
                return false;
            }
            channel = next;
        }
        wakeWriter();
        return true;
    }

    /**
     * Ends only the current authenticated gameplay session while keeping the
     * transport threads and Wi-Fi low-latency lock alive for immediate fresh IK.
     */
    private boolean interruptSession(
            int expectedGeneration,
            int expectedEpoch,
            boolean sendPhoneAbort,
            Exception failure,
            String statusMessage
    ) {
        NetworkBinding currentBinding;
        SecureProtocol.Channel previousChannel;
        synchronized (lifecycleLock) {
            if (!isGameplayActive(expectedGeneration) || sessionEpoch != expectedEpoch) {
                return false;
            }
            sessionEpoch++;
            currentBinding = binding;
            previousChannel = channel;
            channel = null;
            synchronized (queueLock) {
                if (diagnostics != null) {
                    recordLocked(DiagnosticRecorder.BOUNDARY, System.nanoTime(),
                            highestAcknowledged, 1, unacknowledged.size(),
                            failure == null ? 0 : failure instanceof SocketTimeoutException ? 1
                                    : failure instanceof IOException ? 2 : 3, 0, 0, 0, 0, 0);
                }
                resetSessionStateLocked();
            }
        }
        wakeWriter();
        notifyWatchdog();
        if (previousChannel != null) {
            if (sendPhoneAbort && currentBinding != null) {
                sendAuthenticatedAbort(currentBinding, previousChannel, 1);
            }
            previousChannel.close();
        }
        // Unblock controlThread's receive() immediately without releasing WifiLock.
        if (currentBinding != null) currentBinding.closeSocketOnly();
        listener.onConnectionChanged(false, statusMessage);
        return true;
    }

    private void failGameplay(int sessionGeneration, Exception error) {
        if (!closeInternal(sessionGeneration, true, error)) return;
        listener.onConnectionChanged(false, "Authenticated "
                + shortTransportLabel()
                + " session lost; restarting");
    }

    private String shortTransportLabel() {
        return transport == SecureProtocol.TransportKind.WIFI ? "Wi-Fi" : "USB";
    }

    private boolean isActive(int expectedGeneration) {
        return generation == expectedGeneration && (running || pairing);
    }

    private boolean isGameplayActive(int expectedGeneration) {
        return running && generation == expectedGeneration;
    }

    private boolean isPairingActive(int expectedGeneration) {
        return pairing && generation == expectedGeneration;
    }

    private boolean closeSession(int expectedGeneration) {
        return closeInternal(expectedGeneration, true);
    }

    @Override
    public void close() {
        closeInternal(0, false);
        forgetRememberedIdentity();
        if (diagnostics != null) diagnostics.stop();
    }

    private CredentialStore.Identity rememberedIdentity(int sessionGeneration)
            throws CredentialStore.CredentialException {
        synchronized (identityLock) {
            if (!isGameplayActive(sessionGeneration)) return null;
            if (rememberedIdentity != null) return rememberedIdentity.copy();
        }
        CredentialStore.Identity loaded = credentials.load();
        if (loaded == null) return null;
        synchronized (identityLock) {
            if (!isGameplayActive(sessionGeneration)) {
                loaded.destroy();
                return null;
            }
            if (rememberedIdentity == null) {
                rememberedIdentity = loaded;
            } else {
                loaded.destroy();
            }
            return rememberedIdentity.copy();
        }
    }

    private void forgetRememberedIdentity() {
        synchronized (identityLock) {
            if (rememberedIdentity != null) rememberedIdentity.destroy();
            rememberedIdentity = null;
        }
        destroyPreparedIk();
        lastHost = null;
    }

    private String transportLabel() {
        return transport == SecureProtocol.TransportKind.WIFI ? "Wi-Fi / local network" : "USB tethering";
    }

    static long nextRememberedRetry(long currentNanos) {
        return nextRememberedRetry(currentNanos, false);
    }

    static long nextRememberedRetry(long currentNanos, boolean withinActiveRecovery) {
        long cap = withinActiveRecovery ? ACTIVE_RECOVERY_RETRY_CAP_NANOS : DISCOVERY_INTERVAL_NANOS;
        return Math.min(cap, currentNanos * 2);
    }

    private boolean closeInternal(int expectedGeneration, boolean requireMatch) {
        return closeInternal(expectedGeneration, requireMatch, null);
    }

    private boolean closeInternal(int expectedGeneration, boolean requireMatch, Exception failure) {
        Thread previousControl;
        Thread previousWriter;
        Thread previousWatchdog;
        Thread previousPairing;
        NetworkBinding previousBinding;
        SecureProtocol.Channel previousChannel;
        synchronized (lifecycleLock) {
            if (requireMatch && !isActive(expectedGeneration)) return false;
            running = false;
            pairing = false;
            generation++;
            sessionEpoch++;
            previousControl = controlThread;
            previousWriter = writerThread;
            previousWatchdog = watchdogThread;
            previousPairing = pairingThread;
            previousBinding = binding;
            previousChannel = channel;
            controlThread = null;
            writerThread = null;
            watchdogThread = null;
            pairingThread = null;
            binding = null;
            channel = null;
            synchronized (queueLock) {
                if (diagnostics != null && (previousWriter != null || previousControl != null)) {
                    recordLocked(DiagnosticRecorder.BOUNDARY, System.nanoTime(),
                            highestAcknowledged, requireMatch ? 1 : 0, unacknowledged.size(),
                            failure == null ? 0 : failure instanceof SocketTimeoutException ? 1
                                    : failure instanceof IOException ? 2 : 3, 0, 0, 0, 0, 0);
                }
                resetSessionStateLocked();
            }
        }
        destroyPreparedIk();
        interrupt(previousWatchdog);
        LockSupport.unpark(previousWriter);
        LockSupport.unpark(previousWatchdog);
        // The thread closing its own session still has callbacks to run, so it
        // is never interrupted, including from the cleanup worker below.
        Thread closer = Thread.currentThread();
        Thread control = previousControl == closer ? null : previousControl;
        Thread writer = previousWriter == closer ? null : previousWriter;
        Thread pairingWorker = previousPairing == closer ? null : previousPairing;
        // Stop or pairing cancel can originate on Android's UI thread. Send the
        // authenticated boundary on a short-lived cleanup worker, then destroy
        // both directions and wake any channel-blocked receiver.
        if (previousChannel != null && previousBinding != null) {
            Thread cleanup = new Thread(() -> {
                try {
                    // Interrupting a thread blocked in DatagramChannel I/O closes
                    // the channel, so the abort must leave before any interrupt.
                    sendAuthenticatedAbort(previousBinding, previousChannel, 1);
                } finally {
                    previousBinding.close();
                    previousChannel.close();
                    interrupt(control);
                    interrupt(writer);
                    interrupt(pairingWorker);
                    LockSupport.unpark(control);
                    LockSupport.unpark(writer);
                    LockSupport.unpark(pairingWorker);
                }
            }, "Secure stop");
            cleanup.setDaemon(true);
            cleanup.start();
        } else {
            if (previousBinding != null) previousBinding.close();
            if (previousChannel != null) previousChannel.close();
            interrupt(control);
            interrupt(writer);
            interrupt(pairingWorker);
            LockSupport.unpark(control);
            LockSupport.unpark(writer);
            LockSupport.unpark(pairingWorker);
        }
        return true;
    }

    private static void interrupt(Thread thread) {
        if (thread != null && thread != Thread.currentThread()) thread.interrupt();
    }

    private void resetSessionStateLocked() {
        clearUnacknowledgedLocked();
        sessionStarted = false;
        hostWindow = DEFAULT_HOST_WINDOW;
        hostLaneCount = 6;
        sessionId = 0;
        nextSequence = 0;
        highestAcknowledged = SecureProtocol.NO_ACK;
        lastPingNanos = 0;
        nextPingId = 0;
        lastPongId = SecureProtocol.NO_ACK;
        lastIdleResponseNanos = 0;
        lastHostSendNanos = 0;
        lastControlReceiveNanos = 0;
        lastAcknowledgementProgressNanos = 0;
        activePathStartedNanos = 0;
        activeContactCount = retained.activeCount();
        queueOverflowed = false;
        clearUnacknowledgedLocked();
    }

    private boolean hasGameplayPendingLocked() {
        Frame newest = unacknowledged.peekLast();
        return newest != null && newest.sequence > 0;
    }

    private boolean hasActiveDataPathLocked() {
        return activeContactCount > 0 || hasGameplayPendingLocked();
    }

    private boolean updateActivePathStateLocked(boolean wasActive, long nowNanos) {
        boolean active = hasActiveDataPathLocked();
        if (!wasActive && active) {
            activePathStartedNanos = nowNanos;
            return true;
        } else if (!active) {
            activePathStartedNanos = 0;
        }
        return false;
    }

    private boolean gameplayBacklogExpiredLocked(long nowNanos) {
        Frame oldest = unacknowledged.peekFirst();
        return oldest != null && gameplayBacklogExpired(oldest.queuedNanos, nowNanos);
    }

    static boolean gameplayBacklogExpired(long queuedNanos, long nowNanos) {
        return nowNanos - queuedNanos >= MAX_GAMEPLAY_BACKLOG_NANOS;
    }

    /** A writer parked on the longest repair timer may otherwise oversleep the next heartbeat. */
    static boolean holdDeadlinePrecedesRepair(long heartbeatRemainingNanos) {
        return heartbeatRemainingNanos <= SendQueue.HEARTBEAT_REPAIR_NANOS;
    }

    private void clearUnacknowledgedLocked() {
        if (diagnostics != null) {
            long now = System.nanoTime();
            for (; !unacknowledged.isEmpty(); unacknowledged.removeFirst()) {
                recordFrameLocked(DiagnosticRecorder.DISCARDED, now,
                        unacknowledged.peekFirst(), highestAcknowledged);
            }
        }
        unacknowledged.clear();
    }

    private static long diagnosticFlags(int action, int frameFlags) {
        boolean start = (frameFlags & TouchSample.FRAME_FLAG_SESSION_START) != 0;
        boolean historical = (frameFlags & TouchSample.FRAME_FLAG_HISTORICAL) != 0;
        return (start ? 8 : action == TouchSample.ACTION_HEARTBEAT ? 4 : 1) | (historical ? 2 : 0);
    }

    private static long diagnosticFlags(Frame frame) {
        return diagnosticFlags(Byte.toUnsignedInt(frame.payload[SecureProtocol.FRAME_ACTION_OFFSET]),
                Byte.toUnsignedInt(frame.payload[SecureProtocol.FRAME_FLAGS_OFFSET]));
    }

    private void diagnosticAckLocked(long sequence, long now, int progress, long hostSend) {
        if (diagnostics == null) return;
        Frame oldest = unacknowledged.peekFirst();
        recordLocked(DiagnosticRecorder.ACK, now, sequence, progress,
                Math.max(lastAcknowledgementProgressNanos, activePathStartedNanos), unacknowledged.size(), oldest == null ? 0 : oldest.queuedNanos,
                hostWindow, hostSend, 0, 0);
    }

    private Runnable traced(Runnable work) {
        return diagnostics == null ? work : diagnostics.producer(work);
    }

    /** Queue-domain record; callers hold queueLock and have checked diagnostics. */
    private void recordLocked(int kind, long at, long sequence, long a, long b, long c,
                              long d, long e, long f, long g, long h) {
        diagnostics.recorder.queue.offer(kind, at, sessionId, sequence, a, b, c, d, e, f, g, h);
    }

    private void recordFrameLocked(int kind, long at, Frame frame, long acknowledged) {
        recordLocked(kind, at, frame.sequence, frame.queuedNanos, frame.writer.getLong(0),
                frame.writer.getLong(8), diagnosticFlags(frame), frame.firstSelectedNanos,
                frame.sendAttempts, unacknowledged.size(), acknowledged);
    }

    private long nextSessionId() {
        long candidate;
        do {
            candidate = random.nextLong();
        } while (candidate == 0);
        return candidate;
    }

    private SignalInfo currentSignal() {
        if (transport != SecureProtocol.TransportKind.WIFI || wifiManager == null) {
            return SignalInfo.UNAVAILABLE;
        }
        try {
            WifiInfo info = wifiManager.getConnectionInfo();
            if (info == null) return SignalInfo.UNAVAILABLE;
            int rssi = info.getRssi();
            int frequency = info.getFrequency();
            if (rssi > 0 || rssi <= -127) rssi = Short.MIN_VALUE;
            if (frequency < 0) frequency = 0;
            int level = rssi == Short.MIN_VALUE
                    ? -1
                    : WifiManager.calculateSignalLevel(rssi, 5);
            return new SignalInfo(level, rssi, frequency);
        } catch (RuntimeException ignored) {
            return SignalInfo.UNAVAILABLE;
        }
    }

    private String currentSignalSummary() {
        SignalInfo signal = currentSignal();
        if (signal.level < 0) {
            return transport == SecureProtocol.TransportKind.WIFI
                    ? "Wi-Fi signal unavailable; path timing still measured by the host"
                    : "USB selected; Wi-Fi signal measurement does not apply";
        }
        return signal.frequency + " MHz " + wifiBand(signal.frequency)
                + "; " + signal.rssi + " dBm; level " + signal.level + "/4"
                + " (active link; multi-link Wi-Fi may expose one link; "
                + "signal is diagnostic, not an authentication gate)";
    }

    private static String wifiBand(int frequency) {
        if (frequency >= 2_400 && frequency <= 2_500) return "2.4 GHz";
        if (frequency >= 4_900 && frequency <= 5_900) return "5 GHz";
        if (frequency >= 5_925 && frequency <= 7_125) return "6 GHz";
        return "unknown band";
    }

    private static String safePairingMessage(Exception error) {
        String message = error.getMessage();
        return message == null || message.trim().isEmpty()
                ? "Pairing failed. Press Pair for a fresh attempt."
                : message;
    }

    private static int clampFixed(float value) {
        int fixed = Math.round(value * 10_000f);
        return Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, fixed));
    }

    private static int normalizeUnsigned(float value) {
        float clamped = Math.max(0f, Math.min(1f, value));
        return Math.round(clamped * 65_535f);
    }

    private static void zeroPairingSecrets(
            byte[] exchangeId,
            byte[] hostPublicKey,
            byte[] handshakeHash,
            byte[] phoneRandom,
            byte[] phoneCommit,
            byte[] hostCommit,
            byte[] expectedHostCommit,
            int[] pattern
    ) {
        zero(exchangeId);
        zero(hostPublicKey);
        zero(handshakeHash);
        zero(phoneRandom);
        zero(phoneCommit);
        zero(hostCommit);
        zero(expectedHostCommit);
        if (pattern != null) Arrays.fill(pattern, 0);
    }

    private static void zero(byte[] bytes) {
        if (bytes != null) Arrays.fill(bytes, (byte) 0);
    }

    /** One complete simultaneous contact snapshot, copied without allocating. */
    private static final class ContactSnapshot {
        static final ContactSnapshot NONE = new ContactSnapshot();

        final int[] pointerIds = new int[TouchSample.MAX_CONTACTS];
        final float[] x = new float[TouchSample.MAX_CONTACTS];
        final float[] y = new float[TouchSample.MAX_CONTACTS];
        final float[] pressure = new float[TouchSample.MAX_CONTACTS];
        final float[] touchMajor = new float[TouchSample.MAX_CONTACTS];
        final boolean[] touching = new boolean[TouchSample.MAX_CONTACTS];
        int count;

        void copyFrom(int contactCount, int[] pointerIds, float[] x, float[] y, int offset,
                      float[] pressure, float[] touchMajor, boolean[] touching) {
            count = contactCount;
            if (contactCount == 0) return;
            System.arraycopy(pointerIds, 0, this.pointerIds, 0, contactCount);
            System.arraycopy(x, offset, this.x, 0, contactCount);
            System.arraycopy(y, offset, this.y, 0, contactCount);
            System.arraycopy(pressure, offset, this.pressure, 0, contactCount);
            System.arraycopy(touchMajor, offset, this.touchMajor, 0, contactCount);
            if (touching == null) Arrays.fill(this.touching, 0, contactCount, true);
            else System.arraycopy(touching, 0, this.touching, 0, contactCount);
        }

        int activeCount() {
            int active = 0;
            for (int index = 0; index < count; index++) {
                if (touching[index]) active++;
            }
            return active;
        }
    }

    private static final class SignalInfo {
        static final SignalInfo UNAVAILABLE = new SignalInfo(-1, Short.MIN_VALUE, 0);
        final int level;
        final int rssi;
        final int frequency;

        SignalInfo(int level, int rssi, int frequency) {
            this.level = level;
            this.rssi = rssi;
            this.frequency = frequency;
        }
    }

    private static final class ComparisonException extends Exception {
        private static final long serialVersionUID = 1L;
    }

    private static final class HostAbortException extends Exception {
        private static final long serialVersionUID = 1L;
    }

    /** Constant-time byte-array comparison without depending on API-level JCA additions. */
    private static final class MessageDigestSafe {
        private MessageDigestSafe() {
        }

        static boolean equals(byte[] first, byte[] second) {
            if (first == null || second == null || first.length != second.length) return false;
            int difference = 0;
            for (int index = 0; index < first.length; index++) {
                difference |= first[index] ^ second[index];
            }
            return difference == 0;
        }
    }
}
