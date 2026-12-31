package dev.crosscurrent.journal;

import static org.junit.jupiter.api.Assertions.*;

import dev.crosscurrent.core.*;
import dev.crosscurrent.protocol.*;
import dev.crosscurrent.secure.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

@Timeout(20)
class JournalServerTest {
    private static final Region LAND = Region.between(Dimension.OVERWORLD, 0, 0, 7, 7);
    private static final ChunkPos CHUNK = new ChunkPos(Dimension.OVERWORLD, 1, 2);

    @TempDir Path folder;
    private final ClusterKey key = ClusterKey.random();
    private JournalServer server;
    private Link a;
    private Link b;

    @BeforeEach
    void start() throws Exception {
        server = new JournalServer(folder.resolve("journal"), folder.resolve("server"), "storage", new Address("127.0.0.1", 0), key);
        a = connect("a");
        b = connect("b");
    }

    @AfterEach
    void stop() throws Exception {
        a.close();
        b.close();
        server.close();
    }

    private Link connect(String name) throws Exception {
        return Link.open(SecureConnection.connect(new Address("127.0.0.1", server.port()), key, SecureConnection.MACHINES), Links.me("worker", name), (link, m) -> {}).start();
    }

    @Test
    void workersGetWhatTheWorldStartsWith() throws Exception {
        Path world = java.nio.file.Files.createDirectories(folder.resolve("server").resolve("world"));
        java.nio.file.Files.write(world.resolve("level.dat"), new byte[] {1, 2, 3});
        String rules = "dimensions/minecraft/overworld/data/minecraft/game_rules.dat";
        java.nio.file.Files.createDirectories(world.resolve(rules).getParent());
        java.nio.file.Files.write(world.resolve(rules), new byte[] {4});
        Message.World first = (Message.World) a.ask(new Message.LoadWorld()).get();
        assertEquals(List.of("level.dat", rules), first.files().stream().map(Message.WorldFile::path).toList());
        assertArrayEquals(new byte[] {1, 2, 3}, first.files().get(0).data());
        assertArrayEquals(new byte[] {4}, first.files().get(1).data());
        assertEquals(first.id(), ((Message.World) b.ask(new Message.LoadWorld()).get()).id(), "It stays the same world");
    }

    private static Message save(long version, String text) {
        return new Message.SaveChunks(version, List.of(new Message.Piece(Message.Kind.BLOCKS, CHUNK, ChunkData.NONE, text.getBytes())));
    }

    private static String load(Link link) throws Exception {
        Message.Loaded l = (Message.Loaded) link.ask(new Message.LoadChunk(Message.Kind.BLOCKS, CHUNK)).get();
        return l.found() ? new String(l.data()) : null;
    }

    @Test
    void theNewOwnerWaitsForTheOldOnesLastSave() throws Exception {
        assertNull(load(a));
        assertTrue(a.askOk(new Message.OpenLease(new Lease(1, LAND, "a"), 5_000)).get());
        assertTrue(a.askOk(save(1, "first")).get());
        CompletableFuture<Boolean> open = b.askOk(new Message.OpenLease(new Lease(2, LAND, "b"), 5_000));
        Thread.sleep(100);
        assertFalse(open.isDone());
        assertTrue(a.askOk(save(1, "last")).get());
        assertTrue(a.askOk(new Message.Seal(1)).get());
        assertTrue(open.get());
        assertEquals("last", load(b));
        assertFalse(a.askOk(save(1, "too late")).get());
        assertTrue(b.askOk(save(2, "new")).get());
        assertEquals("new", load(a));
        server.compact();
        assertEquals("new", load(a));
    }

    /** A crashed worker never seals, and must not get its saves in after someone else took over. */
    @Test
    void aCrashedOwnerDoesntBlockTheLand() throws Exception {
        assertTrue(a.askOk(new Message.OpenLease(new Lease(1, LAND, "a"), 0)).get());
        assertTrue(a.askOk(save(1, "before the crash")).get());
        assertTrue(b.askOk(new Message.OpenLease(new Lease(2, LAND, "b"), 200)).get());
        assertEquals("before the crash", load(b));
        assertFalse(a.askOk(save(1, "woke up again")).get());
        assertFalse(a.askOk(new Message.OpenLease(new Lease(1, LAND, "a"), 0)).get());
    }

    @Test
    void nobodyWaitsForSomeoneWhosGone() throws Exception {
        assertTrue(a.askOk(new Message.OpenLease(new Lease(1, LAND, "a"), 0)).get());
        assertTrue(a.askOk(save(1, "before the crash")).get());
        a.close();
        long start = System.nanoTime();
        assertTrue(b.askOk(new Message.OpenLease(new Lease(2, LAND, "b"), 20_000)).get());
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
        assertEquals("before the crash", load(b));
    }

    /** After a cut, the old lease is bigger than the new one. It only counts where nobody newer is. */
    @Test
    void aCutLeaseDoesntCountWhereANewerOneIs() throws Exception {
        Region half = LAND.splitAtX(4).get(0);
        assertTrue(a.askOk(new Message.OpenLease(new Lease(1, LAND, "a"), 0)).get());
        a.close(); // It crashes before it could seal that, and comes back.
        assertTrue(b.askOk(new Message.OpenLease(new Lease(2, half, "b"), 20_000)).get());
        a = connect("a");
        b.close();
        try (Link c = connect("c")) {
            long start = System.nanoTime();
            assertTrue(c.askOk(new Message.OpenLease(new Lease(3, half, "c"), 20_000)).get());
            assertTrue(System.nanoTime() - start < 5_000_000_000L, "Nobody who's still there can save this half");
            // But the other half is still a's, so that one waits.
            CompletableFuture<Boolean> other = c.askOk(new Message.OpenLease(new Lease(4, LAND.splitAtX(4).get(1), "c"), 20_000));
            Thread.sleep(1500);
            assertFalse(other.isDone());
            assertTrue(a.askOk(new Message.Seal(1)).get());
            assertTrue(other.get());
        }
    }

    @Test
    void onlyTheLastClaimSavesAPlayer() throws Exception {
        UUID player = new UUID(1, 2);
        Message.Spot spot = new Message.Spot(Dimension.NETHER, 1.5, 64, -3.25, 90, -10);
        assertFalse(((Message.PlayerData) a.ask(new Message.LoadPlayer(player)).get()).found());
        long first = ((Message.Claimed) a.ask(new Message.ClaimPlayer(player)).get()).turn();
        assertTrue(a.askOk(new Message.SavePlayer(player, first, spot, new byte[] {1})).get());
        long second = ((Message.Claimed) b.ask(new Message.ClaimPlayer(player)).get()).turn();
        assertFalse(a.askOk(new Message.SavePlayer(player, first, spot, new byte[] {2})).get());
        assertTrue(b.askOk(new Message.SavePlayer(player, second, spot, new byte[] {3})).get());
        Message.PlayerData data = (Message.PlayerData) a.ask(new Message.LoadPlayer(player)).get();
        assertArrayEquals(new byte[] {3}, data.data());
        assertEquals(spot, data.spot());
    }
}
