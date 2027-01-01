package dev.holodori.trackpad;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class NetworkBindingTest {
    @Test
    public void exposedTetherNetworkNoLongerFailsTheLegacyUpstreamExclusion() {
        // Previously every ConnectivityManager interface went into the exclusion
        // set, even when Android identified it as a downstream USB local network.
        assertEquals(0, DiscoveryPolicy.candidatePriority(
                "rndis0", "rndis0", Collections.singleton("rndis0"), true));
        assertEquals(4, NetworkBinding.usbCandidatePriority(
                "rndis0", "rndis0", Collections.emptySet(), true, true));
        // Platform identification also works with an OEM name outside the old
        // heuristic. Without that identification the unknown name stays rejected.
        assertEquals(4, NetworkBinding.usbCandidatePriority(
                "ecm0", "ecm0", Collections.emptySet(), true, true));
        assertEquals(0, NetworkBinding.usbCandidatePriority(
                "ecm0", "ecm0", Collections.emptySet(), true, false));
    }

    @Test
    public void conflictingUpstreamNetworkStillBlocksTheTetherInterface() {
        assertEquals(0, NetworkBinding.usbCandidatePriority(
                "rndis0", "rndis0", Collections.singleton("rndis0"), true, true));
        assertEquals(0, NetworkBinding.usbCandidatePriority(
                "usb0", "usb0", Collections.singleton("usb0"), true, false));
    }

    @Test
    public void olderPhonesKeepConservativeInterfaceDiscovery() {
        assertEquals(3, NetworkBinding.usbCandidatePriority(
                "rndis0", "rndis0", Collections.emptySet(), false, false));
        assertEquals(2, NetworkBinding.usbCandidatePriority(
                "usb0", "usb0", Collections.emptySet(), true, false));
        assertEquals(0, NetworkBinding.usbCandidatePriority(
                "usb0", "usb0", Collections.emptySet(), false, false));
        assertEquals(0, NetworkBinding.usbCandidatePriority(
                "wlan0", "wlan0", Collections.emptySet(), true, false));
    }

    @Test
    public void connectedSendPassesABlockedReceiverAndCloseWakesIt() throws Exception {
        assertSendPassesBlockedReceiver(true);
    }

    @Test
    public void unconnectedFallbackSendPassesABlockedReceiverAndCloseWakesIt() throws Exception {
        assertSendPassesBlockedReceiver(false);
    }

    private static void assertSendPassesBlockedReceiver(boolean connect) throws Exception {
        ExecutorService workers = Executors.newCachedThreadPool();
        try (DatagramSocket host = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            host.setSoTimeout(2_000);
            NetworkBinding binding = pinnedLoopback(host, connect);
            assertEquals(connect, binding.isConnected());

            Future<byte[]> blocked = workers.submit(() -> receiveOnce(binding));
            Thread.sleep(50);
            assertFalse(blocked.isDone());
            byte[] first = {1, 2, 3};
            send(workers, binding, first);
            DatagramPacket arrived = receive(host);
            assertArrayEquals(first, Arrays.copyOf(arrived.getData(), arrived.getLength()));
            assertFalse("sending must not end the pending receive", blocked.isDone());
            byte[] reply = {4, 5};
            host.send(new DatagramPacket(reply, reply.length, arrived.getSocketAddress()));
            assertArrayEquals(reply, blocked.get(2, TimeUnit.SECONDS));

            // The Stop order: the abort leaves first, then closing wakes the receiver.
            Future<byte[]> stopping = workers.submit(() -> receiveOnce(binding));
            Thread.sleep(50);
            send(workers, binding, new byte[]{9});
            assertEquals(1, receive(host).getLength());
            assertFalse(stopping.isDone());
            binding.closeSocketOnly();
            try {
                stopping.get(2, TimeUnit.SECONDS);
                fail("closing must end the blocked receive");
            } catch (ExecutionException error) {
                assertTrue(error.getCause() instanceof ClosedChannelException);
            }
            binding.close();
        } finally {
            workers.shutdownNow();
        }
    }

    /** Bounded, so a send that waits on the receiver fails instead of hanging. */
    private static void send(ExecutorService workers, NetworkBinding binding, byte[] bytes)
            throws Exception {
        workers.submit(() -> {
            binding.sendToPeer(bytes);
            return null;
        }).get(2, TimeUnit.SECONDS);
    }

    static DatagramPacket receive(DatagramSocket host) throws IOException {
        DatagramPacket packet = new DatagramPacket(
                new byte[SecureProtocol.MAX_DATAGRAM_SIZE], SecureProtocol.MAX_DATAGRAM_SIZE);
        host.receive(packet);
        return packet;
    }

    /** One blocking gameplay receive through the path SecureTransport would use. */
    static byte[] receiveOnce(NetworkBinding binding) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocateDirect(SecureProtocol.MAX_DATAGRAM_SIZE);
        if (binding.isConnected()) {
            binding.receiveDirect(buffer);
        } else {
            assertTrue(binding.isPinnedPeer(binding.receiveUnconnectedDirect(buffer)));
        }
        buffer.flip();
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    @Test
    public void failedFullRevalidationDisablesTheFastUsbRecoveryCheck() throws Exception {
        NetworkInterface network = ordinaryInterface();
        assumeTrue("needs one active non-loopback IPv4 interface", network != null);
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            // A recent successful enumeration permits the by-name shortcut.
            // Runs concurrently because Windows adapter queries take seconds.
            Future<NetworkBinding> recovering =
                    workers.submit(() -> usbBinding(network).reopenForRecovery());

            // Without ConnectivityManager this non-USB adapter fails full validation.
            NetworkBinding rejected = usbBinding(network);
            assertFalse(rejected.revalidate());
            // Keep the earlier success recent, so only the failure can reject it.
            set(rejected, "lastFullRevalidateNanos", System.nanoTime());
            assertNull(rejected.reopenForRecovery());
            rejected.close();

            NetworkBinding recovered = recovering.get(30, TimeUnit.SECONDS);
            assertNotNull(recovered);
            recovered.close();
        } finally {
            workers.shutdownNow();
        }
    }

    private static NetworkInterface ordinaryInterface() throws IOException {
        for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            // Up/loopback queries are slow on Windows, so ask only plausible adapters.
            if (ipv4(network) != null && network.isUp() && !network.isLoopback()
                    && NetworkBinding.usbCandidatePriority(network.getName(),
                    network.getDisplayName(), Collections.emptySet(), false, false) == 0) {
                return network;
            }
        }
        return null;
    }

    private static InterfaceAddress ipv4(NetworkInterface network) {
        InterfaceAddress found = null;
        for (InterfaceAddress address : network.getInterfaceAddresses()) {
            if (!(address.getAddress() instanceof Inet4Address)
                    || !(address.getBroadcast() instanceof Inet4Address)
                    || DiscoveryPolicy.Ipv4Subnet.from(
                    address.getAddress(), address.getNetworkPrefixLength()) == null) {
                continue;
            }
            if (found != null) return null;
            found = address;
        }
        return found;
    }

    private static NetworkBinding usbBinding(NetworkInterface network) throws Exception {
        InterfaceAddress address = ipv4(network);
        return newBinding(network.getName(), address.getAddress(),
                Collections.singletonList(address.getAddress().getHostAddress()
                        + "/" + address.getNetworkPrefixLength()),
                DatagramChannel.open());
    }

    /** A loopback binding pinned to {@code host}, optionally as if connect() had failed. */
    static NetworkBinding pinnedLoopback(DatagramSocket host, boolean connect) throws Exception {
        InetSocketAddress peer = (InetSocketAddress) host.getLocalSocketAddress();
        DatagramChannel channel = DatagramChannel.open();
        channel.bind(new InetSocketAddress(peer.getAddress(), 0));
        if (connect) channel.connect(peer);
        NetworkBinding binding =
                newBinding("loopback", peer.getAddress(), Collections.emptyList(), channel);
        set(binding, "peer", peer);
        set(binding, "connected", connect);
        return binding;
    }

    private static NetworkBinding newBinding(
            String name, InetAddress local, List<String> fingerprint, DatagramChannel channel
    ) throws Exception {
        Constructor<?> constructor = NetworkBinding.class.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        return (NetworkBinding) constructor.newInstance(null, SecureProtocol.TransportKind.USB,
                null, local, name, fingerprint, Collections.emptyList(), Collections.emptyList(),
                channel, null, System.nanoTime());
    }

    static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
