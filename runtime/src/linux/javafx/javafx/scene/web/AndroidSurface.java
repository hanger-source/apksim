package javafx.scene.web;

import com.sun.javafx.cursor.CursorFrame;
import com.sun.javafx.embed.AbstractEvents;
import com.sun.javafx.embed.EmbeddedSceneInterface;
import com.sun.javafx.embed.EmbeddedStageInterface;
import com.sun.javafx.embed.HostInterface;
import com.sun.javafx.stage.EmbeddedWindow;
import java.nio.IntBuffer;
import java.util.function.BiConsumer;
import javafx.application.Platform;
import javafx.scene.Group;
import javafx.scene.Scene;
import javafx.scene.image.PixelFormat;
import javafx.scene.paint.Color;

/** Headless JavaFX host for an Android WebView. All window operations run on
 * the FX thread. The renderer signals repaint and Android releases the buffer. */
public final class AndroidSurface implements HostInterface {
  private final EmbeddedWindow window = new EmbeddedWindow(this);
  private final WebView view;
  private final BiConsumer<int[], Runnable> receiver;
  private EmbeddedStageInterface stage;
  private EmbeddedSceneInterface scene;
  private IntBuffer writer, spare;
  private int width, height;
  private boolean ready, busy;

  public AndroidSurface(WebView view, int width, int height, BiConsumer<int[], Runnable> receiver) {
    this.view = view;
    this.receiver = receiver;
    view.setManaged(false);
    // Android paints the WebView background. Only HTML/CSS may cover it here.
    view.setPageFill(Color.TRANSPARENT);
    resize(width, height);
    window.setScene(new Scene(new Group(view), width, height, Color.TRANSPARENT));
  }

  public void resize(int w, int h) {
    if (w == width && h == height) return;
    synchronized (this) {
      width = w;
      height = h;
      writer = spare = null;
      ready = false;
    }
    view.resize(w, h);
    if (stage != null) stage.setSize(w, h);
    if (scene != null) scene.setSize(w, h);
  }

  public void show() { window.show(); }
  public void hide() { window.hide(); discard(); }

  public synchronized void discard() { ready = false; }

  @Override public void setEmbeddedStage(EmbeddedStageInterface peer) {
    stage = peer;
    if (stage != null) stage.setSize(width, height);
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
    // The Android viewport is already in physical pixels. WebView zoom handles CSS units.
    scene.setPixelScaleFactors(1, 1);
    scene.setSize(width, height);
  }

  // Capture on the renderer's repaint callback while it owns the scene. Asking
  // for pixels from the FX thread can wait behind the next full software paint.
  @Override public synchronized void repaint() {
    if (scene == null) return;
    if (writer == null) writer = IntBuffer.allocate(width * height);
    // Validity of the latest paint is independent of ownership of the buffer.
    ready = scene.getPixels(writer.clear(), width, height) && !writer.hasRemaining();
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
