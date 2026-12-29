package dev.apksim;

import android.os.Debug;
import android.os.Process;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Properties;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowDebug;

/** Process memory shared by Debug and ActivityManager. Heap sizes are bytes, process accounting is KiB. */
@Implements(Debug.class)
public class ShadowSimDebug extends ShadowDebug {
  /** Debug.isDebuggerConnected delegates here, as do direct framework calls. */
  @Implements(value = dalvik.system.VMDebug.class, isInAndroidSdk = false)
  public static class Vm {
    private static final boolean SERVER;
    private static final Properties AGENT;

    static {
      String option = ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
          .filter(s -> s.startsWith("-agentlib:jdwp=") || s.startsWith("-Xrunjdwp:")
              || s.startsWith("-agentpath:") && s.contains("/libjdwp."))
          .findFirst().orElse(null);
      SERVER = option != null && option.matches(".*[=:,]server=y(,.*)?");
      AGENT = option == null ? null : agentProperties();
    }

    private static Properties agentProperties() {
      try {
        return (Properties) Class.forName("jdk.internal.vm.VMSupport").getMethod("getAgentProperties").invoke(null);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("Cannot read JDWP state from this JVM", e);
      }
    }

    @Implementation protected static boolean isDebuggingEnabled() { return AGENT != null; }

    @Implementation
    protected static boolean isDebuggerConnected() {
      if (AGENT == null) return false;
      // HotSpot publishes an address while listening, clears it during a
      // connection, and republishes on detach. An outbound agent has no
      // listener at all until it disconnects and clears the property.
      String address = AGENT.getProperty("sun.jdwp.listenerAddress");
      return SERVER ? "".equals(address) : address == null;
    }
  }

  @Implementation
  protected static long getNativeHeapSize() {
    long[] heap = HeapTrim.mallocBytes();
    return heap[0] + heap[1];
  }

  @Implementation
  protected static long getNativeHeapAllocatedSize() {
    return HeapTrim.mallocBytes()[0];
  }

  @Implementation
  protected static long getNativeHeapFreeSize() {
    return HeapTrim.mallocBytes()[1];
  }

  @Implementation
  protected static long getRss() {
    return Math.max(0L, Footprint.residentBytes()) >> 10;
  }

  @Implementation
  protected static long getPss() {
    return getPss(Process.myPid(), null, null);
  }

  @Implementation
  protected static long getPss(int pid, long[] ussSwapRss, long[] memtrack) {
    if (pid != Process.myPid()) return 0;
    Footprint.Usage u = Footprint.usage();
    if (u == null) return 0;
    if (ussSwapRss != null) {
      if (ussSwapRss.length > 0) ussSwapRss[0] = u.privateClean() + u.privateDirty();
      if (ussSwapRss.length > 1) ussSwapRss[1] = u.swapPss();
      if (ussSwapRss.length > 2) ussSwapRss[2] = u.rss();
    }
    if (memtrack != null) Arrays.fill(memtrack, 0L);  // no separate device memtrack HAL
    return (long) u.pss() + u.swapPss();
  }

  @Implementation
  protected static void getMemoryInfo(Debug.MemoryInfo out) {
    getMemoryInfo(Process.myPid(), out);
  }

  @Implementation
  protected static boolean getMemoryInfo(int pid, Debug.MemoryInfo out) {
    if (pid != Process.myPid()) return false;
    Footprint.Usage u = Footprint.usage();
    if (u == null) return false;
    // The JVM and malloc share the process. Split their used bytes up to the physical total.
    Runtime rt = Runtime.getRuntime();
    Debug.MemoryInfo info = new Debug.MemoryInfo();
    info.dalvikPss = (int) Math.min(u.pss(), (rt.totalMemory() - rt.freeMemory()) >> 10);
    info.nativePss = (int) Math.min(u.pss() - info.dalvikPss, getNativeHeapAllocatedSize() >> 10);
    info.otherPss = u.pss() - info.dalvikPss - info.nativePss;
    info.dalvikRss = Math.min(info.dalvikPss, u.rss());
    info.nativeRss = Math.min(info.nativePss, u.rss() - info.dalvikRss);
    info.otherRss = u.rss() - info.dalvikRss - info.nativeRss;
    info.otherPrivateClean = u.privateClean();
    info.dalvikPrivateDirty = Math.min(info.dalvikPss, u.privateDirty());
    info.nativePrivateDirty = Math.min(info.nativePss, u.privateDirty() - info.dalvikPrivateDirty);
    info.otherPrivateDirty = u.privateDirty() - info.dalvikPrivateDirty - info.nativePrivateDirty;
    info.otherSwappedOutPss = u.swapPss();
    info.hasSwappedOutPss = u.swapPss() != 0;
    out.set(info);
    return true;
  }
}
