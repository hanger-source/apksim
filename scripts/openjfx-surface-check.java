import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.scene.web.AndroidLoadError;
import javafx.scene.web.AndroidNavigation;
import javafx.scene.web.AndroidSurface;
import javafx.scene.web.AndroidTls;
import javafx.scene.web.WebView;

/** Real WebKit repaints, including a burst that ends while Android is copying the first frame. */
class OpenJfxSurfaceCheck {
  private static AndroidSurface surface;
  private static final Set<int[]> buffers = new HashSet<>();
  private static final Executor delayed = CompletableFuture.delayedExecutor(120, TimeUnit.MILLISECONDS);
  private static final CompletableFuture<Void> done = new CompletableFuture<>();
  private static final CompletableFuture<Void> errors = new CompletableFuture<>();
  private static final int RED = 0xffff0000, BLUE = 0xff0000ff;
  private static int bursts;

  public static void main(String[] args) throws Exception {
    AndroidTls.install(javax.net.ssl.SSLContext.getDefault());
    // Keep the intentionally unresolvable fixture names off the network.
    System.setProperty("jdk.net.hosts.file", "/etc/hosts");
    float density = args.length == 0 ? 2f : Float.parseFloat(args[0]);
    int width = (int) (411 * density), height = (int) (891 * density);
    AndroidSurface.configureDisplay(width, height, density);
    Platform.startup(() -> {
      var view = new WebView();
      surface = new AndroidSurface(view, width, height, density, (pixels, consumed) -> {
        int color = pixels[5 * width + 5];
        if (color != RED && color != BLUE) { consumed.run(); return; }
        if (buffers.isEmpty()) {
          // Tap near the lower edge where a desktop scrollbar consumed clicks.
          surface.tap(72 * density, 18 * density);
          var ok = view.getEngine().executeScript("screen.width===411 && screen.height===891 && innerWidth===411 && innerHeight===891"
              + " && Math.abs(parseFloat(getComputedStyle(document.body).fontSize)-19.728)<.02"
              + " && window.firstScript && document.body.firstChild.scrollLeft===30 && window.clicked");
          if (!Boolean.TRUE.equals(ok) || pixels.length != width * height
              || pixels[(int) (18 * density) * width + (int) (72 * density)] != RED
              || Math.abs(surface.logicalX(width) - 411) > .001 || Math.abs(surface.logicalY(height) - 891) > .001)
            done.completeExceptionally(new AssertionError("Document origin, scroller, CSS viewport or input scale mismatch"));
        }
        buffers.add(pixels);
        if (buffers.size() > 2) done.completeExceptionally(new AssertionError("Allocated a third full-size frame"));
        if (pixels[5 * width + width - 2] != 0) done.completeExceptionally(new AssertionError("Opaque WebView overlay"));
        if (color == RED) {
          // The page updates again before the copy finishes.
          view.getEngine().executeScript("document.body.firstChild.style.background='blue'");
          delayed.execute(() -> {
            if (pixels[5 * width + 5] != RED) done.completeExceptionally(new AssertionError("Overwrote a borrowed frame"));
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
      AndroidNavigation.loadDocument(view.getEngine(), "https://fixture.invalid:443/travel/页面?lang=zh#heading",
          "<!doctype html><script>window.firstScript=location.origin==='https://fixture.invalid'"
              + " && typeof localStorage==='object' && new URL('image',document.baseURI).pathname==='/travel/image'</script>"
              + "<body style='margin:0;font-size:4.8vw'><div onclick='window.clicked=true'"
              + " style='overflow-x:auto;width:80px;height:20px;background:red'>"
              + "<div style='width:250px;height:1px'></div></div><script>document.body.firstChild.scrollLeft=30</script>",
          "text/html");
    });
    try {
      done.get(10, TimeUnit.SECONDS);
      System.out.println("WebView " + width + "x" + height + " origin, CSS, scroller and transparent pixels OK, buffers = " + buffers.size());
      Platform.runLater(() -> failures(new WebView()));
      errors.get(8, TimeUnit.SECONDS);
      System.out.println("WebView subresource, post-load fetch and main frame errors OK");
    } finally {
      Platform.exit();
    }
  }

  private static void failures(WebView view) {
    var engine = view.getEngine();
    String base = "https://fixture.invalid/";
    var pending = new HashSet<>(Set.of("GET image", "GET style", "GET frame", "POST data", "GET page"));
    AndroidLoadError.listen(view, event -> {
      String path = event.url().substring(base.length());
      if (event.kind() != AndroidLoadError.Kind.LOOKUP || event.main() != path.equals("page")
          || !pending.remove(event.method() + " " + path)) {
        errors.completeExceptionally(new AssertionError("Unexpected failure: " + event));
      } else if (pending.size() == 1) {
        Platform.runLater(() -> engine.load(base + "page"));
      } else if (pending.isEmpty()) {
        Platform.runLater(() -> errors.complete(null));
      }
    }, ignored -> errors.completeExceptionally(new AssertionError("Unexpected HTTP response")));
    engine.getLoadWorker().stateProperty().addListener((o, before, state) -> {
      if (state == Worker.State.SUCCEEDED)
        engine.executeScript("fetch('/data',{method:'POST',body:'test'}).catch(()=>0)");
    });
    AndroidNavigation.loadDocument(engine, base,
        "<!doctype html><link rel=stylesheet href='/style'><img src='/image'><iframe src='/frame'></iframe>",
        "text/html");
  }
}
