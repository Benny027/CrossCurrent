package dev.crosscurrent.master;

import dev.crosscurrent.core.Region;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Where land is needed: squares around players, and boxes around those that are close together. All of them go along
 * the same grid of 4 by 4 chunks, so regions fit together, and nothing changes with every step someone takes.
 */
final class Zones {
    static final int TILE = 4;

    private Zones() {}

    /** Players close together, with one box around the land that they need. */
    record Group<T>(Region box, List<T> members) {}

    record Need<T>(Region square, T who) {}

    /** The land up to this many chunks away. Empty outside of the world. */
    static Optional<Region> around(int x, int z, int far, Region area) {
        return Region.between(area.dimension(), down(x - far, area.minX()), down(z - far, area.minZ()),
                down(x + far, area.minX()) + TILE - 1, down(z + far, area.minZ()) + TILE - 1).overlap(area);
    }

    private static int down(int at, int from) {
        return Math.floorDiv(at - from, TILE) * TILE + from;
    }

    /** Whether a border right before this row of chunks is on the grid. */
    static boolean isOnGrid(int row, int from) {
        return Math.floorMod(row - from, TILE) == 0;
    }

    /** Boxes that never overlap. When two do, they become one, and that one may reach the next. */
    static <T> List<Group<T>> groups(List<Need<T>> needs) {
        List<Group<T>> groups = new ArrayList<>();
        for (Need<T> n : needs) {
            Group<T> mine = new Group<>(n.square, List.of(n.who));
            for (int i = 0; i < groups.size(); ) {
                Group<T> other = groups.get(i);
                if (!other.box.overlaps(mine.box)) {
                    i++;
                    continue;
                }
                List<T> all = new ArrayList<>(other.members);
                all.addAll(mine.members);
                mine = new Group<>(box(other.box, mine.box), all);
                groups.remove(i);
                i = 0; // It's bigger now, so it could reach one that it didn't before.
            }
            groups.add(mine);
        }
        return groups;
    }

    /** The smallest region with both in it. */
    static Region box(Region a, Region b) {
        return new Region(a.dimension(), Math.min(a.minX(), b.minX()), Math.min(a.minZ(), b.minZ()), Math.max(a.maxX(), b.maxX()), Math.max(a.maxZ(), b.maxZ()));
    }

    static List<Region> without(Region region, List<Region> taken) {
        List<Region> left = List.of(region);
        for (Region t : taken) left = left.stream().flatMap(r -> r.without(t).stream()).toList();
        return left;
    }

    /** The same land in fewer pieces. If it's a rectangle without holes, it's always one. */
    static List<Region> join(List<Region> pieces) {
        if (pieces.isEmpty()) return pieces;
        Region all = pieces.stream().reduce(Zones::box).orElseThrow();
        if (pieces.stream().mapToLong(Region::chunks).sum() == all.chunks()) return List.of(all);
        List<Region> left = new ArrayList<>(pieces);
        for (int i = 0; i < left.size(); i++) {
            for (int j = i + 1; j < left.size(); j++) {
                Optional<Region> both = left.get(i).merge(left.get(j));
                if (both.isEmpty()) continue;
                left.remove(j);
                left.set(i, both.get());
                i = -1; // From the start, because the new one may fit to an earlier one.
                break;
            }
        }
        return left;
    }
}
