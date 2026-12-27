package dev.apksim;

/**
 * Keeps HWUI's CPU pipeline from doing an earlier frame's work again (macOS; native/hwuipatch.c): a hardware layer is
 * drawn when it changed, a path's blurred shadow is kept while in use and the window can redraw just its damaged area.
 * rendering.md "What HWUI's CPU pipeline drew again". {@code -Dapksim.hwui=stock} leaves HWUI as Robolectric ships it.
 */
final class HwuiPatch {
  private static final int WINDOW_DAMAGE = 4;
  private static final int PRESENT_DAMAGE = 8;
  private static final int ALL = 3 | WINDOW_DAMAGE | PRESENT_DAMAGE;
  private static boolean presentDamage;
  private static boolean damage;
  private static boolean done;
  private static boolean loaded;

  private HwuiPatch() {}

  /** Before the first frame, once libandroid_runtime is loaded. */
  static synchronized void install() {
    if (done) return;
    done = true;
    if (!HostOs.MAC || "stock".equals(System.getProperty("apksim.hwui"))) return;
    try {
      System.load(HostOs.runtimeLib("libhwuipatch").toString());
      loaded = true;
      int got = nativeInstall();
      damage = (got & WINDOW_DAMAGE) != 0;
      presentDamage = (got & PRESENT_DAMAGE) != 0;
      if (got != ALL) System.err.println("[apksim] HWUI is not patched as expected (" + got + " of " + ALL + "): slower, not wrong");
    } catch (UnsatisfiedLinkError e) {
      // a runtime folder built before this: frames are drawn as they were
    }
  }

  /** For {@code shaders}: blurs answered from kept masks, blurs computed and the kept masks' size; "" when not patched. */
  static synchronized String report() {
    if (!loaded) return "";
    long[] n = nativeBlurs();
    return " | blurred masks: " + n[0] + " kept, " + n[1] + " computed, " + n[2] / 1024 + " KB";
  }

  private static native int nativeInstall();

  /** Only the host's single-buffer window may reuse the previous frame. Null unregisters it. */
  static boolean window(android.view.Surface surface) {
    if (damage) nativeWindow(surface);
    return damage;
  }

  private static native void nativeWindow(android.view.Surface surface);

  static long takeDamage() {
    return presentDamage ? nativeTakeDamage() : 0;
  }

  private static native long nativeTakeDamage();
  private static native long[] nativeBlurs();
}
