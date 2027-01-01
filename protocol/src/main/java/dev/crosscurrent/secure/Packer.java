package dev.crosscurrent.secure;

import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Makes what workers send about players smaller before it's encrypted. Chunks get many times smaller, and without it a
 * few flying players are enough to fill a Wi-Fi connection, which holds up everything else on it. On one computer it
 * would only cost time. The first byte says which it is, so the two sides don't have to agree. Each direction of a
 * connection has its own one.
 */
public final class Packer {
    /** The most that fits into one message. */
    public static final int BIGGEST = Sealer.BIGGEST - 1;
    /** Smaller things hardly get any smaller. */
    private static final int WORTH_IT = 256;
    private static final byte AS_IT_IS = 0;
    private static final byte SMALLER = 1;

    private final boolean squeeze;
    private Deflater deflater;
    private Inflater inflater;

    public Packer(boolean squeeze) {
        this.squeeze = squeeze;
    }

    public byte[] pack(byte[] data, int from, int length) {
        if (squeeze && length >= WORTH_IT) {
            if (deflater == null) deflater = new Deflater(Deflater.BEST_SPEED, true);
            deflater.reset();
            deflater.setInput(data, from, length);
            deflater.finish();
            byte[] packed = new byte[length]; // If it doesn't fit, it didn't get smaller.
            packed[0] = SMALLER;
            int size = 1 + deflater.deflate(packed, 1, length - 1);
            if (deflater.finished()) return Arrays.copyOf(packed, size);
        }
        byte[] packed = new byte[1 + length];
        packed[0] = AS_IT_IS;
        System.arraycopy(data, from, packed, 1, length);
        return packed;
    }

    public byte[] unpack(byte[] packed) throws GeneralSecurityException {
        if (packed.length > 0 && packed[0] == AS_IT_IS) return Arrays.copyOfRange(packed, 1, packed.length);
        if (packed.length == 0 || packed[0] != SMALLER) throw new GeneralSecurityException("Not packed");
        if (inflater == null) inflater = new Inflater(true);
        inflater.reset();
        inflater.setInput(packed, 1, packed.length - 1);
        byte[] data = new byte[BIGGEST];
        try {
            int size = inflater.inflate(data);
            if (!inflater.finished()) throw new GeneralSecurityException("Too big");
            return Arrays.copyOf(data, size);
        } catch (DataFormatException e) {
            throw new GeneralSecurityException(e);
        }
    }
}
