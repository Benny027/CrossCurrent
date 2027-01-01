package dev.crosscurrent.protocol;

import dev.crosscurrent.core.Change;
import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.core.Lease;
import dev.crosscurrent.core.Region;
import java.util.List;
import java.util.UUID;

/**
 * Everything the machines say to each other. A message is only a record: Codec works out how to send it.
 * Some are questions, sent with Link.ask, and then the comment says what the answer is.
 */
public sealed interface Message {
    // ---- Everyone ----

    /**
     * The first message on every connection. Port is where other machines reach it, and gamePort is where the
     * gateway sends players (0 if it's not a worker). Format has to be the same on both sides.
     */
    record Hello(long format, String role, String name, String host, int port, int gamePort) implements Message {}

    /** The answer to a question that needs no data. */
    record Answer(boolean ok) implements Message {}

    // ---- Master and workers ----

    /** The first thing a worker gets from the master. Every worker has its own number, from 0. */
    record Welcome(int number, long leaseMillis, long marginMillis, int smallestSide, Region area) implements Message {}

    /** Asks for more time for these leases, and says how it's going. Answered with Renewed. */
    record Renew(List<Long> versions, Stats stats) implements Message {}

    /** The leases that got more time. The others aren't the worker's anymore. Now is what the master's clock said. */
    record Renewed(List<Long> versions, long now) implements Message {}

    /** What time is it? As small as possible, because only a fast answer says it exactly. Answered with Time. */
    record AskTime() implements Message {}

    record Time(long now) implements Message {}

    record Grant(Lease lease, long grantedAt) implements Message {}

    /** Get ready for a change. Answered with Ready. */
    record Prepare(Change change) implements Message {}

    /** If it isn't ok, why says what's wrong, for whoever reads the master's log. */
    record Ready(long change, boolean ok, String why) implements Message {}

    record Commit(long change) implements Message {}

    record Cancel(long change) implements Message {}

    /** The worker has loaded the lease's region and runs it. */
    record Running(long version) implements Message {}

    /** Everything was taken off this worker, so it can turn itself off. */
    record TurnOff() implements Message {}

    /** Another machine with the same name is there already, so this one can't join. Why is for whoever runs it. */
    record Refused(String why) implements Message {}

    /** Who runs what. Workers and gateways get a new one after every change. */
    record RoutingMap(long number, List<Lease> leases, List<Worker> workers) implements Message {}

    record Worker(String name, String host, int port, int gamePort) {}

    /** Load is how many milliseconds a tick takes. Memory is in bytes. */
    record Stats(double tps, double load, double cpu, long heapUsed, long heapMax, long memoryUsed, long memoryTotal,
            long diskFree, long networkBytes, List<Online> players, List<Busy> regions) {}

    /** X and z are the block they're on. The gateway doesn't say that, so it's 0 there. */
    record Online(UUID id, String name, int ping, int x, int z) {}

    /**
     * How busy one region is. The last two say where in it: how many microseconds of each tick every row of chunks
     * takes, from west to east and from north to south. Both add up to the same.
     */
    record Busy(long version, int players, int entities, int chunks, int[] fromWest, int[] fromNorth) {}

    // ---- The lease map ----

    /** Who runs what right now, for someone who only looks. Answered with Leases. */
    record AskLeases() implements Message {}

    record Leases(Region area, List<LeaseBox> boxes, List<Owner> owners, List<Online> players) implements Message {}

    /** Loading: the worker has the lease, but not all of its chunks yet. Nobody: the lease ran out, for example after a crash. */
    enum LeaseState { RUNS, LOADING, CHANGING, NOBODY }

    /** Millis is how much of each tick the region takes. */
    record LeaseBox(Lease lease, LeaseState state, int players, double millis) {}

    record Owner(String worker, boolean online, double tps, double load) {}

    // ---- Storage ----

    enum Kind { BLOCKS, ENTITIES, POI }

    /**
     * From now on only this lease may save in its region. Waits this long for the old owner to seal it first.
     * Answer: false if a newer lease is there already.
     */
    record OpenLease(Lease lease, long waitMillis) implements Message {}

