package dev.crosscurrent.master;

import static org.junit.jupiter.api.Assertions.*;

import dev.crosscurrent.core.*;
import dev.crosscurrent.link.*;
import dev.crosscurrent.protocol.*;
import java.io.*;
import java.net.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** The real program with real connections: one pretend worker, and a pretend GUI that reads what yours reads. */
@Timeout(30)
class MasterTest {
    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); }
    }

    @Test
    void aWorkerGetsLandAndTheGuiSeesIt(@TempDir Path folder) throws Exception {
        Region area = Region.between(Dimension.OVERWORLD, 0, 0, 15, 15);
        int port = freePort();
        int guiPort = freePort();
        BlockingQueue<Message> arrived = new LinkedBlockingQueue<>();
        try (Master master = new Master(folder.resolve("state"), area, Master.cut(area, 8, 16), port, guiPort);
             Socket gui = new Socket(InetAddress.getLoopbackAddress(), guiPort)) {
            Link link = Link.open(new Socket(InetAddress.getLoopbackAddress(), port), Links.me("worker", "worker-a", 1, 2), (l, m) -> arrived.add(m)).start();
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
            Message.Stats stats = Vitals.of(20, 7.5, 1000, List.of(new Message.Online(id, "Someone", 12)), List.of(new Message.Busy(mine.getFirst().version(), 1, 2, 3)));
            Message.Renewed renewed = (Message.Renewed) link.ask(new Message.Renew(mine.stream().map(Lease::version).toList(), stats)).get();
            assertEquals(2, renewed.versions().size());

            DataInputStream in = new DataInputStream(new BufferedInputStream(gui.getInputStream()));
            assertEquals(Wire.HEADER, in.readInt());
            new DataOutputStream(gui.getOutputStream()).writeUTF("/region info overworld.0.0");
            List<String> log = new ArrayList<>();
            ClusterSnapshot s;
            do {
                s = Wire.read(in);
                for (ClusterSnapshot.LogLine l : s.newLog()) log.add(l.text());
            } while (s.players().isEmpty() || s.workers().getFirst().healthy() < 2 || log.stream().noneMatch(l -> l.contains("blocks 0, 0 to 127, 255, 1 players, worker-a")));
            assertEquals(new ClusterSnapshot.Player("Someone", "worker-a", 12), s.players().getFirst());
            assertEquals(List.of("master", "worker-a"), s.machines().stream().map(ClusterSnapshot.Machine::name).toList());
            assertEquals(7.5, s.workers().getFirst().mspt());
            assertTrue(s.commands().isComplete("/region move overworld.8.0 worker-a"));
            link.close();
        }
        assertEquals(2, State.read(folder.resolve("state"), 0).leases().size());
    }
}
