package dev.holodori.trackpad;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import org.junit.Test;

import java.lang.reflect.Proxy;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;

public final class SecureTransportTest {
    @Test
    public void gameplayBacklogExpiresAtSixtyFourMilliseconds() {
        long queued = 1_000_000_000L;
        assertFalse(SecureTransport.gameplayBacklogExpired(queued, queued + 63_999_999L));
        assertTrue(SecureTransport.gameplayBacklogExpired(queued, queued + 64_000_000L));
    }

    @Test
    public void rememberedIkRetryStartsFastAndBacksOffToDiscoveryPace() {
        long[] expected = {8_000_000L, 16_000_000L, 32_000_000L, 64_000_000L,
                100_000_000L, 100_000_000L};
        long interval = 4_000_000L;
        for (long next : expected) {
            interval = SecureTransport.nextRememberedRetry(interval);
            assertEquals(next, interval);
        }
    }

    @Test
    public void activeRecoveryIkRetryCapsAt32MsBeforeRelaxingToDiscoveryPace() {
        long[] expectedActive = {8_000_000L, 16_000_000L, 32_000_000L, 32_000_000L};
        long interval = 4_000_000L;
        for (long next : expectedActive) {
            interval = SecureTransport.nextRememberedRetry(interval, true);
            assertEquals(next, interval);
        }
        interval = SecureTransport.nextRememberedRetry(interval, false);
        assertEquals(64_000_000L, interval);
        interval = SecureTransport.nextRememberedRetry(interval, false);
        assertEquals(100_000_000L, interval);
    }

    @Test
    public void ackAfterAHeartbeatRepairWakesTheWriterForTheNextHeartbeat() {
        SendQueue queue = new SendQueue(4, 64);
        HoldHeartbeat heartbeat = new HoldHeartbeat();
        long sent = 1_000_000_000L;
        queue.add(1, 8, sent).singleCopy = true;
        assertNotNull(queue.next(sent, 4));
        heartbeat.onFirstSend(sent, 1);
        long repaired = sent + SendQueue.HEARTBEAT_REPAIR_NANOS;
        assertNotNull(queue.next(repaired, 4));
        long repairedSecond = repaired + SendQueue.HEARTBEAT_REPAIR_NANOS;
        assertNotNull(queue.next(repairedSecond, 4));
        long parkedUntil = repairedSecond + queue.nanosUntilSend(repairedSecond, 4);

        long acknowledged = repairedSecond + 500_000L;
        long remaining = heartbeat.remainingNanos(acknowledged);
        assertTrue("the parked writer would oversleep", acknowledged + remaining < parkedUntil);
        assertTrue(SecureTransport.holdDeadlinePrecedesRepair(remaining));
        // An ordinary fast ACK still leaves the writer asleep.
        assertFalse(SecureTransport.holdDeadlinePrecedesRepair(
                heartbeat.remainingNanos(sent + 1_000_000L)));
    }

    @Test
    public void wifiIdlePingUsesEightyMsAndAnchorsToRecentAckProgress() {
        assertEquals(80_000_000L,
                SecureTransport.idlePingIntervalNanos(SecureProtocol.TransportKind.WIFI));
        assertEquals(500_000_000L,
                SecureTransport.idlePingIntervalNanos(SecureProtocol.TransportKind.USB));
        assertEquals(1,
                SecureTransport.idlePingCopies(SecureProtocol.TransportKind.WIFI));
        assertEquals(2,
                SecureTransport.idlePingCopies(SecureProtocol.TransportKind.USB));

        long ackAt = 10_000_000_000L;
        // Right after session-start CANCEL or ACTION_UP commits, do not emit an immediate ping.
        assertEquals(80_000_000L, SecureTransport.idlePingRemainingNanos(
                SecureProtocol.TransportKind.WIFI, 0L, ackAt, ackAt));
        assertEquals(1L, SecureTransport.idlePingRemainingNanos(
                SecureProtocol.TransportKind.WIFI, 0L, ackAt, ackAt + 79_999_999L));
        assertEquals(0L, SecureTransport.idlePingRemainingNanos(
                SecureProtocol.TransportKind.WIFI, 0L, ackAt, ackAt + 80_000_000L));

        // Lifting a finger after an old idle ping anchors to the newer ACK, not the old ping.
        long oldPing = ackAt - 1_000_000_000L;
        assertEquals(75_000_000L, SecureTransport.idlePingRemainingNanos(
                SecureProtocol.TransportKind.WIFI, oldPing, ackAt, ackAt + 5_000_000L));

        // While idle (even if the host stops answering), subsequent pings pace from lastPingNanos.
        long firstPing = ackAt + 80_000_000L;
        assertEquals(50_000_000L, SecureTransport.idlePingRemainingNanos(
                SecureProtocol.TransportKind.WIFI, firstPing, ackAt, firstPing + 30_000_000L));
        assertEquals(0L, SecureTransport.idlePingRemainingNanos(
                SecureProtocol.TransportKind.WIFI, firstPing, ackAt, firstPing + 80_000_000L));

        // USB retains its 500 ms idle ping interval and ACK-progress anchor.
        assertEquals(500_000_000L, SecureTransport.idlePingRemainingNanos(
                SecureProtocol.TransportKind.USB, oldPing, ackAt, ackAt));
        assertEquals(0L, SecureTransport.idlePingRemainingNanos(
                SecureProtocol.TransportKind.USB, oldPing, ackAt, ackAt + 500_000_000L));
    }

    @Test
    public void stopSendsBothAbortsBeforeWakingAConnectedReceiver() throws Exception {
        assertStopSendsAborts(true);
    }

