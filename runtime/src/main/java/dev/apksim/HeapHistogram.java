package dev.apksim;

import java.lang.management.ManagementFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.management.ObjectName;

/** On-demand HotSpot object counts, even when the host cannot attach to this VM. */
final class HeapHistogram {
  private static final AtomicBoolean running = new AtomicBoolean();
  // HotSpot prints one row per class (separate loaders can share a name), followed by a Total row.
  private static final Pattern ROW = Pattern.compile(
      "(?m)^\\h*(?:(\\d+):|Total)\\h+(\\d+)\\h+(\\d+)(?:\\h+(\\S+)[^\\r\\n]*)?\\h*$");

  private HeapHistogram() {}

  static String command(String[] args) {
    boolean live = args.length == 3 && args[2].equals("live");
    if (args.length != 2 && !live) return Answers.failed("error: usage: memory objects [live]");
    if (!running.compareAndSet(false, true)) return Answers.failed("error: JVM histogram busy");
    long start = System.nanoTime();
    try {
      // The default GC.class_histogram requests a full GC. Use -all unless explicitly asked for live objects.
      String[] options = live ? new String[0] : new String[] {"-all"};
      String rows = (String) ManagementFactory.getPlatformMBeanServer().invoke(
          new ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram",
          new Object[] {options}, new String[] {String[].class.getName()});
      return encode(rows, live, start);
    } catch (Exception | LinkageError e) {
      return Answers.failed("error: JVM histogram unavailable (" + e.getClass().getSimpleName() + ")");
    } finally {
      running.set(false);
    }
  }

  private static String encode(String rows, boolean live, long start) {
    var runtime = ManagementFactory.getRuntimeMXBean();
    JsonOut out = new JsonOut(Math.min(rows.length(), 1 << 20)).obj()
        .kv("pid", ProcessHandle.current().pid())
        .kv("startedMs", runtime.getStartTime()).kv("uptimeMs", runtime.getUptime())
        .kv("live", live).key("classes").arr();
    Matcher m = ROW.matcher(rows);
    long instances = 0, bytes = 0;
    int rank = 0;
    while (m.find()) {
      long count = Long.parseLong(rows, m.start(2), m.end(2), 10);
      long size = Long.parseLong(rows, m.start(3), m.end(3), 10);
      if (m.start(1) < 0) {
        if (rank == 0 || count != instances || size != bytes) break;
        return out.endArr().kv("totalInstances", count).kv("totalBytes", size)
            .kv("elapsedMs", (System.nanoTime() - start) / 1_000_000).endObj().toString();
      }
      if (m.start(4) < 0 || Integer.parseInt(rows, m.start(1), m.end(1), 10) != ++rank) break;
      out.arr().str(m.group(4)).num(count).num(size).endArr();
      // One UTF-8 line, bounded even at three bytes per UTF-16 code unit. Never send a partial histogram.
      if (out.b.length() > (5 << 20)) return Answers.failed("error: JVM histogram too large");
      instances += count;
      bytes += size;
    }
    return Answers.failed("error: incomplete JVM histogram");
  }
}
