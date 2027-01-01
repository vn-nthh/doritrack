package dev.holodori.trackpad;

import com.southernstorm.noise.crypto.Curve25519;
import com.southernstorm.noise.protocol.CipherState;
import com.southernstorm.noise.protocol.CipherStatePair;
import com.southernstorm.noise.protocol.HandshakeState;
import com.southernstorm.noise.protocol.Noise;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class FastCryptoTest {
    @Test
    public void x25519MatchesRfc7748VectorsAndRejectsLowOrder() {
        FastX25519 x = new FastX25519();
        byte[] out = new byte[32];

        assertTrue(x.scalarmult(
                out, 0,
                hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
                hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c")
        ));
        assertArrayEquals(
                hex("c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552"),
                out
        );

        assertTrue(x.scalarmult(
                out, 0,
                hex("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d"),
                hex("e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493")
        ));
        assertArrayEquals(
                hex("95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957"),
                out
        );

        byte[] k = new byte[32];
        k[0] = 9;
        byte[] u = new byte[32];
        u[0] = 9;
        byte[] next = new byte[32];
        for (int i = 0; i < 1000; i++) {
            assertTrue(x.scalarmult(next, 0, k, u));
            System.arraycopy(k, 0, u, 0, 32);
            System.arraycopy(next, 0, k, 0, 32);
        }
        assertArrayEquals(
                hex("684cf59ba83309552800ef566f2f4d3c1c3887c49360e3875f2eb94d99532c51"),
                k
        );

        // Low-order all-zero point must return false.
        assertFalse(x.scalarmult(out, 0, k, new byte[32]));
        x.destroy();
    }

    @Test
    public void x25519RejectsEveryLowOrderEncoding() {
        FastX25519 x = new FastX25519();
        String[] lowOrder = {
                // u = 0 and u = 1
                "0000000000000000000000000000000000000000000000000000000000000000",
                "0100000000000000000000000000000000000000000000000000000000000000",
                // The two order-8 points
                "e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800",
                "5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157",
                // u = p - 1, then p and p + 1 as non-canonical 0 and 1
                "ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
                "edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
                "eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"
        };
        for (String encoded : lowOrder) {
            for (int highBit : new int[]{0, 0x80}) {
                byte[] point = hex(encoded);
                point[31] |= (byte) highBit;
                byte[] out = new byte[32];
                Arrays.fill(out, (byte) 0x5A);
                assertFalse(encoded, x.scalarmult(out, 0, seq(0x30), point));
                assertArrayEquals(encoded, new byte[32], out);
            }
        }
        x.destroy();
    }

    @Test
    public void x25519MasksTheHighBitAndReducesNonCanonicalInputs() {
        FastX25519 x = new FastX25519();
        SecureRandom random = new SecureRandom();
        byte[] scalar = new byte[32];
        byte[] point = new byte[32];
        byte[] expected = new byte[32];
        byte[] actual = new byte[32];
        for (int i = 0; i < 64; i++) {
            random.nextBytes(scalar);
            random.nextBytes(point);
            point[31] &= 0x7F;
            Curve25519.eval(expected, 0, scalar, point);
            assertTrue(x.scalarmult(actual, 0, scalar, point));
            assertArrayEquals(expected, actual);
            point[31] |= (byte) 0x80;
            assertTrue(x.scalarmult(actual, 0, scalar, point));
            assertArrayEquals(expected, actual);
        }
        // p + 9 encodes the base point.
        assertTrue(x.scalarmult(actual, 0, scalar,
                hex("f6ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f")));
        x.publicFromPrivate(expected, 0, scalar);
        assertArrayEquals(expected, actual);
        x.destroy();
    }

    @Test
    public void fastChaChaPolyMatchesNoiseJavaAcrossLengths() throws Exception {
        SecureRandom random = new SecureRandom();
        byte[] key = new byte[32];
        random.nextBytes(key);
        CipherState ref = Noise.createCipher("ChaChaPoly");
        ref.initializeKey(key, 0);
        FastChaChaPoly fast = new FastChaChaPoly();
        fast.initializeKey(key, 0);

        for (int adLen : new int[]{0, 15, 16, 32, 48}) {
            byte[] ad = new byte[adLen];
            random.nextBytes(ad);
            for (int ptLen : new int[]{0, 1, 15, 16, 24, 62, 63, 64, 65, 120, 300}) {
                byte[] pt = new byte[ptLen];
                random.nextBytes(pt);
                byte[] ctRef = new byte[ptLen + 16];
                byte[] ctFast = new byte[ptLen + 16];
                byte[] dec = new byte[ptLen];
                long nonce = (long) adLen * 1000L + ptLen;

                ref.setNonce(nonce);
                assertEquals(ptLen + 16, ref.encryptWithAd(ad, pt, 0, ctRef, 0, ptLen));
                assertEquals(ptLen + 16, fast.encryptWithAd(nonce, ad, 0, adLen, pt, 0, ptLen, ctFast, 0));
                assertArrayEquals(ctRef, ctFast);
                assertTrue(fast.decryptWithAd(nonce, ad, 0, adLen, ctFast, 0, ctFast.length, dec, 0));
                assertArrayEquals(pt, dec);

                // Bit flip in tag or ciphertext must fail authentication.
                ctFast[ctFast.length - 1] ^= 1;
                assertFalse(fast.decryptWithAd(nonce, ad, 0, adLen, ctFast, 0, ctFast.length, dec, 0));
            }
        }
        fast.destroy();
    }

    @Test
    public void fastChaChaPolyMatchesNoiseJavaForHighBitNonces() throws Exception {
        byte[] key = seq(0x40);
        CipherState ref = Noise.createCipher("ChaChaPoly");
        ref.initializeKey(key, 0);
        FastChaChaPoly fast = new FastChaChaPoly();
        fast.initializeKey(key, 0);
        byte[] ad = seq(1);
        byte[] pt = new byte[100];
        Arrays.fill(pt, (byte) 0x6B);
        for (long nonce : new long[]{
                0xFFFFFFFFL, 0x1_0000_0000L, 0x1234_5678_9ABC_DEF0L,
                0x7FFF_FFFF_FFFF_FFFFL, 0x8000_0000_0000_0000L, 0xFFFF_FFFF_FFFF_FFFEL}) {
            byte[] ctRef = new byte[pt.length + 16];
            byte[] ctFast = new byte[pt.length + 16];
            byte[] dec = new byte[pt.length];
            ref.setNonce(nonce);
            ref.encryptWithAd(ad, pt, 0, ctRef, 0, pt.length);
            fast.encryptWithAd(nonce, ad, 0, ad.length, pt, 0, pt.length, ctFast, 0);
            assertArrayEquals(Long.toHexString(nonce), ctRef, ctFast);
            assertTrue(fast.decryptWithAd(nonce, ad, 0, ad.length, ctFast, 0, ctFast.length, dec, 0));
            assertArrayEquals(pt, dec);
            // Both nonce halves must reach the cipher.
            assertFalse(fast.decryptWithAd(
                    nonce ^ (1L << 63), ad, 0, ad.length, ctFast, 0, ctFast.length, dec, 0));
            assertFalse(fast.decryptWithAd(
                    nonce ^ 1L, ad, 0, ad.length, ctFast, 0, ctFast.length, dec, 0));
        }
        fast.destroy();
    }

    @Test
    public void fastChaChaPolyRefusesToRunWithoutAKey() {
        FastChaChaPoly cipher = new FastChaChaPoly();
        assertKeyRequired(cipher);
        cipher.initializeKey(seq(0x40), 0);
        assertTrue(cipher.hasKey());
        cipher.destroy();
        // Destruction must not fall back to the all-zero key.
        assertKeyRequired(cipher);
    }

    private static void assertKeyRequired(FastChaChaPoly cipher) {
        assertFalse(cipher.hasKey());
        assertThrows(IllegalStateException.class, () ->
                cipher.encryptWithAd(0L, new byte[0], 0, 0, new byte[1], 0, 1, new byte[17], 0));
        assertThrows(IllegalStateException.class, () ->
                cipher.decryptWithAd(0L, new byte[0], 0, 0, new byte[17], 0, 17, new byte[1], 0));
    }

    @Test
    public void corruptedNoiseIkMessageTwoIsRejectedAndDestroysTheHandshake() throws Exception {
        // One flip each in the ephemeral key, the ciphertext, and the tag.
        for (int corrupted : new int[]{0, 32, 63}) {
            byte[][] messageTwo = new byte[1][];
            FastNoiseIk phone = exchange(messageTwo);
            byte[] tampered = messageTwo[0].clone();
            tampered[corrupted] ^= 1;
            assertThrows(SecureProtocol.AuthenticationException.class, () ->
                    phone.readMessage2(tampered, 0, tampered.length, new byte[32]));
            // Neither the genuine message nor a split may revive a mutated transcript.
            assertThrows(SecureProtocol.ProtocolException.class, () ->
                    phone.readMessage2(messageTwo[0], 0, messageTwo[0].length, new byte[32]));
            assertThrows(SecureProtocol.ProtocolException.class, phone::splitChannel);
            assertArrayEquals(new byte[32], phone.handshakeHashCopy());
        }
    }

    @Test
    public void noiseIkMessageTwoBoundsCannotOverflow() throws Exception {
        byte[][] messageTwo = new byte[1][];
        FastNoiseIk phone = exchange(messageTwo);
        byte[] message = messageTwo[0];
        int[][] outOfBounds = {
                {-1, message.length}, {1, message.length}, {0, 47}, {0, message.length + 1},
                {Integer.MAX_VALUE, message.length}, {1, Integer.MAX_VALUE}
        };
        for (int[] range : outOfBounds) {
            assertThrows(SecureProtocol.ProtocolException.class, () ->
                    phone.readMessage2(message, range[0], range[1], new byte[32]));
        }
        // Nothing was mixed into the transcript, so the genuine message still opens.
        assertEquals(16, phone.readMessage2(message, 0, message.length, new byte[32]));
        phone.destroy();
    }

    @Test
    public void noiseIkRejectsAMissingEphemeralSource() {
        byte[] prologue = new byte[0];
        assertThrows(SecureProtocol.ProtocolException.class, () ->
                new FastNoiseIk(seq(0x30), seq(0x10), prologue, null, null));
        assertThrows(SecureProtocol.ProtocolException.class, () ->
                new FastNoiseIk(seq(0x30), seq(0x10), prologue, new byte[31], new SecureRandom()));
    }

    /** Runs IK up to a genuine host message 2 with a 16-byte payload. */
    private static FastNoiseIk exchange(byte[][] messageTwo) throws Exception {
        byte[] hostPublic = new byte[32];
        Curve25519.eval(hostPublic, 0, seq(0x10), null);
        byte[] prologue = SecureProtocol.prologue(SecureProtocol.TransportKind.USB, new byte[16]);
        FastNoiseIk phone = new FastNoiseIk(
                seq(0x30), hostPublic, prologue, null, new SecureRandom());
        byte[] messageOne = phone.writeMessage1();
        HandshakeState host =
                new HandshakeState("Noise_IK_25519_ChaChaPoly_BLAKE2s", HandshakeState.RESPONDER);
        host.getLocalKeyPair().setPrivateKey(seq(0x10), 0);
        host.setPrologue(prologue, 0, prologue.length);
        host.start();
        host.readMessage(messageOne, 0, messageOne.length, new byte[128], 0);
        byte[] buffer = new byte[128];
        messageTwo[0] = Arrays.copyOf(buffer, host.writeMessage(buffer, 0, new byte[16], 0, 16));
        host.destroy();
        return phone;
    }

    @Test
    public void fastNoiseIkMatchesPublishedV6VectorAndInteroperatesWithNoiseJava() throws Exception {
        // Frozen v6 IK vector from docs/protocol/v6-test-vectors.md and secure_host.rs
        byte[] hostStatic = seq(0x10);
        byte[] phoneStatic = seq(0x30);
        byte[] ikPhoneEphemeral = seq(0x90);
        byte[] ikHostEphemeral = seq(0xb0);
        byte[] hostPublic = new byte[32];
        Curve25519.eval(hostPublic, 0, hostStatic, null);
        byte[] exchange = new byte[16];
        for (int i = 0; i < 16; i++) exchange[i] = (byte) (0xf0 + i);
        byte[] prologue = SecureProtocol.prologue(SecureProtocol.TransportKind.USB, exchange);

        FastNoiseIk phone = new FastNoiseIk(phoneStatic, hostPublic, prologue, ikPhoneEphemeral, null);
        byte[] m1 = phone.writeMessage1();
        assertArrayEquals(
                hex("9fd7ad6dcff4298dd3f96d5b1b2af910a0535b1488d7f8fabb349a982880b615"
                        + "ea374cd73714b7bd8d86c36ef4edda85485b3a2b38748dff758fd6ec58a7fb5a"
                        + "8a8e41171e51f08d93b6aa549f14cc552d48f941f2db491d8f61982720b5602d"),
                m1
        );

        // Responder using independent noise-java HandshakeState
        HandshakeState host = new HandshakeState("Noise_IK_25519_ChaChaPoly_BLAKE2s", HandshakeState.RESPONDER);
        host.getLocalKeyPair().setPrivateKey(hostStatic, 0);
        host.getFixedEphemeralKey().setPrivateKey(ikHostEphemeral, 0);
        host.setPrologue(prologue, 0, prologue.length);
        host.start();
        byte[] hostPlain = new byte[128];
        assertEquals(0, host.readMessage(m1, 0, m1.length, hostPlain, 0));

        ByteBuffer params = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        params.putInt(128);
        params.put((byte) 6);
        params.put((byte) 0);
        params.putShort((short) 0);
        params.putLong(0x0807_0605_0403_0201L);
        byte[] m2Buf = new byte[128];
        int m2Len = host.writeMessage(m2Buf, 0, params.array(), 0, 16);
        byte[] m2 = Arrays.copyOf(m2Buf, m2Len);
        assertArrayEquals(
                hex("3f3e5f6d86926c9c128cf84581574f96840d98ee5ab53b1ec3b76e2bb25b945e"
                        + "512fc5d532d298f88d3122fadeced96e315f4782fef1855fabe09742b9d4dbf7"),
                m2
        );

        byte[] phonePayload = new byte[32];
        assertEquals(16, phone.readMessage2(m2, 0, m2.length, phonePayload));
        assertArrayEquals(params.array(), Arrays.copyOf(phonePayload, 16));
        assertArrayEquals(
                hex("45f5c953a9233003fc076d6d069257ec76a04d65af607be74cb70246411d10e7"),
                phone.handshakeHashCopy()
        );
        assertArrayEquals(host.getHandshakeHash(), phone.handshakeHashCopy());

        // Split channels must interoperate in both directions!
        SecureProtocol.Channel phoneChannel = phone.splitChannel();
        CipherStatePair hostSplit = host.split();
        // Host responder's receiver decrypts phone's HPT6; host's sender encrypts HPA6.
        byte[] record = phoneChannel.seal(SecureProtocol.PHONE_TOUCH, 77L, 5L, 0L, new byte[]{1, 2, 3, 4});
        byte[] ad = Arrays.copyOf(record, SecureProtocol.RECORD_HEADER_SIZE);
        byte[] opened = new byte[4];
        hostSplit.getReceiver().setNonce(0L);
        assertEquals(4, hostSplit.getReceiver().decryptWithAd(
                ad, record, SecureProtocol.RECORD_HEADER_SIZE, opened, 0, 20));
        assertArrayEquals(new byte[]{1, 2, 3, 4}, opened);

        // And host->phone HPA6 decrypts cleanly in FastChaChaPoly-backed Channel!
        byte[] hostRecord = new byte[SecureProtocol.RECORD_HEADER_SIZE + 24 + SecureProtocol.TAG_SIZE];
        ByteBuffer hdr = ByteBuffer.wrap(hostRecord).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put(new byte[]{'H', 'P', 'A', '6'});
        hdr.put((byte) SecureProtocol.VERSION);
        hdr.put((byte) SecureProtocol.HOST_ACK);
        hdr.putShort((short) hostRecord.length);
        hdr.putLong(phoneChannel.connectionId());
        hdr.putLong(77L);
        hdr.putLong(0L);
        hdr.putLong(5L);
        hdr.putInt(0);
        hdr.putShort((short) 24);
        hdr.putShort((short) 0);
        byte[] ackPayload = new byte[24];
        ackPayload[0] = (byte) 128;
        ackPayload[4] = 6;
        byte[] hostAd = Arrays.copyOf(hostRecord, SecureProtocol.RECORD_HEADER_SIZE);
        hostSplit.getSender().setNonce(0L);
        hostSplit.getSender().encryptWithAd(hostAd, ackPayload, 0, hostRecord, SecureProtocol.RECORD_HEADER_SIZE, 24);

        SecureProtocol.RecordHeader rxHeader = new SecureProtocol.RecordHeader();
        byte[] rxPlain = new byte[24];
        phoneChannel.openInto(hostRecord, hostRecord.length, rxHeader, rxPlain);
        assertEquals(SecureProtocol.HOST_ACK, rxHeader.messageType);
        assertEquals(5L, rxHeader.logicalId);
        assertArrayEquals(ackPayload, rxPlain);

        phoneChannel.close();
        phone.destroy();
        host.destroy();
        hostSplit.destroy();
    }

    private static byte[] seq(int start) {
        byte[] out = new byte[32];
        for (int i = 0; i < 32; i++) out[i] = (byte) (start + i);
        return out;
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
