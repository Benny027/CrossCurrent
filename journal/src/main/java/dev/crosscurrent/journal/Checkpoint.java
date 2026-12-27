package dev.crosscurrent.journal;

import dev.crosscurrent.core.Lease;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Says that every journal file up to a number is in the world files already, and which leases there were
 * then. So the compacted files can go away without forgetting who may save where.
 */
record Checkpoint(long file, List<Opened> leases) {
    record Opened(Lease lease, boolean sealed) {}

    static final String NAME = "checkpoint";
    private static final byte TYPE = 4;

    static Checkpoint read(Path folder) throws IOException {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(folder.resolve(NAME));
        } catch (NoSuchFileException e) {
            return new Checkpoint(0, List.of());
        }
        ByteBuffer in = ByteBuffer.wrap(bytes);
        // It's always replaced in one step, so a bad one means the disk is failing. Guessing could bring back old chunks.
        if (bytes.length < 9 || in.getInt() != bytes.length - 8 || in.getInt() != Entries.checksum(ByteBuffer.wrap(bytes, 8, bytes.length - 8))
                || in.get() != TYPE) throw new IOException("The journal's checkpoint is damaged: " + folder.resolve(NAME));
        int format = in.getInt();
        if (format != Entries.FORMAT) throw new IOException("Unknown journal format " + format);
        long file = in.getLong();
        List<Opened> leases = new ArrayList<>();
        for (int count = in.getInt(); count > 0; count--) leases.add(new Opened(Entries.readLease(in), in.get() != 0));
        return new Checkpoint(file, leases);
    }

    void write(Path folder) throws IOException {
        Disk.replace(folder.resolve(NAME), Entries.entry(TYPE, out -> {
            out.writeInt(Entries.FORMAT);
            out.writeLong(file);
            out.writeInt(leases.size());
            for (Opened o : leases) {
                Entries.write(out, o.lease);
                out.writeBoolean(o.sealed);
            }
        }));
    }
}
