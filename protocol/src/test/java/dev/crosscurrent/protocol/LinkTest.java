package dev.crosscurrent.protocol;

import static org.junit.jupiter.api.Assertions.*;

import dev.crosscurrent.secure.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;

@Timeout(20)
class LinkTest {
    private final List<Message> arrived = Collections.synchronizedList(new ArrayList<>());
    private final CountDownLatch closed = new CountDownLatch(1);
    private final Link.Handler echo = new Link.Handler() {
        @Override public void message(Link link, Message m) { arrived.add(m); }
        @Override public CompletableFuture<? extends Message> asked(Link link, Message q) {
            if (q instanceof Message.Seal) return new CompletableFuture<>(); // Never answers.
            if (q instanceof Message.TurnOff) throw new IllegalStateException("on purpose");
            return CompletableFuture.supplyAsync(() -> new Message.Claimed(((Message.ClaimPlayer) q).player().getLeastSignificantBits()));
        }
        @Override public void closed(Link link) { closed.countDown(); }
    };
    private final Link.Handler quiet = (link, m) -> {};
    private final BlockingQueue<Link> servers = new LinkedBlockingQueue<>();
    private final ClusterKey key = ClusterKey.random();
    private ServerSocket server;

    private SecureConnection knock(ClusterKey with) throws IOException {
        return SecureConnection.connect(new Address("127.0.0.1", server.getLocalPort()), with, SecureConnection.MACHINES);
    }

    private Link connect() throws IOException {
        server = Links.listen(new Address("127.0.0.1", 0), key, () -> Links.me("master", "m", new Address("127.0.0.1", 1), 0), echo, servers::add);
        return Link.open(knock(key), Links.me("worker", "w", new Address("127.0.0.1", 2), 3), quiet).start();
    }

    @AfterEach
    void stop() throws IOException { if (server != null) server.close(); }

    @Test
    void messagesStayInOrderAndAnswersFindTheirQuestion() throws Exception {
        Link link = connect();
        assertEquals("m", link.other().name());
        assertEquals(3, servers.take().other().gamePort());
        List<CompletableFuture<Message>> answers = new ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            link.send(new Message.Running(i));
            answers.add(link.ask(new Message.ClaimPlayer(new UUID(0, i))));
        }
        for (int i = 0; i < 5000; i++) assertEquals(new Message.Claimed(i), answers.get(i).get());
        for (int i = 0; i < 5000; i++) assertEquals(new Message.Running(i), arrived.get(i));
    }

    @Test
    void nobodyWaitsForeverWhenItCloses() throws Exception {
        Link link = connect();
        assertThrows(ExecutionException.class, () -> link.ask(new Message.TurnOff()).get());
        CompletableFuture<Message> never = link.ask(new Message.Seal(1));
        servers.take().close();
        assertThrows(ExecutionException.class, never::get);
        assertThrows(ExecutionException.class, () -> link.ask(new Message.Seal(2)).get());
        closed.await();
    }

    @Test
    void anotherVersionIsRefused() throws Exception {
        connect();
        Message.Hello old = new Message.Hello(Codec.FORMAT + 1, "worker", "old", "127.0.0.1", 0, 0);
        assertThrows(IOException.class, () -> Link.open(knock(key), old, quiet));
    }

    @Test
    void withoutTheKeyNobodyEvenGetsAName() throws Exception {
        connect();
        servers.take();
        assertThrows(IOException.class, () -> knock(ClusterKey.random()));
        assertNull(servers.poll(200, TimeUnit.MILLISECONDS));
    }

    @Test
    void itConnectsAgain() throws Exception {
        connect();
        servers.take();
        BlockingQueue<Link> mine = new LinkedBlockingQueue<>();
        try (Closeable keep = Links.keepConnected(new Address("127.0.0.1", server.getLocalPort()), key, () -> Links.me("worker", "w"), quiet, mine::add, () -> true)) {
            mine.take();
            servers.take().close();
            mine.take();
            assertTrue(servers.take().isOpen());
        }
    }
}