    /** All of these are kept or none. Answer: false if the lease isn't the newest one for them. */
    record SaveChunks(long version, List<Piece> pieces) implements Message {}

    /** Data is exactly what goes into a region file. Without any, the piece is taken out. */
    record Piece(Kind kind, ChunkPos chunk, byte compression, byte[] data) {}

    /** The owner saved everything and won't save again. */
    record Seal(long version) implements Message {}

    /** Answered with Loaded. */
    record LoadChunk(Kind kind, ChunkPos chunk) implements Message {}

    record Loaded(boolean found, byte compression, byte[] data) implements Message {}

    /** What a server needs to know about the world before it starts. Answered with World. */
    record LoadWorld() implements Message {}

    /** Minecraft's own files with the seed, the start, the rules, the time and the weather, and a number that says which world it is. */
    record World(List<WorldFile> files, UUID id) implements Message {}

    /** The path is inside the world folder, with a / between the parts. */
    record WorldFile(String path, byte[] data) {}

    /** Answered with PlayerData. */
    record LoadPlayer(UUID player) implements Message {}

    record PlayerData(boolean found, Spot spot, byte[] data) implements Message {}

    /** Only the last worker that claimed a player may save it. Answered with Claimed. */
    record ClaimPlayer(UUID player) implements Message {}

    record Claimed(long turn) implements Message {}

    record SavePlayer(UUID player, long turn, Spot spot, byte[] data) implements Message {}

    record Spot(Dimension dimension, double x, double y, double z, float yaw, float pitch) {}

    // ---- Between workers ----

    /**
     * "Tell me about every change in this chunk." Answered once everything before that is in the journal, so
     * loading it from there and then applying the changes gives exactly what the owner has. Hold keeps the chunk
     * loaded and running at the owner, for a player who's close to it on this side.
     */
    record Watch(ChunkPos chunk, boolean hold) implements Message {}

    record Unwatch(ChunkPos chunk) implements Message {}

    /** From the owner: what these blocks are now. */
    record Blocks(ChunkPos chunk, int[] positions, int[] states) implements Message {}

    /** To the owner: something on this side changed your blocks. It says no by sending back what they really are. */
    record AskBlocks(ChunkPos chunk, int[] positions, int[] before, int[] after) implements Message {}

    /** From the owner: mobs, items and players in the watched chunks, in Minecraft's own format. */
    record Entities(byte[] data) implements Message {}

    /** Something walked, fell or flew into the other worker's land. It's that worker's once the answer is yes. */
    record TakeEntity(ChunkPos chunk, byte[] data) implements Message {}

    /** A player here hit something that the other worker runs. */
    record Hit(int entity, int attacker, float damage) implements Message {}

    /** For everyone on every worker. Text is Minecraft's JSON. */
    record Say(String text) implements Message {}

    /** One worker tells the others what time it is, so day, night and rain are the same everywhere. */
    record Clock(long dayTime, boolean raining, boolean thundering) implements Message {}

    /** Everyone who's on this worker, for the player list. */
    record PlayerList(List<Profile> players) implements Message {}

    record Profile(UUID id, String name, List<Property> properties) {}

    record Property(String name, String value, String signature) {}

    // ---- Moving a player ----
    //
    // 1. The old worker sends TakePlayer to the new one, and Move to the gateway.
    // 2. The gateway joins the new worker in the background, and tells the old one when it's ready (MoveReady).
    // 3. The old worker stops the player and sends TakePlayer again, now with the final state.
    // 4. The new worker says "go" on the player's own connection, and the gateway switches at exactly that point.

    record TakePlayer(UUID player, Spot spot, byte[] data, boolean last) implements Message {}

    record Move(UUID player, String worker) implements Message {}

    record MoveReady(UUID player) implements Message {}

    record MoveFailed(UUID player) implements Message {}

    /** The player's worker is gone. Get ready with what's in storage, but at this spot. */
    record RecoverPlayer(UUID player, Spot spot) implements Message {}

    /** There's no old worker to wait for, so go on with what you have. */
    record StartPlayer(UUID player) implements Message {}
}
