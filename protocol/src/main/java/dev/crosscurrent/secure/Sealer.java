package dev.crosscurrent.secure;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts one direction of a connection, or decrypts it. Messages are numbered, so one that's changed, left out,
 * repeated or in the wrong place can't be opened. Called CipherState in Noise. Only for one thread at a time.
 */
public final class Sealer {
    /** How much longer a message gets. */
    public static final int TAG = 16;
    /** Noise's own limit, for one message with its tag. */
    public static final int BIGGEST = 65_535 - TAG;
    /** A key shouldn't be used for too much. Both sides count, so both change it at the same message. */
    private static final long NEW_KEY_EVERY = 1 << 20;

    private final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    private SecretKeySpec key;
    private long number;

    Sealer(byte[] key) throws GeneralSecurityException {
        this.key = new SecretKeySpec(key, "AES");
    }

    public byte[] seal(byte[] data, int from, int length) throws GeneralSecurityException {
        return seal(new byte[0], data, from, length);
    }

    /** Fails if it isn't exactly what the other side sealed as its next message. */
    public byte[] open(byte[] sealed, int from, int length) throws GeneralSecurityException {
        return open(new byte[0], sealed, from, length);
    }

    byte[] seal(byte[] also, byte[] data, int from, int length) throws GeneralSecurityException {
        return next(Cipher.ENCRYPT_MODE, also, data, from, length);
    }

    byte[] open(byte[] also, byte[] sealed, int from, int length) throws GeneralSecurityException {
        return next(Cipher.DECRYPT_MODE, also, sealed, from, length);
    }

    private byte[] next(int mode, byte[] also, byte[] data, int from, int length) throws GeneralSecurityException {
        if (number > 0 && number % NEW_KEY_EVERY == 0) key = new SecretKeySpec(Arrays.copyOf(run(Cipher.ENCRYPT_MODE, -1, new byte[0], new byte[32], 0, 32), 32), "AES");
        byte[] done = run(mode, number, also, data, from, length);
        number++;
        return done;
    }

    private byte[] run(int mode, long nonce, byte[] also, byte[] data, int from, int length) throws GeneralSecurityException {
        cipher.init(mode, key, new GCMParameterSpec(TAG * 8, ByteBuffer.allocate(12).putInt(0).putLong(nonce).array()));
        cipher.updateAAD(also);
        return cipher.doFinal(data, from, length);
    }
}
