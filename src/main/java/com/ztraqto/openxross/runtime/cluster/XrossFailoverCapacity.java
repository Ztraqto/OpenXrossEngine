package com.ztraqto.openxross.runtime.cluster;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;

/** Conservative admission only; resource usage after READY still depends on the application/Guilds. */
public final class XrossFailoverCapacity {
    private XrossFailoverCapacity() {}
    public static boolean canStart(int reserveMiB) {
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long free = -1;
        var os = ManagementFactory.getOperatingSystemMXBean();
        if (os instanceof com.sun.management.OperatingSystemMXBean extended) free = extended.getFreeMemorySize();
        // Explicitly honor Linux container limits as well as the JVM heap ceiling.
        for (String[] pair : new String[][]{{"/sys/fs/cgroup/memory.max","/sys/fs/cgroup/memory.current"},
                {"/sys/fs/cgroup/memory/memory.limit_in_bytes","/sys/fs/cgroup/memory/memory.usage_in_bytes"}}) {
            if (!Files.isRegularFile(Path.of(pair[0]))) continue;
            try {
                String maximum = Files.readString(Path.of(pair[0])).trim();
                if (maximum.equals("max")) continue;
                long limit = Long.parseLong(maximum), used = Long.parseLong(Files.readString(Path.of(pair[1])).trim());
                if (limit > 0 && used >= 0 && limit < Long.MAX_VALUE / 2)
                    free = free < 0 ? Math.max(0,limit-used) : Math.min(free,Math.max(0,limit-used));
            } catch (Exception unknown) { return false; }
        }
        return allows(heap.getMax(),heap.getUsed(),free,reserveMiB);
    }
    static boolean allows(long heapMaximum,long heapUsed,long freePhysical,int reserveMiB) {
        long reserve = reserveMiB * 1024L * 1024L;
        return reserveMiB > 0 && heapMaximum > 0 && heapUsed >= 0 && heapMaximum - heapUsed >= reserve
                && freePhysical >= reserve + 128L * 1024 * 1024;
    }
}
