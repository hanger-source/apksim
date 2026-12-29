package dev.apksim;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Linux desktop client. All SDL video calls, including init and destruction, belong
 * to the same thread. The HWUI producer never waits for a compositor or a slow swap.
 * One pending frame replaces the previous one, never the frame being displayed.
 */
final class SdlWindow implements WindowBackend {
  private record Input(int type, float x, float y, float value, long at) {}
  private final ArrayDeque<Input> input = new ArrayDeque<>();
  private final ConcurrentLinkedQueue<Runnable> actions = new ConcurrentLinkedQueue<>();
  private final boolean viewer;
  private final String label = System.getenv("APKSIM_WINDOW_LABEL");
  private SdlTitleBar header;
  private final Thread video;
  private volatile int exposure = SimWindow.EXPOSURE_HIDDEN;
  private volatile boolean hideOnClose;
  private volatile Throwable failed;
  private volatile String driver;
  private int width, height;
  private ByteBuffer pending, spare;
  // Only the packed rectangle is valid. A dropped frame still contributes its
  // damage until the video thread takes it. The producer always has a full image.
  private int left, top, right, bottom;
  private boolean first = true;
  private StreamBars.Overlay overlay;
  private boolean fresh;
  private boolean trimmed;
  private long submitted, replaced;

  public boolean supports(Service service) { return service == Service.BAR_TEXTURES; }

  SdlWindow(int width, int height, float scale, String title, int mode, boolean viewer) {
    this.width = width;
    this.height = height;
    this.viewer = viewer;
    System.load(HostOs.runtimeLib("libsimwindow").toString());
    var ready = new CompletableFuture<Void>();
    video = new Thread(() -> {
      try {
        ThreadQos.ui();
        String caption = label == null ? title : label;
        String file = System.getenv("APKSIM_WINDOW_ICON");
        var image = file == null ? null : javax.imageio.ImageIO.read(new java.io.File(file));
        if (file != null && image == null) throw new java.io.IOException("unsupported window icon: " + file);
        if (!viewer && "1".equals(System.getenv("APKSIM_INTEGRATED_TITLE"))) header = new SdlTitleBar(caption, image);
        driver = init(width, height, scale, utf8(caption), viewer, header != null);
        if (image != null) {
          int w = image.getWidth(), h = image.getHeight();
          icon(w, h, image.getRGB(0, 0, w, h, null, 0, w));
        }
        mode(mode);
        System.err.println("[apksim] desktop: " + driver);
        ready.complete(null);
        while (true) {
          events(header);
          // The producer keeps the newest frame while hidden. Upload it on
          // exposure, or on an explicit snapshot of the hidden surface.
          if (exposure != SimWindow.EXPOSURE_HIDDEN) drainFrame();
          for (Runnable task; (task = actions.poll()) != null; ) task.run();
          draw();
        }
      } catch (Throwable failure) {
        failed = failure;
        if (!ready.completeExceptionally(failure)) {
          System.err.println("[apksim] desktop stopped: " + failure);
          exposure = SimWindow.EXPOSURE_HIDDEN;
          if (!viewer) Host.wake();
        }
      } finally {
        destroy();
      }
    }, "apksim-sdl");
    video.setDaemon(true);
    video.start();
    ready.orTimeout(15, TimeUnit.SECONDS).join();
  }

  private static byte[] utf8(String value) {
    return (value + '\0').getBytes(StandardCharsets.UTF_8);
  }

  private <T> T call(Supplier<T> action) {
    if (failed != null) throw new IllegalStateException("desktop stopped", failed);
    if (Thread.currentThread() == video) return action.get();
    return CompletableFuture.supplyAsync(action, task -> {
      actions.add(task);
      wake();
    }).orTimeout(5, TimeUnit.SECONDS).join();
  }

  private void run(Runnable task) {
    call(() -> { task.run(); return null; });
  }

  public synchronized long present(ByteBuffer pixels, long damage) {
    if (failed != null) return 0;
    int bytes = Math.multiplyExact(Math.multiplyExact(width, height), 4);
    if (pixels.capacity() < bytes) {
      first = true;
      return 0;
    }
    trimmed = false;
    int x = (int) (damage >>> 48), y = (int) (damage >>> 32) & 65535;
    int r = (int) (damage >>> 16) & 65535, b = (int) damage & 65535;
    if (first || x >= r || y >= b || r > width || b > height) {
      x = y = 0;
      r = width;
      b = height;
    }
    first = false;
    left = fresh ? Math.min(left, x) : x;
    top = fresh ? Math.min(top, y) : y;
    right = fresh ? Math.max(right, r) : r;
    bottom = fresh ? Math.max(bottom, b) : b;
    int pitch = (right - left) * 4;
    int copied = pitch * (bottom - top);
    // The producer has the entire image, including any merged damage. Grow
    // geometrically from the packed size without copying the previous buffer.
    if (pending == null) pending = ByteBuffer.allocateDirect(copied);
    else if (pending.capacity() < copied) {
      int capacity = (int) Math.min(bytes, Math.max(copied, 2L * pending.capacity()));
      pending = ByteBuffer.allocateDirect(capacity);
    }
    if (pitch == width * 4) pending.put(0, pixels, top * pitch, copied);
    else for (int row = top; row < bottom; row++) {
      pending.put((row - top) * pitch, pixels, (row * width + left) * 4, pitch);
    }
    submitted++;
    if (fresh) replaced++;
    else {
      fresh = true;
      wake();
    }
    return copied;
  }

