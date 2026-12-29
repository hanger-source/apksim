package dev.apksim;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * This process's memory as the system counts it, for `stats` and scripts/bench.py. On macOS the physical footprint
 * (what Activity Monitor and `footprint PID` show: dirty and compressed memory, the figure memory pressure acts on),
 * read via JNI {@code proc_pid_rusage} in {@code libheaptrim}; on Linux the resident set (VmRSS). Uses JNI rather than
 * {@code java.lang.foreign.Linker} so standbys and apps without OpenGL ES never load ~320 FFM/classfile classes.
 */
public final class Footprint {
  private Footprint() {}

  /** Bytes, or -1 if it cannot be read. */
  static long bytes() {
    try {
      return HostOs.MAC ? HeapTrim.physFootprint() : residentBytes();
    } catch (Throwable e) {
      return -1;
    }
  }

  private static final String[] RSS = {"VmRSS:"};
  private static final String[] PRIVATE = {"RssAnon:", "VmSwap:"};

  static long residentBytes() {
    return HostOs.MAC ? HeapTrim.residentBytes() : statusBytes(RSS);
  }

  /**
   * Growth that an idle collection can address. Clean pages faulted in from an APK, DEX or a shared
   * framework count towards Linux RSS but are reclaimable by the kernel. Count private anonymous pages
   * including swap, so reading them back does not look like another allocation. The Mac's physical
   * footprint already excludes clean mappings and counts compressed private pages.
   */
  static long collectionBytes() {
    return HostOs.MAC ? bytes() : statusBytes(PRIVATE);
  }

  private static long statusBytes(String[] fields) {
    long[] kb = new long[fields.length];
    java.util.Arrays.fill(kb, -1);
    try {
      DevicePaths.readProcLines(Path.of("/proc/self/status"), fields, kb);
    } catch (java.io.IOException e) {
      return -1;
    }
    long sum = 0;
    for (long value : kb) {
      if (value < 0) return -1;
      sum += value;
    }
    return sum * 1024;
  }

  /** One sample for Android's memory APIs, in KiB. Keep the more expensive rollup off the frame and GC paths. */
  record Usage(int pss, int rss, int privateClean, int privateDirty, int swapPss) {}

  private static final String[] ROLLUP = {"Pss:", "Rss:", "Private_Clean:", "Private_Dirty:", "SwapPss:"};

  static Usage usage() {
    if (HostOs.MAC) {
      // Darwin has no proportional-set accounting. Report private physical footprint as before.
      int privateKb = (int) (HeapTrim.physFootprint() >> 10);
      int rssKb = (int) (residentBytes() >> 10);
      if (privateKb < 0 || rssKb < 0) return null;
      return new Usage(privateKb, rssKb, 0, privateKb, 0);
    }
    long[] kb = {-1, -1, 0, 0, 0};
    try {
      DevicePaths.readProcLines(Path.of("/proc/self/smaps_rollup"), ROLLUP, kb);
    } catch (java.io.IOException e) {
      return null;
    }
    if (kb[0] < 0 || kb[1] < 0) return null;
    return new Usage((int) kb[0], (int) kb[1], (int) kb[2], (int) kb[3], (int) kb[4]);
  }

  /**
   * Growth to charge against the native allocation budget. Linux RssAnon includes HotSpot's Java
   * heap and code caches. A large Java array followed by one small bitmap would trigger a full
   * collection even with no native garbage. The allocator includes large malloc-backed mappings.
   */
  static long nativeAllocationBytes() {
    return HostOs.MAC ? bytes() : HeapTrim.mallocBytes()[0];
  }

  /** The system's memory pressure: 1 normal, 2 warning, 4 critical (macOS's levels); 1 where it cannot be read. */
  static int pressure() {
    // For scripts/check-memory-pressure.sh: the level is the number in this file, read at each call.
    String test = System.getProperty("apksim.test.pressureFile");
    if (test != null) {
      try {
        return Integer.parseInt(java.nio.file.Files.readString(Path.of(test)).trim());
      } catch (Exception e) {
        return 1;
      }
    }
    if (HostOs.MAC) {
      int v = HeapTrim.sysctlInt("kern.memorystatus_vm_pressure_level");
      return v > 0 ? v : 1;
    }
    return linuxPressure(linuxMemory());
  }

  /** Warn only below both 10% of the host or container limit and 256 MiB. */
  static int linuxPressure(long[] memory) {
    return memory != null && memory[0] < memory[1] / 10 && memory[0] < (256L << 20) ? 2 : 1;
  }

  /** Standbys and active instances respond to the same pressure signal. */
  public static boolean memoryShort() {
    return pressure() > 1;
  }

  /**
   * Memory still to be had, in percent of the machine's (or the container's): macOS's {@code kern.memorystatus_level},
   * the figure its memory pressure follows; on Linux by {@link #linuxMemory}'s rule. 100 where it cannot be read.
   */
  static int availablePercent() {
    if (HostOs.MAC) {
      int v = HeapTrim.sysctlInt("kern.memorystatus_level");
      return v >= 0 ? v : 100;
    }
    long[] m = linuxMemory();
    return m == null ? 100 : (int) (100 * m[0] / m[1]);
  }

  private static final String[] MEMINFO = {"MemAvailable:", "MemTotal:"};

  /** {free, total} bytes on Linux by the rule above, or null when neither cgroup nor /proc says. */
  static long[] linuxMemory() {
    try {
      long[] cg = cgroupMemory(Path.of("/sys/fs/cgroup/memory.max"), Path.of("/sys/fs/cgroup/memory.current"),
          Path.of("/sys/fs/cgroup/memory.stat"), "inactive_file");
      if (cg == null) {
        cg = cgroupMemory(Path.of("/sys/fs/cgroup/memory/memory.limit_in_bytes"),
            Path.of("/sys/fs/cgroup/memory/memory.usage_in_bytes"), Path.of("/sys/fs/cgroup/memory/memory.stat"),
            "total_inactive_file");
      }
      if (cg != null) return cg;
      long[] kb = {-1, -1};
      DevicePaths.readProcLines(Path.of("/proc/meminfo"), MEMINFO, kb);
      return kb[0] >= 0 && kb[1] > 0 ? new long[] {kb[0] << 10, kb[1] << 10} : null;
    } catch (Exception e) {
      return null;
    }
  }

  /** A cgroup's {limit - (usage - inactive file cache), limit}, or null without a limit (max, or v1's huge number). */
  static long[] cgroupMemory(Path max, Path current, Path stat, String inactiveKey) throws java.io.IOException {
    if (!Files.isReadable(max) || !Files.isReadable(current)) return null;
    String lim = Files.readString(max).strip();
    if (lim.equals("max") || lim.isEmpty()) return null;
    long limit = Long.parseLong(lim);
    if (limit <= 0 || limit >= 1L << 60) return null;
    long used = Long.parseLong(Files.readString(current).strip());
    if (Files.isReadable(stat)) {
      for (String line : Files.readAllLines(stat)) {
        if (line.startsWith(inactiveKey + " ")) {
          used -= Long.parseLong(line.substring(inactiveKey.length() + 1).strip());
          break;
        }
      }
    }
    return new long[] {Math.max(0, limit - Math.max(0, used)), limit};
  }

  /** CPU time this process has used, in ms, or -1. */
  static long cpuMs() {
    return ProcessHandle.current().info().totalCpuDuration().map(java.time.Duration::toMillis).orElse(-1L);
  }
}
