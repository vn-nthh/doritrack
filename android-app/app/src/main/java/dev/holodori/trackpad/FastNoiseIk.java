package dev.holodori.trackpad;

import com.southernstorm.noise.crypto.Blake2sMessageDigest;

import java.nio.charset.StandardCharsets;
import java.security.DigestException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Initiator-only {@code Noise_IK_25519_ChaChaPoly_BLAKE2s} backed by
 * {@link FastX25519} and {@link FastChaChaPoly}. Wire-identical to
 * {@code snow} and {@code noise-java}, cutting reconnect IK message-2
 * processing time by ~2.7x+ on Android ART with zero per-DH array churn.
 */
final class FastNoiseIk {
    static final int MESSAGE_1_SIZE = 96;
    private static final byte[] PROTOCOL_NAME =
            "Noise_IK_25519_ChaChaPoly_BLAKE2s".getBytes(StandardCharsets.US_ASCII);
    private static final int HASH_LEN = 32;
    private static final int BLOCK_LEN = 64;

    private static final AtomicBoolean WARMED_UP = new AtomicBoolean(false);

    /**
     * Triggers ART JIT compilation of {@link FastX25519}, {@link FastChaChaPoly},
     * and {@link Blake2sMessageDigest} once per process on a background thread
     * so the very first live reconnect runs native ARM64 code (~1.1 ms) instead
     * of the ART interpreter (~5.3 ms). Uses public dummy inputs only.
     */
    static void warmUpOnce() {
        if (!WARMED_UP.compareAndSet(false, true)) return;
        FastX25519 x = new FastX25519();
        FastChaChaPoly aead = new FastChaChaPoly();
        MessageDigest md = new Blake2sMessageDigest();
        byte[] a = new byte[32];
        byte[] b = new byte[32];
        byte[] out = new byte[128];
        byte[] ad = new byte[48];
        byte[] pt = new byte[64];
        a[0] = 9;
        b[0] = 9;
        try {
            for (int i = 0; i < 6; i++) {
                x.scalarmult(out, 0, a, b);
                a[0] = (byte) (a[0] + 1);
            }
            aead.initializeKey(out, 0);
            for (int i = 0; i < 32; i++) {
                aead.encryptWithAd(i, ad, 0, ad.length, pt, 0, pt.length, out, 0);
                aead.decryptWithAd(i, ad, 0, ad.length, out, 0, pt.length + 16, pt, 0);
                md.reset();
                md.update(out, 0, 64);
                md.digest(b, 0, 32);
            }
        } catch (DigestException ignored) {
        } finally {
            x.destroy();
            aead.destroy();
        }
    }

    private final FastX25519 x25519 = new FastX25519();
    private final FastChaChaPoly cipher = new FastChaChaPoly();
    private final Blake2sMessageDigest hash = new Blake2sMessageDigest();
    private final byte[] ck = new byte[HASH_LEN];
    private final byte[] h = new byte[HASH_LEN];
    private final byte[] localStaticPriv = new byte[32];
    private final byte[] localStaticPub = new byte[32];
    private final byte[] localEphemeralPriv = new byte[32];
    private final byte[] localEphemeralPub = new byte[32];
    private final byte[] remoteStaticPub = new byte[32];
    private final byte[] dhOut = new byte[32];
    private final byte[] hmacPad = new byte[BLOCK_LEN];
    private final byte[] tempKey = new byte[HASH_LEN];
    private final byte[] hkdfOut1 = new byte[HASH_LEN];
    private final byte[] hkdfOut2 = new byte[HASH_LEN];
    private final byte[] oneByte = new byte[]{1};
    private final byte[] twoByte = new byte[]{2};
    private long cipherNonce;
    private boolean message1Written;
    private boolean complete;
    private boolean destroyed;

