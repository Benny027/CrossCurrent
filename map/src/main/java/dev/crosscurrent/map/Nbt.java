package dev.crosscurrent.map;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Reads Minecraft's own data format into maps, lists, texts, numbers and arrays. */
final class Nbt {
    private static final int DEEPEST = 512;

    private Nbt() {}

    static Map<String, Object> read(DataInputStream in) throws IOException {
        if (in.readByte() != 10) throw new IOException("Not Minecraft's format");
        in.readUTF();
        return compound(in, 0);
    }

    private static Map<String, Object> compound(DataInputStream in, int depth) throws IOException {
        if (depth > DEEPEST) throw new IOException("Too deep");
        Map<String, Object> all = new HashMap<>();
        for (int type; (type = in.readByte()) != 0; ) {
            String name = in.readUTF();
            all.put(name, value(in, type, depth));
        }
        return all;
    }

    private static Object value(DataInputStream in, int type, int depth) throws IOException {
        return switch (type) {
            case 1 -> in.readByte();
            case 2 -> in.readShort();
            case 3 -> in.readInt();
            case 4 -> in.readLong();
            case 5 -> in.readFloat();
            case 6 -> in.readDouble();
            case 7 -> in.readNBytes(count(in));
            case 8 -> in.readUTF();
            case 9 -> {
                int of = in.readByte();
                int count = count(in);
                if (depth > DEEPEST || of == 0 && count > 0) throw new IOException("Broken list");
                List<Object> list = new ArrayList<>();
                for (int i = 0; i < count; i++) list.add(value(in, of, depth + 1));
                yield list;
            }
            case 10 -> compound(in, depth + 1);
            case 11 -> {
                int count = count(in);
                in.skipNBytes(count * 4L); // Nothing here needs these.
                yield new int[0];
            }
            case 12 -> {
                byte[] bytes = in.readNBytes(Math.multiplyExact(count(in), 8));
                long[] longs = new long[bytes.length / 8];
                java.nio.ByteBuffer.wrap(bytes).asLongBuffer().get(longs);
                yield longs;
            }
            default -> throw new IOException("Unknown type " + type);
        };
    }

    private static int count(DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > 1 << 24) throw new IOException("Broken length " + count);
        return count;
    }
}
