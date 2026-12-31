package dev.crosscurrent.gateway;

import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * Minecraft's encryption (AES/CFB8), backwards. It needs one AES block for every byte. Java does these one by one, but
 * all that's needed for them has already arrived, so doing many at once is a lot faster.
 */
final class Decrypting extends InputStream {
    private static final int BLOCK = 16;
    private static final int MOST = 4096;

    private final InputStream in;
    private final Cipher aes;
    /** The last 16 encrypted bytes, and then the new ones. */
    private final byte[] arrived = new byte[BLOCK + MOST];
    private final byte[] blocks = new byte[MOST * BLOCK];
    private final byte[] mask = new byte[MOST * BLOCK];

    Decrypting(InputStream in, byte[] secret) throws GeneralSecurityException {
        this.in = in;
        aes = Cipher.getInstance("AES/ECB/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(secret, "AES"));
        System.arraycopy(secret, 0, arrived, 0, BLOCK); // Minecraft starts with the secret itself.
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
    }

    @Override
    public int read(byte[] to, int at, int length) throws IOException {
        if (length == 0) return 0;
        int count = in.read(arrived, BLOCK, Math.min(length, MOST));
        if (count <= 0) return count;
        for (int i = 0; i < count; i++) System.arraycopy(arrived, i, blocks, i * BLOCK, BLOCK);
        try {
            aes.update(blocks, 0, count * BLOCK, mask, 0);
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
        for (int i = 0; i < count; i++) to[at + i] = (byte) (arrived[BLOCK + i] ^ mask[i * BLOCK]);
        System.arraycopy(arrived, count, arrived, 0, BLOCK);
        return count;
    }

    @Override
    public int available() throws IOException {
        return in.available();
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