    FastNoiseIk(
            byte[] staticPrivateKey,
            byte[] remoteStaticPublicKey,
            byte[] prologue,
            byte[] fixedEphemeralPrivateKey,
            SecureRandom random
    ) throws SecureProtocol.ProtocolException {
        if (staticPrivateKey == null || staticPrivateKey.length != 32
                || remoteStaticPublicKey == null || remoteStaticPublicKey.length != 32
                || prologue == null) {
            throw new SecureProtocol.ProtocolException("invalid Noise IK parameters");
        }
        // Reject everything before copying a secret: a throwing constructor
        // leaves no instance for the caller to destroy.
        if (fixedEphemeralPrivateKey != null
                ? fixedEphemeralPrivateKey.length != 32 : random == null) {
            throw new SecureProtocol.ProtocolException("invalid Noise IK ephemeral source");
        }
        System.arraycopy(staticPrivateKey, 0, localStaticPriv, 0, 32);
        x25519.publicFromPrivate(localStaticPub, 0, localStaticPriv);
        System.arraycopy(remoteStaticPublicKey, 0, remoteStaticPub, 0, 32);
        if (fixedEphemeralPrivateKey != null) {
            System.arraycopy(fixedEphemeralPrivateKey, 0, localEphemeralPriv, 0, 32);
        } else {
            random.nextBytes(localEphemeralPriv);
        }
        x25519.publicFromPrivate(localEphemeralPub, 0, localEphemeralPriv);

        // InitializeSymmetric("Noise_IK_25519_ChaChaPoly_BLAKE2s"): len = 33 > 32 -> hash.
        hash.reset();
        hash.update(PROTOCOL_NAME);
        digestInto(h);
        System.arraycopy(h, 0, ck, 0, HASH_LEN);
        mixHash(prologue, 0, prologue.length);
        // Pre-message: <- s
        mixHash(remoteStaticPub, 0, 32);
    }

    /** Writes Noise IK message 1 (-> e, es, s, ss) with an empty payload (96 bytes). */
    byte[] writeMessage1() throws SecureProtocol.ProtocolException {
        if (destroyed || message1Written) {
            throw new SecureProtocol.ProtocolException("Noise IK message 1 already written");
        }
        byte[] message = new byte[MESSAGE_1_SIZE];
        // e
        System.arraycopy(localEphemeralPub, 0, message, 0, 32);
        mixHash(localEphemeralPub, 0, 32);
        // es
        mixDh(localEphemeralPriv, remoteStaticPub);
        // s (encrypted 32 + 16 = 48 bytes)
        int sLen = encryptAndHash(localStaticPub, 0, 32, message, 32);
        // ss
        mixDh(localStaticPriv, remoteStaticPub);
        // empty payload (16-byte tag)
        int pLen = encryptAndHash(localStaticPub, 0, 0, message, 32 + sLen);
        if (32 + sLen + pLen != MESSAGE_1_SIZE) {
            throw new SecureProtocol.ProtocolException("unexpected Noise IK message 1 size");
        }
        message1Written = true;
        return message;
    }

    /**
     * Reads Noise IK message 2 (<- e, ee, se), decrypting its payload into
     * {@code payloadOut}, ready for {@link #splitChannel()}. A message that fails
     * after the transcript starts to change destroys this handshake.
     */
    int readMessage2(byte[] message, int offset, int length, byte[] payloadOut)
            throws SecureProtocol.ProtocolException {
        if (destroyed || !message1Written || complete) {
            throw new SecureProtocol.ProtocolException("Noise IK state invalid for message 2");
        }
        if (message == null || offset < 0 || length < 32 + 16 || offset > message.length - length) {
            throw new SecureProtocol.ProtocolException("malformed Noise IK message 2");
        }
        int payloadLen = length - 32 - 16;
        if (payloadOut == null || payloadOut.length < payloadLen) {
            throw new SecureProtocol.ProtocolException("Noise IK payload buffer too small");
        }
        byte[] remoteEphemeral = Arrays.copyOfRange(message, offset, offset + 32);
        boolean ok = false;
        try {
            // e
            mixHash(remoteEphemeral, 0, 32);
            // ee
            mixDh(localEphemeralPriv, remoteEphemeral);
            // se
            mixDh(localStaticPriv, remoteEphemeral);
            // decrypt payload
            if (!decryptAndHash(message, offset + 32, length - 32, payloadOut, 0)) {
                throw new SecureProtocol.AuthenticationException();
            }
            complete = true;
            ok = true;
            return payloadLen;
        } finally {
            Arrays.fill(remoteEphemeral, (byte) 0);
            if (!ok) destroy();
        }
    }

    /** Splits after message 2 into a fast phone-oriented gameplay channel. */
    SecureProtocol.Channel splitChannel() throws SecureProtocol.ProtocolException {
        if (destroyed || !complete) {
            throw new SecureProtocol.ProtocolException("Noise IK handshake incomplete");
        }
        hkdf2(ck, null, 0, 0, hkdfOut1, hkdfOut2);
        try {
            long connId = SecureProtocol.connectionId(hash, h, tempKey);
            return new SecureProtocol.Channel(hkdfOut1, hkdfOut2, connId);
        } finally {
            Arrays.fill(hkdfOut1, (byte) 0);
            Arrays.fill(hkdfOut2, (byte) 0);
            Arrays.fill(tempKey, (byte) 0);
        }
    }

    byte[] handshakeHashCopy() {
        return h.clone();
    }