  private void drainFrame() {
    ByteBuffer frame;
    int w, h, x, y, rw, rh;
    synchronized (this) {
      if (!fresh) return;
      frame = pending;
      pending = spare;
      spare = null;
      fresh = false;
      w = width;
      h = height;
      x = left;
      y = top;
      rw = right - left;
      rh = bottom - top;
    }
    upload(frame, w, h, x, y, rw, rh);
    synchronized (this) {
      if (trimmed || width != w || height != h) return;
      // Reuse the upload immediately. A second buffer is only necessary
      // when the producer has already queued pixels during the upload.
      if (pending == null) pending = frame;
      else spare = frame;
    }
  }

  public synchronized void trimSurfaces() {
    // SDL owns the displayed texture. Keep any queued damage, and let an
    // upload already in progress finish without retaining its staging buffer.
    trimmed = true;
    spare = null;
    if (!fresh) pending = null;
  }

  public void resize(int w, int h, boolean actualSize) {
    synchronized (this) {
      width = w;
      height = h;
      pending = spare = null;
      fresh = false;
      first = true;
    }
    run(() -> reshape(w, h, actualSize));
  }

  public void overlay(StreamBars.Overlay bars) {
    run(() -> strips(bars.width(), bars.height(), bars.top(), bars.bottom()));
    overlay = bars;
  }

  // Android screencap uses the unscaled device frame, even if the SDL window is hidden.
  public void composeDisplay(android.graphics.Bitmap image) {
    if (overlay != null) overlay.drawOn(image);
  }

  // Called by the event pump. No Android callback ever runs on the video thread.
  private void exposed(int next) {
    if (exposure == next) return;
    exposure = next;
    if (!viewer) Host.wake();
  }

  private void input(int type, float x, float y, float value, long ageNanos) {
    if (type == SimWindow.CLOSE && (hideOnClose || viewer)) {
      mode(SimWindow.mode("hide"));
      return;
    }
    if (viewer) return;
    long at = System.nanoTime() - ageNanos;
    synchronized (input) {
      Input last = input.peekLast();
      if (last != null && last.type == type) {
        if (type == SimWindow.MOVE) input.removeLast();
        if (type == SimWindow.WHEEL && last.x == x && last.y == y) value += input.removeLast().value;
      }
      input.addLast(new Input(type, x, y, value, at));
    }
    Host.wake();
  }

  public boolean poll(float[] event) {
    Input next;
    synchronized (input) { next = input.pollFirst(); }
    if (next == null) return false;
    event[0] = next.type;
    event[1] = next.x;
    event[2] = next.y;
    event[3] = next.value;
    event[4] = (System.nanoTime() - next.at) / 1e6f;
    return true;
  }

  public String state() { return call(SdlWindow::describe); }
  public int exposure() { return exposure; }
  public synchronized String displayInfo() {
    return driver + " frames=" + submitted + " replaced=" + replaced + (failed == null ? "" : " stopped");
  }
  public void setMode(int mode) {
    run(() -> {
      if (mode != SimWindow.mode("hide")) drainFrame();
      mode(mode);
    });
  }
  public void setTitle(String title) {
    if (label == null) run(() -> {
      if (header != null) header.title(title);
      title(utf8(title));
    });
  }
  public void setFloat(int on) { run(() -> floatOnTop(on)); }
  public boolean floating() { return call(SdlWindow::onTop); }
  public void zoom(int how) { run(() -> magnify(how)); }
  public void closeHides(boolean hide) { hideOnClose = hide; }
  public void close() { run(() -> input(SimWindow.CLOSE, 0, 0, 0, 0)); }
  public void snapshot(String path) {
    int[] size = new int[2];
    byte[] pixels = call(() -> {
      drainFrame();
      return captureRgb(size);
    });
    // wshot is a binary PPM on every desktop, independent of the filename.
    try (var file = java.nio.file.Files.newOutputStream(java.nio.file.Path.of(path))) {
      file.write(("P6\n" + size[0] + " " + size[1] + "\n255\n").getBytes(StandardCharsets.US_ASCII));
      file.write(pixels);
    } catch (java.io.IOException ex) {
      throw new java.io.UncheckedIOException(ex);
    }
  }

  private native String init(int w, int h, float scale, byte[] title, boolean viewer, boolean integrated);
  private static native void icon(int w, int h, int[] argb);
  private native void events(SdlTitleBar header);
  private static native void wake();
  private static native void destroy();
  private static native void upload(ByteBuffer pixels, int w, int h, int x, int y, int rw, int rh);
  private static native void draw();
  private static native void strips(int w, int h, byte[] top, byte[] bottom);
  private static native void reshape(int w, int h, boolean actualSize);
  private static native void magnify(int how);
  private static native String describe();
  private static native void mode(int mode);
  private static native void title(byte[] title);
  private static native void floatOnTop(int on);
  private static native boolean onTop();
  private static native byte[] captureRgb(int[] size);
}
