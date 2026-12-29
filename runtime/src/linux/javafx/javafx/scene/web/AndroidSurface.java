package javafx.scene.web;

import com.sun.glass.ui.headless.AndroidApplication;
import com.sun.javafx.cursor.CursorFrame;
import com.sun.javafx.embed.AbstractEvents;
import com.sun.javafx.embed.EmbeddedSceneInterface;
import com.sun.javafx.embed.EmbeddedStageInterface;
import com.sun.javafx.embed.HostInterface;
import com.sun.javafx.scene.DirtyBits;
import com.sun.javafx.scene.NodeHelper;
import com.sun.javafx.stage.EmbeddedWindow;
import com.sun.javafx.webkit.Accessor;
import java.nio.IntBuffer;
import java.util.function.BiConsumer;
import javafx.application.Platform;
import javafx.scene.Group;
import javafx.scene.Scene;
import javafx.scene.image.PixelFormat;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.PickResult;
import javafx.scene.input.ScrollEvent;
import javafx.scene.paint.Color;

/** Embedded JavaFX host for an Android WebView. All window operations run on
 * the FX thread. The renderer signals repaint and Android releases the buffer. */
public final class AndroidSurface implements HostInterface {
  private final EmbeddedWindow window = new EmbeddedWindow(this);
  private final WebView view;
  private final float density;
  private final BiConsumer<int[], Runnable> receiver;
  private EmbeddedStageInterface stage;
  private EmbeddedSceneInterface scene;
  private IntBuffer writer, spare;
  private int width, height, logicalWidth, logicalHeight;
  private float scaleX, scaleY;
  private boolean ready, busy;

  public static void configureDisplay(int width, int height, float density) {
    AndroidApplication.configure(width, height, density);
  }

  public AndroidSurface(WebView view, int width, int height, float density, BiConsumer<int[], Runnable> receiver) {
    this.view = view;
    this.density = density;
    this.receiver = receiver;
    view.setManaged(false);
    // Android paints the WebView background. Only HTML/CSS may cover it here.
    view.setPageFill(Color.TRANSPARENT);
    resize(width, height);
    window.setScene(new Scene(new Group(view), logicalWidth, logicalHeight, Color.TRANSPARENT));
  }

  // getPixels rounds up the logical extent multiplied by each scale. A float
  // just above the exact ratio must not request an extra column or row.
  private static float pixelScale(int pixels, int units) {
    float scale = (float) pixels / units;
    return units * scale > pixels ? Math.nextDown(scale) : scale;
  }

  public double logicalX(double x) { return x / scaleX; }
  public double logicalY(double y) { return y / scaleY; }

  public void tap(float x, float y) {
    view.requestFocus();
    double u = logicalX(x), v = logicalY(y);
    for (boolean down : new boolean[] {true, false}) {
      view.fireEvent(new MouseEvent(down ? MouseEvent.MOUSE_PRESSED : MouseEvent.MOUSE_RELEASED,
          u, v, u, v, MouseButton.PRIMARY, 1, false, false, false, false, down, false, false,
          false, false, true, new PickResult(view, u, v)));
    }
  }

  public void scroll(float x, float y, float dx, float dy, boolean direct) {
    double u = logicalX(x), v = logicalY(y);
    double du = logicalX(dx), dv = logicalY(dy);
    view.fireEvent(new ScrollEvent(ScrollEvent.SCROLL, u, v, u, v,
        false, false, false, false, direct, false, du, dv, du, dv,
        ScrollEvent.HorizontalTextScrollUnits.NONE, 0, ScrollEvent.VerticalTextScrollUnits.NONE, 0,
        direct ? 1 : 0, new PickResult(view, u, v)));
  }

  public void resize(int w, int h) {
    if (w == width && h == height) return;
    synchronized (this) {
      width = w;
      height = h;
      logicalWidth = Math.max(1, Math.round(w / density));
      logicalHeight = Math.max(1, Math.round(h / density));
      scaleX = pixelScale(w, logicalWidth);
      scaleY = pixelScale(h, logicalHeight);
      writer = spare = null;
      ready = false;
    }
    view.resize(logicalWidth, logicalHeight);
    if (stage != null) stage.setSize(logicalWidth, logicalHeight);
    if (scene != null) sizeScene();
  }

  // Device density belongs to the render target. Page zoom also scales
  // viewport-relative fonts in WebKit, long after layout has sized their boxes.
  private void sizeScene() {
    scene.setPixelScaleFactors(scaleX, scaleY);
    scene.setSize(logicalWidth, logicalHeight);
  }

  public void show() { window.show(); }
  public void hide() { window.hide(); discard(); }

  public synchronized void discard() { ready = false; }

  /** Satisfy an explicit frame read even on an idle document, without input. */
  public void requestPaint() {
    discard();
    Accessor.getPageFor(view.getEngine()).forceRepaint();
    // forceRepaint builds WebKit's render queue immediately. The normal
    // pulse no longer sees a dirty page, so flag the scene peer as well.
    NodeHelper.markDirty(view, DirtyBits.WEBVIEW_VIEW);
    Platform.requestNextPulse();
  }

  @Override public void setEmbeddedStage(EmbeddedStageInterface peer) {
    stage = peer;
    if (stage != null) stage.setSize(logicalWidth, logicalHeight);
  }

  @Override public void setEmbeddedScene(EmbeddedSceneInterface peer) {
    synchronized (this) {
      scene = peer;
      writer = spare = null;
      ready = false;
    }
    if (scene == null) return;
    if (scene.getPixelFormat().getType() != PixelFormat.Type.INT_ARGB_PRE)
      throw new IllegalStateException("Expected premultiplied ARGB from the embedded scene");
    sizeScene();
  }

  // Capture on the renderer's repaint callback while it owns the scene. Asking
  // for pixels from the FX thread can wait behind the next full software paint.
  @Override public synchronized void repaint() {
    if (scene == null) return;
    if (writer == null) writer = IntBuffer.allocate(width * height);
    // Validity of the latest paint is independent of ownership of the buffer.
    ready = scene.getPixels(writer.clear(), logicalWidth, logicalHeight) && !writer.hasRemaining();
    if (ready && !busy) {
      busy = true;
      Platform.runLater(this::deliver);
    }
  }

  // One buffer belongs to Android until the bitmap is copied. Intermediate
  // repaints may replace only the pending frame, never the one being consumed.
  private void deliver() {
    IntBuffer frame;
    synchronized (this) {
      if (!ready) { busy = false; return; }
      ready = false;
      frame = writer;
      writer = spare;
      spare = null;
    }
    receiver.accept(frame.array(), () -> consumed(frame));
  }

  private synchronized void consumed(IntBuffer frame) {
    // When a two-frame burst ends, keep both slots. Returning the last frame
    // to a single spare slot would evict the first one on every burst.
    if (scene != null && frame.capacity() == width * height) {
      if (writer == null) writer = frame;
      else spare = frame;
    }
    if (!ready) busy = false;
    else Platform.runLater(this::deliver);
  }

  // Android owns layout, keyboard focus traversal and the pointer.
  @Override public boolean requestFocus() {
    if (stage == null) return false;
    stage.setFocused(true, AbstractEvents.FOCUSEVENT_ACTIVATED);
    return true;
  }
  @Override public boolean traverseFocusOut(boolean forward) { return false; }
  @Override public void setPreferredSize(int w, int h) {}
  @Override public void setEnabled(boolean enabled) {}
  @Override public void setCursor(CursorFrame cursor) {}
  @Override public boolean grabFocus() { return false; }
  @Override public void ungrabFocus() {}
}
