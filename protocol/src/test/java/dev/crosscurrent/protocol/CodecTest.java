package dev.crosscurrent.protocol;

import static org.junit.jupiter.api.Assertions.*;

import dev.crosscurrent.core.*;
import java.io.IOException;
import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.util.*;
import org.junit.jupiter.api.Test;

class CodecTest {
    private final Random random = new Random(1);

    /** Fills every message with random values, so a new one is tested without adding anything here. */
    private Object make(Type type) throws ReflectiveOperationException {
        if (type == int.class) return random.nextInt();
        if (type == long.class || type == Long.class) return random.nextLong();
        if (type == float.class) return random.nextFloat();
        if (type == double.class) return random.nextDouble();
        if (type == byte.class) return (byte) random.nextInt();
        if (type == boolean.class) return random.nextBoolean();
        if (type == String.class) return "é世界 " + random.nextInt();
        if (type == byte[].class) { byte[] b = new byte[random.nextInt(50)]; random.nextBytes(b); return b; }
        if (type == int[].class) return random.ints(random.nextInt(5)).toArray();
        if (type == UUID.class) return new UUID(random.nextLong(), random.nextLong());
        if (type == Region.class) return Region.between(Dimension.NETHER, random.nextInt(), random.nextInt(), random.nextInt(), random.nextInt());
        if (type instanceof ParameterizedType p) {
            List<Object> list = new ArrayList<>();
            for (int i = random.nextInt(4); i > 0; i--) list.add(make(p.getActualTypeArguments()[0]));
            return list;
        }
        Class<?> c = (Class<?>) type;
        if (c.isEnum()) return c.getEnumConstants()[random.nextInt(c.getEnumConstants().length)];
        RecordComponent[] parts = c.getRecordComponents();
        Object[] values = new Object[parts.length];
        for (int i = 0; i < parts.length; i++) values[i] = make(parts[i].getGenericType());
        return c.getConstructor(Arrays.stream(parts).map(RecordComponent::getType).toArray(Class<?>[]::new)).newInstance(values);
    }

    @Test
    void everyMessageArrivesTheSame() throws Exception {
        for (Class<?> type : Message.class.getPermittedSubclasses()) {
            for (int i = 0; i < 50; i++) {
                Message message = (Message) make(type);
                byte[] bytes = Codec.write(message);
                assertArrayEquals(bytes, Codec.write(Codec.read(ByteBuffer.wrap(bytes))), type.getSimpleName());
            }
        }
        var region = Region.between(Dimension.OVERWORLD, -3, 4, 5, 6);
        assertEquals(new Message.Grant(new Lease(7, region, "a"), 8), Codec.read(ByteBuffer.wrap(Codec.write(new Message.Grant(new Lease(7, region, "a"), 8)))));
    }

    /** Whatever arrives, it's either a message or an IOException. */
    @Test
    void badDataIsAnError() throws Exception {
        int errors = 0;
        for (Class<?> type : Message.class.getPermittedSubclasses()) {
            byte[] good = Codec.write((Message) make(type));
            for (int cut = 0; cut < good.length; cut++) {
                byte[] part = Arrays.copyOf(good, cut);
                assertThrows(IOException.class, () -> Codec.read(ByteBuffer.wrap(part)));
            }
            for (int i = 0; i < 300; i++) {
                byte[] bad = good.clone();
                bad[random.nextInt(bad.length)] = (byte) random.nextInt();
                try { Codec.read(ByteBuffer.wrap(bad)); } catch (IOException e) { errors++; }
            }
        }
        assertTrue(errors > 100);
    }
}
