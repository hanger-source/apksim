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

  private static final String[] STATUS = {"VmRSS:", "RssAnon:"};

  static long residentBytes() {
    if (HostOs.MAC) return HeapTrim.residentBytes();
    return linuxStatusBytes(false);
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
   * Private anonymous bytes, excluding shared file-backed pages: phys_footprint on macOS, RssAnon from
   * /proc/self/status on Linux (falling back to VmRSS). Used by NativeMemory so Linux image scrolling triggers GC.
   */
  static long anonBytes() {
    return HostOs.MAC ? bytes() : linuxStatusBytes(true);
  }

  private static long linuxStatusBytes(boolean anonymous) {
    long[] kb = {-1, -1};
    try {
      DevicePaths.readProcLines(Path.of("/proc/self/status"), STATUS, kb);
    } catch (java.io.IOException e) {
      return -1;
    }
    long value = anonymous && kb[1] >= 0 ? kb[1] : kb[0];
    return value < 0 ? -1 : value * 1024;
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
    if (!HostOs.MAC) return 1;
    int v = HeapTrim.sysctlInt("kern.memorystatus_vm_pressure_level");
    return v > 0 ? v : 1;
  }

  /**
   * Whether the machine (or its container) is short of memory, for a standby to give way: macOS's memory pressure
   * above normal; on Linux, memory still to be had below a tenth of the limit, and below 256 MB. A test level
   * ({@code -Dapksim.test.pressureFile}) above 1 answers yes on either.
   */
  public static boolean memoryShort() {
    // The test level (pressure) counts on Linux too: scripts/standby-memory-check.sh sets it for serve and standbys.
    if (HostOs.MAC || System.getProperty("apksim.test.pressureFile") != null) return pressure() > 1;
    long[] m = linuxMemory();
    if (m == null) return false;
    long free = m[0], total = m[1];
    return free < total / 10 && free < 256L << 20;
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
      long avail = -1, total = -1;
      for (String line : Files.readAllLines(Path.of("/proc/meminfo"))) {
        if (line.startsWith("MemAvailable:")) avail = Long.parseLong(line.replaceAll("[^0-9]", "")) << 10;
        else if (line.startsWith("MemTotal:")) total = Long.parseLong(line.replaceAll("[^0-9]", "")) << 10;
      }
      return avail >= 0 && total > 0 ? new long[] {avail, total} : null;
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
