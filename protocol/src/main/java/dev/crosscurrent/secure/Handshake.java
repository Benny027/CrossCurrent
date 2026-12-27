package dev.crosscurrent.secure;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * How two machines prove that they have the same cluster key and agree on keys for only this connection, without
 * ever sending any of them.
 *
 * <p>It's Noise_NNpsk0_25519_AESGCM_SHA256, exactly like in the Noise Protocol Framework (noiseprotocol.org), and the
 * tests check it with published numbers. Don't change anything here without reading that first. The names are the ones
 * from there. Each side sends one message. Because every connection has new keys, someone who records everything and
 * finds the cluster key later still can't read it.
 */
public final class Handshake {
    /** How long both messages are: a public key and a tag. */
    public static final int MESSAGE = 48;
    private static final String NAME = "Noise_NNpsk0_25519_AESGCM_SHA256";
    private static final int KEY = 32;
    /** What comes before a raw public key in the format that Java reads. */
    private static final byte[] PUBLIC = HexFormat.of().parseHex("302a300506032b656e032100");

    private final boolean initiator;
    private final KeyPair e;
    private byte[] h = NAME.getBytes(StandardCharsets.US_ASCII); // Exactly as long as a hash.
    private byte[] ck = h;
    private Sealer k;
    /** What only these two can know. Called ee in Noise. */
    private byte[] shared;

    /** The initiator is who made the connection, and writes first. A connection for something else can't be mixed up with this one. */
    public Handshake(boolean initiator, ClusterKey key, String use) throws GeneralSecurityException {
        this(initiator, key.forConnections(), ("CrossCurrent " + use).getBytes(StandardCharsets.UTF_8), KeyPairGenerator.getInstance("X25519").generateKeyPair());
    }

    Handshake(boolean initiator, byte[] psk, byte[] prologue, KeyPair e) throws GeneralSecurityException {
        this.initiator = initiator;
        this.e = e;
        mixHash(prologue);
        byte[][] out = hkdf(psk, 3); // MixKeyAndHash
        ck = out[0];
        mixHash(out[1]);
        k = new Sealer(out[2]);
    }

    /** This side's message. The initiator calls it first, the other one after read(). */
    public byte[] write() throws GeneralSecurityException {
        byte[] encoded = e.getPublic().getEncoded();
        byte[] mine = Arrays.copyOfRange(encoded, encoded.length - KEY, encoded.length);
        mixHash(mine);
        mixKey(mine);
        if (!initiator) mixKey(shared);
        byte[] tag = k.seal(h, new byte[0], 0, 0);
        mixHash(tag);
        byte[] message = Arrays.copyOf(mine, MESSAGE);
        System.arraycopy(tag, 0, message, KEY, tag.length);
        return message;
    }

    /** Fails if the other side doesn't have the same cluster key. */
    public void read(byte[] message) throws GeneralSecurityException {
        if (message.length != MESSAGE) throw new GeneralSecurityException("Wrong length");
        byte[] theirs = Arrays.copyOf(message, KEY);
        KeyAgreement agreement = KeyAgreement.getInstance("X25519");
        agreement.init(e.getPrivate());
        byte[] encoded = Arrays.copyOf(PUBLIC, PUBLIC.length + KEY);
        System.arraycopy(theirs, 0, encoded, PUBLIC.length, KEY);
        agreement.doPhase(KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(encoded)), true);
        shared = agreement.generateSecret();
        mixHash(theirs);
        mixKey(theirs);
        if (initiator) mixKey(shared);
        k.open(h, message, KEY, MESSAGE - KEY);
        mixHash(Arrays.copyOfRange(message, KEY, MESSAGE));
    }

    /** After both messages: for what this side sends. */
    public Sealer sending() throws GeneralSecurityException {
        return new Sealer(hkdf(new byte[0], 2)[initiator ? 0 : 1]);
    }

    /** After both messages: for what the other side sends. */
    public Sealer receiving() throws GeneralSecurityException {
        return new Sealer(hkdf(new byte[0], 2)[initiator ? 1 : 0]);
    }

    private void mixHash(byte[] data) throws GeneralSecurityException {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update(h);
        h = sha.digest(data);
    }

    private void mixKey(byte[] input) throws GeneralSecurityException {
        byte[][] out = hkdf(input, 2);
        ck = out[0];
        k = new Sealer(out[1]);
    }

    private byte[][] hkdf(byte[] input, int count) throws GeneralSecurityException {
        byte[] temp = hmac(ck, input);
        byte[][] out = new byte[count][];
        byte[] last = new byte[0];
        for (int i = 0; i < count; i++) {
            byte[] next = Arrays.copyOf(last, last.length + 1);
            next[last.length] = (byte) (i + 1);
            out[i] = last = hmac(temp, next);
        }
        return out;
    }

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }
}
