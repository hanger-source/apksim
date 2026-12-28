import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javafx.application.Platform;
import javafx.scene.web.AndroidSurface;
import javafx.scene.web.WebView;

/** Exercise the real embedded renderer, including pixels outside an HTML overlay. */
class OpenJfxSurfaceCheck {
  private static AndroidSurface surface;

  public static void main(String[] args) throws Exception {
    var emptyPixel = new CompletableFuture<Integer>();
    Platform.startup(() -> {
      var view = new WebView();
      int width = 192;
      surface = new AndroidSurface(view, width, 96, (pixels, consumed) -> {
        // Wait for the document. An unpainted initial frame would also be transparent.
        if (pixels[5 * width + 5] == 0xffff0000) emptyPixel.complete(pixels[5 * width + 180]);
        consumed.run();
      });
      surface.show();
      view.getEngine().loadContent("<body style='margin:0'><div style='width:80px;height:80px;background:red'></div>");
    });
    try {
      int pixel = emptyPixel.get(10, TimeUnit.SECONDS);
      if (pixel != 0) throw new AssertionError(String.format("An empty WebView pixel covered Android: %08x", pixel));
      System.out.println("WebView: CSS content and transparent background");
    } finally {
      Platform.exit();
    }
  }
}
