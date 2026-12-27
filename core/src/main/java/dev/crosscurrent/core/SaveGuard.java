package dev.crosscurrent.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Storage uses this to decide which saves to keep. For every chunk only one lease may save: the newest
 * one that was opened.
 *
 * <p>A new owner opens its lease right before it loads the chunks. Until then the old owner can still
 * save its last changes, and after that nothing it sends can get in. It isn't safe to use from more
 * than one thread at once: a save has to be checked and written in one step.
 */
public final class SaveGuard {
    /** Part of an opened lease that no newer lease has taken over. These never overlap. */
    private record Piece(long version, Region region, boolean sealed) {}

    private List<Piece> pieces = new ArrayList<>();

    /** Lets a lease save, and shuts out every older one in its region. Returns false if a newer one is already there. */
    public boolean open(Lease lease) {
        for (Piece p : pieces) {
            if (p.region.overlaps(lease.region()) && p.version > lease.version()) return false;
        }
        // Asked again, for example because the first answer got lost.
        for (Piece p : pieces) if (p.version == lease.version()) return !p.sealed;
        List<Piece> next = new ArrayList<>();
        for (Piece p : pieces) {
            for (Region left : p.region.without(lease.region())) next.add(new Piece(p.version, left, p.sealed));
        }
        next.add(new Piece(lease.version(), lease.region(), false));
        pieces = next;
        return true;
    }

    /** The owner saved everything and won't save again. */
    public void seal(long version) {
        pieces.replaceAll(p -> p.version == version ? new Piece(p.version, p.region, true) : p);
    }

    /** True once the last owner of every chunk in the region has sealed it, so nothing is still on its way. */
    public boolean isSealed(Region region) {
        return pieces.stream().noneMatch(p -> !p.sealed && p.region.overlaps(region));
    }

    /** The versions that nothing newer has completely taken over, sealed ones included. */
    public Set<Long> versions() {
        Set<Long> versions = new TreeSet<>();
        for (Piece p : pieces) versions.add(p.version);
        return versions;
    }

    /** Whether to keep a save of this chunk. */
    public boolean accepts(long version, ChunkPos chunk) {
        for (Piece p : pieces) if (p.region.contains(chunk)) return p.version == version && !p.sealed;
        return false;
    }
}