    @Test
    public void stopSendsBothAbortsBeforeWakingAnUnconnectedReceiver() throws Exception {
        assertStopSendsAborts(false);
    }

    @Test
    public void cancelPairingSendsBothAbortsBeforeWakingBlockedPairingReceiver() throws Exception {
        byte[] phoneKey = new byte[32];
        byte[] hostKey = new byte[32];
        Arrays.fill(phoneKey, (byte) 0x31);
        Arrays.fill(hostKey, (byte) 0x53);
        try (DatagramSocket host = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            host.setSoTimeout(2_000);
            NetworkBinding binding = NetworkBindingTest.pinnedLoopback(host, true);
            Thread pairingWorker = new Thread(() -> {
                byte[] buf = new byte[SecureProtocol.MAX_DATAGRAM_SIZE];
                try {
                    binding.socket().receive(new DatagramPacket(buf, buf.length));
                } catch (Exception expected) {
                    // Cancel closes the binding after sending authenticated aborts.
                }
            });
            SecureTransport transport = new SecureTransport(
                    new FakeContext(), new SilentListener(), SecureProtocol.TransportKind.USB);
            NetworkBindingTest.set(transport, "pairing", true);
            NetworkBindingTest.set(transport, "binding", binding);
            NetworkBindingTest.set(transport, "channel",
                    new SecureProtocol.Channel(phoneKey, hostKey, 9L));
            NetworkBindingTest.set(transport, "pairingThread", pairingWorker);
            pairingWorker.start();
            Thread.sleep(50);

            transport.cancelPairing();

            FastChaChaPoly opener = new FastChaChaPoly();
            opener.initializeKey(phoneKey, 0);
            for (long packetNumber = 0; packetNumber < 2; packetNumber++) {
                DatagramPacket abort = NetworkBindingTest.receive(host);
                byte[] record = abort.getData();
                byte[] reason = new byte[2];
                assertEquals(SecureProtocol.PHONE_AUTH_ABORT, record[5]);
                assertTrue(opener.decryptWithAd(packetNumber, record, 0,
                        SecureProtocol.RECORD_HEADER_SIZE, record, SecureProtocol.RECORD_HEADER_SIZE,
                        abort.getLength() - SecureProtocol.RECORD_HEADER_SIZE, reason, 0));
                assertEquals(1, reason[0]);
            }
            pairingWorker.join(2_000);
            assertFalse("Cancel pairing must wake the blocked pairing receiver",
                    pairingWorker.isAlive());
        }
    }

    private static void assertStopSendsAborts(boolean connect) throws Exception {
        byte[] phoneKey = new byte[32];
        byte[] hostKey = new byte[32];
        Arrays.fill(phoneKey, (byte) 0x21);
        Arrays.fill(hostKey, (byte) 0x43);
        try (DatagramSocket host = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            host.setSoTimeout(2_000);
            NetworkBinding binding = NetworkBindingTest.pinnedLoopback(host, connect);
            Thread control = new Thread(() -> {
                try {
                    NetworkBindingTest.receiveOnce(binding);
                } catch (Exception expected) {
                    // Stop closes the channel under this receive.
                }
            });
            Thread writer = new Thread(() -> {
                while (!Thread.currentThread().isInterrupted()) LockSupport.park();
            });
            SecureTransport transport = new SecureTransport(
                    new FakeContext(), new SilentListener(), SecureProtocol.TransportKind.USB);
            NetworkBindingTest.set(transport, "running", true);
            NetworkBindingTest.set(transport, "binding", binding);
            NetworkBindingTest.set(transport, "channel",
                    new SecureProtocol.Channel(phoneKey, hostKey, 7L));
            NetworkBindingTest.set(transport, "controlThread", control);
            NetworkBindingTest.set(transport, "writerThread", writer);
            control.start();
            writer.start();
            Thread.sleep(50);

            transport.close();

            FastChaChaPoly opener = new FastChaChaPoly();
            opener.initializeKey(phoneKey, 0);
            for (long packetNumber = 0; packetNumber < 2; packetNumber++) {
                DatagramPacket abort = NetworkBindingTest.receive(host);
                byte[] record = abort.getData();
                byte[] reason = new byte[2];
                assertEquals(SecureProtocol.PHONE_AUTH_ABORT, record[5]);
                assertTrue(opener.decryptWithAd(packetNumber, record, 0,
                        SecureProtocol.RECORD_HEADER_SIZE, record, SecureProtocol.RECORD_HEADER_SIZE,
                        abort.getLength() - SecureProtocol.RECORD_HEADER_SIZE, reason, 0));
                assertEquals(1, reason[0]);
            }
            control.join(2_000);
            writer.join(2_000);
            assertFalse("Stop must still wake the receiver", control.isAlive());
            assertFalse("Stop must still wake the writer", writer.isAlive());
        }
    }

    private static final class FakeContext extends ContextWrapper {
        FakeContext() {
            super(null);
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public Object getSystemService(String name) {
            return null;
        }

        /** Every getter returns the caller's default. */
        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            return (SharedPreferences) Proxy.newProxyInstance(
                    SharedPreferences.class.getClassLoader(),
                    new Class<?>[]{SharedPreferences.class},
                    (proxy, method, arguments) -> arguments[1]);
        }
    }

    private static final class SilentListener implements TouchTransport.Listener {
        @Override
        public void onConnectionChanged(boolean connected, String message) {
        }

        @Override
        public void onHostLaneCountChanged(int laneCount) {
        }
    }
}
