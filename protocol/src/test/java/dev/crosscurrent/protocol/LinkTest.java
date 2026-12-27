package dev.crosscurrent.protocol;

import static org.junit.jupiter.api.Assertions.*;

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
    private ServerSocket server;

    private Link connect() throws IOException {
        server = Links.listen(0, () -> Links.me("master", "m", 1, 0), echo, servers::add);
        return Link.open(new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort()), Links.me("worker", "w", 2, 3), quiet).start();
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
        assertThrows(IOException.class, () -> Link.open(new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort()), old, quiet));
    }

    @Test
    void itConnectsAgain() throws Exception {
        connect();
        servers.take();
        BlockingQueue<Link> mine = new LinkedBlockingQueue<>();
        try (Closeable keep = Links.keepConnected("127.0.0.1", server.getLocalPort(), () -> Links.me("worker", "w", 2, 3), quiet, mine::add, () -> true)) {
            mine.take();
            servers.take().close();
            mine.take();
            assertTrue(servers.take().isOpen());
        }
    }
}
