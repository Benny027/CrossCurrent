package dev.crosscurrent.master;

import static org.junit.jupiter.api.Assertions.*;

import dev.crosscurrent.core.*;
import dev.crosscurrent.link.*;
import dev.crosscurrent.protocol.*;
import dev.crosscurrent.secure.*;
import java.io.*;
import java.net.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** The real program with real connections: one pretend worker, and a pretend GUI that reads what yours reads. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // Reading from a connection can't be interrupted.
class MasterTest {
    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); }
    }

    @Test
    void aWorkerGetsLandAndTheGuiSeesIt(@TempDir Path folder) throws Exception {
        Region area = Region.between(Dimension.OVERWORLD, 0, 0, 15, 15);
        Address at = new Address("127.0.0.1", freePort());
        Address guiAt = new Address("127.0.0.1", freePort());
        ClusterKey key = ClusterKey.random();
        BlockingQueue<Message> arrived = new LinkedBlockingQueue<>();
        try (Master master = new Master(folder.resolve("state"), area, Master.cut(area, 8, 16), at, guiAt, key);
             SecureConnection gui = SecureConnection.connect(guiAt, key, SecureConnection.GUI)) {
            assertThrows(IOException.class, () -> SecureConnection.connect(guiAt, ClusterKey.random(), SecureConnection.GUI), "Anyone could move land then");
            Link link = Link.open(SecureConnection.connect(at, key, SecureConnection.MACHINES), Links.me("worker", "worker-a", new Address("127.0.0.1", 1), 2), (l, m) -> arrived.add(m)).start();
            Message.Welcome welcome = (Message.Welcome) arrived.take();
            assertEquals(area, welcome.area());
            List<Lease> mine = new ArrayList<>();
            while (mine.size() < 2) {
                Message m = arrived.poll(500, TimeUnit.MILLISECONDS);
                if (m instanceof Message.Grant g) mine.add(g.lease());
                if (m == null) link.ask(new Message.Renew(List.of(), Vitals.of(20, 0, 0, List.of(), List.of()))).get(); // Only workers that answer get land.
            }
            for (Lease l : mine) link.send(new Message.Running(l.version()));
            UUID id = new UUID(1, 2);
            Message.Stats stats = Vitals.of(20, 7.5, 1000, List.of(new Message.Online(id, "Someone", 12, 40, 200)), List.of(new Message.Busy(mine.getFirst().version(), 1, 2, 3, new int[0], new int[0])));
            Message.Renewed renewed = (Message.Renewed) link.ask(new Message.Renew(mine.stream().map(Lease::version).toList(), stats)).get();
            assertEquals(2, renewed.versions().size());
            assertEquals(System.currentTimeMillis(), renewed.now(), 1_000);

            DataInputStream in = new DataInputStream(new BufferedInputStream(gui.in()));
            assertEquals(Wire.HEADER, in.readInt());
            new DataOutputStream(gui.out()).writeUTF("/region info overworld.0.0");
            List<String> log = new ArrayList<>();
            ClusterSnapshot s;
            do {
                s = Wire.read(in);
                for (ClusterSnapshot.LogLine l : s.newLog()) log.add(l.text());
            } while (s.players().isEmpty() || s.workers().getFirst().healthy() < 2 || log.stream().noneMatch(l -> l.contains("blocks 0, 0 to 127, 255, 1 players, 0.0 ms, worker-a")));
            assertEquals(new ClusterSnapshot.Player("Someone", "worker-a", 12), s.players().getFirst());
            assertEquals(List.of("master", "worker-a"), s.machines().stream().map(ClusterSnapshot.Machine::name).toList());
            assertEquals(7.5, s.workers().getFirst().mspt());
            assertTrue(s.commands().isComplete("/region move overworld.8.0 worker-a"));

            // The lease map asks for the same, and doesn't become one of the machines.
            Link map = Link.open(SecureConnection.connect(at, key, SecureConnection.MACHINES), Links.me("map", "leasemap"), (l, m) -> {}).start();
            Message.Leases leases = (Message.Leases) map.ask(new Message.AskLeases()).get();
            assertEquals(area, leases.area());
            assertEquals(Set.copyOf(mine), Set.copyOf(leases.boxes().stream().map(Message.LeaseBox::lease).toList()));
            assertTrue(leases.boxes().stream().allMatch(b -> b.state() == Message.LeaseState.RUNS), leases.boxes().toString());
            assertEquals(List.of(new Message.Online(id, "Someone", 12, 40, 200)), leases.players());
            assertEquals(List.of(new Message.Owner("worker-a", true, 20, 7.5)), leases.owners());
            assertEquals(2, Wire.read(in).machines().size());
            map.close();
            link.close();
        }
        assertEquals(2, State.read(folder.resolve("state"), 0).leases().size());
    }

    private static void relay(ServerSocket from, Address to) {
        try {
            Socket in = from.accept();
            Socket out = new Socket();
            out.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            out.connect(new InetSocketAddress(to.inet(), to.port()));
            Thread.ofPlatform().daemon().start(() -> pass(in, out));
            pass(out, in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void pass(Socket from, Socket to) {
        try (from; to) {
            from.getInputStream().transferTo(to.getOutputStream());
        } catch (IOException e) {
            // One of them hung up.
        }
    }

    /** Someone copied a worker's folder to another computer and left the old one on. */
    @Test
    void twoComputersCantBeTheSameWorker(@TempDir Path folder) throws Exception {
        String here = NetworkInterface.networkInterfaces().flatMap(NetworkInterface::inetAddresses).filter(InetAddress::isSiteLocalAddress)
                .map(InetAddress::getHostAddress).findFirst().orElse(null);
        Assumptions.assumeTrue(here != null, "This computer isn't in a network");
        Region area = Region.between(Dimension.OVERWORLD, 0, 0, 7, 7);
        ClusterKey key = ClusterKey.random();
        Address at = new Address(here, freePort());
        try (Master master = new Master(folder.resolve("state"), area, List.of(area), at, new Address("127.0.0.1", freePort()), key)) {
            BlockingQueue<Message> first = new LinkedBlockingQueue<>();
            BlockingQueue<Message> second = new LinkedBlockingQueue<>();
            Link a = Link.open(SecureConnection.connect(at, key, SecureConnection.MACHINES), Links.me("worker", "worker-a"), (l, m) -> first.add(m)).start();
            assertInstanceOf(Message.Welcome.class, first.take());
            // Through a relay it comes from another address, which is as good as another computer.
            try (ServerSocket relay = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                Thread.ofPlatform().daemon().start(() -> relay(relay, at));
                BlockingQueue<Message> copy = new LinkedBlockingQueue<>();
                Link b = Link.open(SecureConnection.connect(new Address("127.0.0.1", relay.getLocalPort()), key, SecureConnection.MACHINES), Links.me("worker", "worker-a"), (l, m) -> copy.add(m)).start();
                String why = assertInstanceOf(Message.Refused.class, copy.take()).why();
                assertTrue(why.contains("already a worker-a on " + here), why);
                for (int i = 0; i < 200 && b.isOpen(); i++) Thread.sleep(20);
                assertFalse(b.isOpen());
                assertTrue(a.isOpen(), "The first one isn't bothered");
            }
            Link again = Link.open(SecureConnection.connect(at, key, SecureConnection.MACHINES), Links.me("worker", "worker-a"), (l, m) -> second.add(m)).start();
            assertInstanceOf(Message.Welcome.class, second.take(), "The same computer may connect again");
            assertTrue(again.isOpen());
            for (int i = 0; i < 100 && a.isOpen(); i++) Thread.sleep(20);
            assertFalse(a.isOpen());
        }
    }
}