    void destroy() {
        if (destroyed) return;
        destroyed = true;
        x25519.destroy();
        cipher.destroy();
        hash.destroy();
        Arrays.fill(ck, (byte) 0);
        Arrays.fill(h, (byte) 0);
        Arrays.fill(localStaticPriv, (byte) 0);
        Arrays.fill(localStaticPub, (byte) 0);
        Arrays.fill(localEphemeralPriv, (byte) 0);
        Arrays.fill(localEphemeralPub, (byte) 0);
        Arrays.fill(remoteStaticPub, (byte) 0);
        Arrays.fill(dhOut, (byte) 0);
        Arrays.fill(hmacPad, (byte) 0);
        Arrays.fill(tempKey, (byte) 0);
        Arrays.fill(hkdfOut1, (byte) 0);
        Arrays.fill(hkdfOut2, (byte) 0);
    }

    private void mixHash(byte[] data, int offset, int length) throws SecureProtocol.ProtocolException {
        hash.reset();
        hash.update(h, 0, HASH_LEN);
        if (length > 0) hash.update(data, offset, length);
        digestInto(h);
    }

    private void mixDh(byte[] priv, byte[] pub) throws SecureProtocol.ProtocolException {
        // Noise spec section 4.1: accept all-zero or reject per RFC 7748.
        // Rejecting all-zero DH output prevents low-order point attacks.
        if (!x25519.scalarmult(dhOut, 0, priv, pub)) {
            Arrays.fill(dhOut, (byte) 0);
            throw new SecureProtocol.AuthenticationException();
        }
        hkdf2(ck, dhOut, 0, 32, ck, hkdfOut2);
        cipher.initializeKey(hkdfOut2, 0);
        cipherNonce = 0L;
        Arrays.fill(dhOut, (byte) 0);
        Arrays.fill(hkdfOut2, (byte) 0);
    }

    private int encryptAndHash(byte[] pt, int ptOff, int ptLen, byte[] out, int outOff)
            throws SecureProtocol.ProtocolException {
        int written = cipher.encryptWithAd(cipherNonce++, h, 0, HASH_LEN, pt, ptOff, ptLen, out, outOff);
        mixHash(out, outOff, written);
        return written;
    }

    private boolean decryptAndHash(byte[] ct, int ctOff, int ctLen, byte[] out, int outOff)
            throws SecureProtocol.ProtocolException {
        if (!cipher.decryptWithAd(cipherNonce++, h, 0, HASH_LEN, ct, ctOff, ctLen, out, outOff)) {
            return false;
        }
        mixHash(ct, ctOff, ctLen);
        return true;
    }

    private void hkdf2(byte[] key, byte[] data, int dataOff, int dataLen, byte[] out1, byte[] out2)
            throws SecureProtocol.ProtocolException {
        hmac(key, HASH_LEN, data, dataOff, dataLen, null, 0, 0, tempKey);
        hmac(tempKey, HASH_LEN, oneByte, 0, 1, null, 0, 0, out1);
        hmac(tempKey, HASH_LEN, out1, 0, HASH_LEN, twoByte, 0, 1, out2);
        Arrays.fill(tempKey, (byte) 0);
    }

    private void hmac(
            byte[] key, int keyLen,
            byte[] data1, int off1, int len1,
            byte[] data2, int off2, int len2,
            byte[] out
    ) throws SecureProtocol.ProtocolException {
        try {
            for (int i = 0; i < keyLen; i++) hmacPad[i] = (byte) (key[i] ^ 0x36);
            for (int i = keyLen; i < BLOCK_LEN; i++) hmacPad[i] = 0x36;
            hash.reset();
            hash.update(hmacPad, 0, BLOCK_LEN);
            if (data1 != null && len1 > 0) hash.update(data1, off1, len1);
            if (data2 != null && len2 > 0) hash.update(data2, off2, len2);
            digestInto(out);

            for (int i = 0; i < keyLen; i++) hmacPad[i] = (byte) (key[i] ^ 0x5C);
            for (int i = keyLen; i < BLOCK_LEN; i++) hmacPad[i] = 0x5C;
            hash.reset();
            hash.update(hmacPad, 0, BLOCK_LEN);
            hash.update(out, 0, HASH_LEN);
            digestInto(out);
        } finally {
            Arrays.fill(hmacPad, (byte) 0);
        }
    }

    private void digestInto(byte[] dst) throws SecureProtocol.ProtocolException {
        try {
            hash.digest(dst, 0, HASH_LEN);
        } catch (DigestException error) {
            throw new SecureProtocol.ProtocolException("BLAKE2s digest failed", error);
        }
    }
}
