package dev.crosscurrent.journal;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/** File work that's still right if the power goes out in the middle of it. */
final class Disk {
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    private Disk() {}

    static void write(FileChannel file, ByteBuffer data, long at) throws IOException {
        while (data.hasRemaining()) at += file.write(data, at);
    }

    static ByteBuffer read(FileChannel file, long at, int length) throws IOException {
        ByteBuffer data = ByteBuffer.allocate(length);
        while (data.hasRemaining()) {
            int count = file.read(data, at + data.position());
            if (count < 0) throw new EOFException("The file ends too early");
        }
        return data.flip();
    }

    /** Puts a whole file in place at once. Afterward there's either the old one or the new one, never half of it. */
    static void replace(Path file, ByteBuffer... data) throws IOException {
        replaceUnsynced(file, data);
        syncFolder(file.getParent());
    }

    /** For many files at once. It's only sure that the new one stays after syncFolder. */
    static void replaceUnsynced(Path file, ByteBuffer... data) throws IOException {
        Path next = file.resolveSibling(file.getFileName() + ".tmp");
        try (FileChannel out = FileChannel.open(next, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            long at = 0;
            for (ByteBuffer part : data) {
                int length = part.remaining();
                write(out, part, at);
                at += length;
            }
            out.force(true);
        }
        try {
            Files.move(next, file, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            throw new IOException("This disk can't replace a file in one step: " + file, e);
        }
    }

    /** Makes sure that new, moved and deleted files in a folder stay that way. */
    static void syncFolder(Path folder) throws IOException {
        if (WINDOWS) return; // Windows can't do this for folders, and does it by itself.
        try (FileChannel channel = FileChannel.open(folder, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
