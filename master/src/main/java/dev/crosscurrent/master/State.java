package dev.crosscurrent.master;

import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.core.Lease;
import dev.crosscurrent.core.Region;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * What the master has to remember when it restarts. The order of the workers is their number.
 *
 * @param next higher than every version used so far
 */
record State(long next, List<String> workers, List<Lease> leases) {
    State {
        workers = List.copyOf(workers);
        leases = List.copyOf(leases);
    }

    /** Based on the clock, so versions still go up if someone deletes the file but keeps the world. */
    static State fresh(long now) {
        return new State(now, List.of(), List.of());
    }

    static State read(Path file, long now) throws IOException {
        if (!Files.exists(file)) return fresh(now);
        long next = 0;
        List<String> workers = new ArrayList<>();
        List<Lease> leases = new ArrayList<>();
        for (String line : Files.readAllLines(file)) {
            String[] w = line.split(" ");
            switch (w[0]) {
                case "next" -> next = Long.parseLong(w[1]);
                case "worker" -> workers.add(w[1]);
                case "lease" -> leases.add(new Lease(Long.parseLong(w[1]), new Region(new Dimension(w[2]), Integer.parseInt(w[3]),
                        Integer.parseInt(w[4]), Integer.parseInt(w[5]), Integer.parseInt(w[6])), w[7]));
                default -> throw new IOException("Unknown line in " + file + ": " + line);
            }
        }
        return new State(next, workers, leases);
    }

    /** Once this returns, it's on the disk. */
    void write(Path file) throws IOException {
        StringBuilder text = new StringBuilder("next " + next + "\n");
        for (String worker : workers) text.append("worker ").append(worker).append('\n');
        for (Lease l : leases) {
            Region r = l.region();
            text.append("lease ").append(l.version()).append(' ').append(r.dimension().id()).append(' ').append(r.minX()).append(' ').append(r.minZ())
                    .append(' ').append(r.maxX()).append(' ').append(r.maxZ()).append(' ').append(l.worker()).append('\n');
        }
        Path next = file.resolveSibling(file.getFileName() + ".tmp");
        try (FileChannel out = FileChannel.open(next, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer bytes = ByteBuffer.wrap(text.toString().getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) out.write(bytes);
            out.force(true);
        }
        Files.move(next, file, StandardCopyOption.ATOMIC_MOVE);
    }
}
