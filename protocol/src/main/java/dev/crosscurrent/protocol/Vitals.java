package dev.crosscurrent.protocol;

import com.sun.management.OperatingSystemMXBean;
import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.List;

/**
 * How this program is doing, for the master. CPU and memory are what this program uses, not the whole computer,
 * so they still make sense when several run on one computer.
 */
public final class Vitals {
    private static final OperatingSystemMXBean SYSTEM = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

    private Vitals() {}

    public static Message.Stats of(double tps, double load, long networkBytes, List<Message.Online> players, List<Message.Busy> regions) {
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long other = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage().getUsed();
        return new Message.Stats(tps, load, Math.max(0, SYSTEM.getProcessCpuLoad()), heap.getUsed(), heap.getMax(),
                heap.getCommitted() + other, SYSTEM.getTotalMemorySize(), new File(".").getUsableSpace(), networkBytes, players, regions);
    }
}
