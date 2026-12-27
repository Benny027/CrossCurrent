package dev.crosscurrent.protocol;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32C;

/**
 * Turns messages into bytes and back. It looks at the parts of each record, so a new message only has to be
 * added to Message.
 */
public final class Codec {
    private interface Part {
        void write(Object value, DataOutputStream out) throws IOException;

        Object read(ByteBuffer in) throws IOException;
    }

    private static final Map<Type, Part> PARTS = new ConcurrentHashMap<>();
    private static final List<Class<?>> MESSAGES = List.of(Message.class.getPermittedSubclasses());
    /** A number that changes whenever any message changes, so two different versions never misunderstand each other. */
    public static final long FORMAT = format();

    private Codec() {}

    public static byte[] write(Message message) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(256);
        try {
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeShort(MESSAGES.indexOf(message.getClass()));
            part(message.getClass()).write(message, out);
        } catch (IOException e) {
            throw new IllegalStateException(e); // It only writes to memory.
        }
        return bytes.toByteArray();
    }

    public static Message read(ByteBuffer in) throws IOException {
        try {
            int number = in.getShort();
            if (number < 0 || number >= MESSAGES.size()) throw new IOException("Unknown message " + number);
            Message message = (Message) part(MESSAGES.get(number)).read(in);
            if (in.hasRemaining()) throw new IOException("Too much data after " + message.getClass().getSimpleName());
            return message;
        } catch (BufferUnderflowException | IllegalArgumentException | NullPointerException e) {
            throw new IOException("Bad message", e);
        }
    }

    private static Part part(Type type) {
        Part part = PARTS.get(type);
        if (part == null) PARTS.put(type, part = make(type));
        return part;
    }

    private static Part make(Type type) {
        if (type == int.class) return of((v, o) -> o.writeInt((int) v), ByteBuffer::getInt);
        if (type == long.class || type == Long.class) return of((v, o) -> o.writeLong((long) v), ByteBuffer::getLong);
        if (type == float.class) return of((v, o) -> o.writeFloat((float) v), ByteBuffer::getFloat);
        if (type == double.class) return of((v, o) -> o.writeDouble((double) v), ByteBuffer::getDouble);
        if (type == byte.class) return of((v, o) -> o.writeByte((byte) v), ByteBuffer::get);
        if (type == boolean.class) return of((v, o) -> o.writeBoolean((boolean) v), in -> in.get() != 0);
        if (type == String.class) return of((v, o) -> writeBytes(((String) v).getBytes(StandardCharsets.UTF_8), o), in -> new String(readBytes(in), StandardCharsets.UTF_8));
        if (type == byte[].class) return of((v, o) -> writeBytes((byte[]) v, o), Codec::readBytes);
        if (type == int[].class) return of((v, o) -> {
            o.writeInt(((int[]) v).length);
            for (int i : (int[]) v) o.writeInt(i);
        }, in -> {
            int[] numbers = new int[count(in, 4)];
            for (int i = 0; i < numbers.length; i++) numbers[i] = in.getInt();
            return numbers;
        });
        if (type == UUID.class) return of((v, o) -> {
            o.writeLong(((UUID) v).getMostSignificantBits());
            o.writeLong(((UUID) v).getLeastSignificantBits());
        }, in -> new UUID(in.getLong(), in.getLong()));
        if (type instanceof ParameterizedType p && p.getRawType() == List.class) return list(part(p.getActualTypeArguments()[0]));
        if (type instanceof Class<?> c && c.isEnum()) {
            return of((v, o) -> o.writeByte(((Enum<?>) v).ordinal()), in -> {
                int number = in.get();
                if (number < 0 || number >= c.getEnumConstants().length) throw new IOException("Bad " + c.getSimpleName());
                return c.getEnumConstants()[number];
            });
        }
        if (type instanceof Class<?> c && c.isRecord()) return record(c);
        throw new IllegalArgumentException("Can't send a " + type);
    }

    private static Part list(Part item) {
        return of((v, o) -> {
            o.writeInt(((List<?>) v).size());
            for (Object one : (List<?>) v) item.write(one, o);
        }, in -> {
            int count = count(in, 1);
            List<Object> items = new ArrayList<>(count);
            for (int i = 0; i < count; i++) items.add(item.read(in));
            return items;
        });
    }

    private static Part record(Class<?> c) {
        RecordComponent[] components = c.getRecordComponents();
        Part[] parts = new Part[components.length];
        MethodHandle[] get = new MethodHandle[components.length];
        MethodHandle make;
        try {
            for (int i = 0; i < parts.length; i++) {
                parts[i] = part(components[i].getGenericType());
                get[i] = MethodHandles.publicLookup().unreflect(components[i].getAccessor());
            }
            Class<?>[] types = Arrays.stream(components).map(RecordComponent::getType).toArray(Class<?>[]::new);
            make = MethodHandles.publicLookup().unreflectConstructor(c.getConstructor(types)).asSpreader(Object[].class, parts.length);
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("Can't send a " + c, e);
        }
        return of((v, o) -> {
            for (int i = 0; i < parts.length; i++) parts[i].write(call(get[i], v), o);
        }, in -> {
            Object[] values = new Object[parts.length];
            for (int i = 0; i < parts.length; i++) values[i] = parts[i].read(in);
            return call(make, values);
        });
    }

    private static Object call(MethodHandle handle, Object argument) throws IOException {
        try {
            return argument instanceof Object[] all ? handle.invoke(all) : handle.invoke(argument);
        } catch (IOException | RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IOException(e);
        }
    }

    private interface Write {
        void write(Object value, DataOutputStream out) throws IOException;
    }

    private interface Read {
        Object read(ByteBuffer in) throws IOException;
    }

    private static Part of(Write write, Read read) {
        return new Part() {
            @Override
            public void write(Object value, DataOutputStream out) throws IOException {
                write.write(value, out);
            }

            @Override
            public Object read(ByteBuffer in) throws IOException {
                return read.read(in);
            }
        };
    }

    private static void writeBytes(byte[] bytes, DataOutputStream out) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static byte[] readBytes(ByteBuffer in) throws IOException {
        byte[] bytes = new byte[count(in, 1)];
        in.get(bytes);
        return bytes;
    }

    /** Never more than there's data for, so a bad message can't fill the memory. */
    private static int count(ByteBuffer in, int size) throws IOException {
        int count = in.getInt();
        if (count < 0 || (long) count * size > in.remaining()) throw new IOException("Bad length " + count);
        return count;
    }

    private static long format() {
        StringBuilder all = new StringBuilder();
        for (Class<?> message : MESSAGES) describe(message, all);
        CRC32C crc = new CRC32C();
        crc.update(all.toString().getBytes(StandardCharsets.UTF_8));
        return crc.getValue();
    }

    private static void describe(Type type, StringBuilder to) {
        if (type instanceof ParameterizedType p) {
            to.append("list of ");
            describe(p.getActualTypeArguments()[0], to);
        } else if (type instanceof Class<?> c && c.isRecord()) {
            to.append(c.getSimpleName()).append('(');
            for (RecordComponent part : c.getRecordComponents()) {
                to.append(part.getName()).append(' ');
                describe(part.getGenericType(), to);
                to.append(',');
            }
            to.append(')');
        } else if (type instanceof Class<?> c && c.isEnum()) {
            to.append(Arrays.toString(c.getEnumConstants()));
        } else {
            to.append(type.getTypeName());
        }
    }
}
