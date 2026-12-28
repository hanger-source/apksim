import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import javafx.application.Platform;
import javafx.scene.web.AndroidSurface;
import javafx.scene.web.WebView;

/** Real WebKit repaints, including a burst that ends while Android is copying the first frame. */
class OpenJfxSurfaceCheck {
  private static AndroidSurface surface;
  private static final Set<int[]> buffers = new HashSet<>();
  private static final Executor delayed = CompletableFuture.delayedExecutor(120, TimeUnit.MILLISECONDS);
  private static final CompletableFuture<Void> done = new CompletableFuture<>();
  private static final int WIDTH = 192, RED = 0xffff0000, BLUE = 0xff0000ff;
  private static int bursts;

  public static void main(String[] args) throws Exception {
    Platform.startup(() -> {
      var view = new WebView();
      surface = new AndroidSurface(view, WIDTH, 96, (pixels, consumed) -> {
        int color = pixels[5 * WIDTH + 5];
        if (color != RED && color != BLUE) { consumed.run(); return; }
        buffers.add(pixels);
        if (buffers.size() > 2) done.completeExceptionally(new AssertionError("Allocated a third full-size frame"));
        if (pixels[5 * WIDTH + 180] != 0) done.completeExceptionally(new AssertionError("Opaque WebView overlay"));
        if (color == RED) {
          // The page updates again before the copy finishes.
          view.getEngine().executeScript("document.body.firstChild.style.background='blue'");
          delayed.execute(() -> {
            if (pixels[5 * WIDTH + 5] != RED) done.completeExceptionally(new AssertionError("Overwrote a borrowed frame"));
            consumed.run();
          });
        } else {
          // Return the second frame immediately, then let the renderer go idle.
          consumed.run();
          if (++bursts == 4) done.complete(null);
          else delayed.execute(() -> Platform.runLater(() ->
              view.getEngine().executeScript("document.body.firstChild.style.background='red'")));
        }
      });
      surface.show();
      view.getEngine().loadContent("<body style='margin:0'><div style='width:80px;height:80px;background:red'></div>");
    });
    try {
      done.get(10, TimeUnit.SECONDS);
      System.out.println("WebView: transparent overlay, borrowed frame stable, burst buffers = " + buffers.size());
    } finally {
      Platform.exit();
    }
  }
}
