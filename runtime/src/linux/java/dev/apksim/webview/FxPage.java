package dev.apksim.webview;

import android.webkit.ValueCallback;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javafx.animation.AnimationTimer;
import javafx.application.Platform;
import javafx.scene.Group;
import javafx.scene.Scene;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.PickResult;
import javafx.scene.input.ScrollEvent;
import javafx.scene.web.AndroidNavigation;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import org.json.JSONObject;

/**
 * One JavaFX WebKit page. The Glass headless platform never opens a desktop surface.
 * Snapshot work stops with visibility. A displayed page keeps only a weak reference
 * back to Android so a dropped WebView can be cleaned even without destroy().
 */
final class FxPage implements Runnable {
  private static final ArrayDeque<Runnable> PENDING = new ArrayDeque<>();
  private static final java.util.concurrent.ExecutorService BRIDGE = Executors.newSingleThreadExecutor(
      Thread.ofPlatform().daemon(true).name("apksim-webview-bridge").factory());
  private static boolean starting, ready;
  private static Throwable unavailable;
  private static final Pattern HEAD = Pattern.compile("(?i)<head(?:\\s[^>]*)?>");
  private static final Pattern PREAMBLE = Pattern.compile("(?i)^(?:\\s|<!doctype[^>]*>|<html(?:\\s[^>]*)?>)*");
  private final WeakReference<LinuxWebView> owner;
  private final float density;
  private WebView view;
  private WebEngine engine;
  private Stage stage;
  private AnimationTimer timer;
  private WritableImage snapshot;
  private int[] latest, scratch;
  private int width, height, generation;
  private boolean visible, closed, inline, committed, reported;
  private volatile boolean inFlight;
  private long nextFrame, activeUntil;
  private String base, script;
  private int pageWidth, pageHeight, field;

  FxPage(LinuxWebView owner, int w, int h, float density, File data) {
    this.owner = new WeakReference<>(owner);
    this.density = density;
    enqueue(() -> create(w, h, data));
  }

  // Platform.startup can take seconds on the first WebView. Preserve submission
  // order without making Android's main thread wait for WebKit or loading any JNI
  // code for an app that only creates empty WebViews.
  private static synchronized void enqueue(Runnable task) {
    if (unavailable != null) { task.run(); return; }
    if (ready) { Platform.runLater(task); return; }
    PENDING.add(task);
    if (starting) return;
    starting = true;
    Thread.ofPlatform().daemon(true).name("apksim-webview-start").start(() -> {
      try {
        Platform.startup(() -> {
          Platform.setImplicitExit(false);
          synchronized (FxPage.class) {
            ready = true;
            while (!PENDING.isEmpty()) Platform.runLater(PENDING.remove());
          }
        });
      } catch (Throwable failure) {
        synchronized (FxPage.class) {
          unavailable = failure;
          System.err.println("[apksim] webview: toolkit startup failed: " + failure.getClass().getName());
          while (!PENDING.isEmpty()) PENDING.remove().run();
        }
      }
    });
  }

  private void create(int w, int h, File data) {
    if (unavailable != null) return;
    try {
      view = new WebView();
      view.setContextMenuEnabled(false);
      view.setZoom(density);
      engine = view.getEngine();
      engine.setUserDataDirectory(data);
      engine.setCreatePopupHandler(p -> null);
      engine.setConfirmHandler(message -> false);
      engine.setPromptHandler(prompt -> {
        String message = prompt.getMessage();
        LinuxWebView app = owner.get();
        if (app == null || closed || message == null || !message.startsWith(Mac.BRIDGE)) return null;
        var result = BRIDGE.submit(() -> app.bridge.call(message.substring(Mac.BRIDGE.length())));
        try { return result.get(8, TimeUnit.SECONDS); }
        catch (Exception e) {
          result.cancel(true);
          System.err.println("[apksim] webview: JavaScript interface failed: " + e.getClass().getSimpleName());
          return null;
        }
      });
      engine.setOnError(event -> System.err.println("[apksim] webview: " + event.getEventType().getName()));
      engine.locationProperty().addListener((o, before, to) -> {
        if (closed || to == null || to.isEmpty()) return;
        if (!canOpen(to)) {
          engine.getLoadWorker().cancel();
          post(app -> app.failed(to, "unsupported navigation"));
        } else if (!inline || !to.startsWith("data:") && !to.equals("about:blank")) {
          inline = false;
          base = to;
        }
      });
      engine.titleProperty().addListener((o, old, title) -> {
        if (title != null) post(app -> app.title(title));
      });
      engine.documentProperty().addListener((o, old, doc) -> {
        if (doc != null) { installBridge(); wake(); }
      });
      var worker = engine.getLoadWorker();
      worker.progressProperty().addListener((o, old, fraction) -> {
        int p = (int) (fraction.doubleValue() * 100);
        if (p > 0 && p < 100) post(app -> app.progress(p));
      });
      worker.stateProperty().addListener((o, before, state) -> {
        if (closed) return;
        String to = base;
        switch (state) {
          case RUNNING -> {
            committed = false;
            post(app -> app.started(to));
          }
          case SUCCEEDED -> {
            AndroidNavigation.clear(engine);
            installBridge();
            var history = engine.getHistory();
            int index = history.getCurrentIndex(), size = history.getEntries().size();
            post(app -> { app.history(index, size); app.finished(to); });
            System.err.println("[apksim] webview: Linux document loaded");
          }
          case FAILED -> {
            AndroidNavigation.clear(engine);
            Throwable cause = worker.getException();
            String reason = cause == null ? "navigation failed" : cause.getClass().getSimpleName();
            post(app -> app.failed(to, reason));
          }
          case CANCELLED -> AndroidNavigation.clear(engine);
          default -> {}
        }
        wake();
      });
      timer = new AnimationTimer() {
        @Override public void handle(long now) {
          if (!closed && visible && !inFlight && now >= nextFrame) draw(now);
        }
      };
      // The headless Glass screen is only 1000 x 1000. A full-size phone Stage
      // overflows its pixel buffer. Only the scene needs a visible pulse source:
      // snapshot the full, independently sized WebView node, never the Stage.
      view.setManaged(false);
      stage = new Stage(StageStyle.UNDECORATED);
      stage.setScene(new Scene(new Group(view), 1, 1));
      size(w, h);
    } catch (Exception | LinkageError e) {
      System.err.println("[apksim] webview: WebKit initialization failed: " + e.getClass().getName());
      if (stage != null) stage.close();
      engine = null;
    }
  }

  /** Resolves neither host files nor jar resources. */
  static boolean canOpen(String url) {
    return url.equalsIgnoreCase("about:blank") || url.regionMatches(true, 0, "data:", 0, 5)
        || url.regionMatches(true, 0, "https://", 0, 8) || url.regionMatches(true, 0, "http://", 0, 7);
  }

  private void post(Consumer<LinuxWebView> action) {
    LinuxWebView app = owner.get();
    if (app != null && !closed) app.post(generation, () -> action.accept(app));
  }

  private void submit(Runnable action) {
    enqueue(() -> {
      if (closed || engine == null) return;
      try {
        action.run();
        wake();
      } catch (RuntimeException | LinkageError e) {
        System.err.println("[apksim] webview: page action failed: " + e.getClass().getSimpleName());
      }
    });
  }

  void load(int current, String to, String data, String mime, Map<String, String> headers,
            boolean js, String agent, String bridge) {
    enqueue(() -> {
      if (closed) return;
      if (engine != null) engine.getLoadWorker().cancel();
      generation = current;
      if (engine == null) { post(app -> app.failed(to, "WebKit unavailable")); return; }
      base = to;
      inline = data != null;
      committed = reported = false;
      latest = null;
      script = js ? bridge : null;
      try {
        engine.setJavaScriptEnabled(js);
        if (agent != null && !agent.isBlank()) engine.setUserAgent(agent);
        if (data == null) AndroidNavigation.load(engine, to, headers);
        else {
          String type = mime == null || mime.isBlank() ? "text/html" : mime.split(";", 2)[0].trim();
          String content = "text/html".equalsIgnoreCase(type) ? document(to, data, script) : data;
          engine.loadContent(content, type);
        }
        wake();
      } catch (RuntimeException e) {
        AndroidNavigation.clear(engine);
        post(app -> app.failed(to, e.getClass().getSimpleName()));
      }
    });
  }

  // Preserve the document's doctype. Its first script may already call an
  // @JavascriptInterface. Never export Java objects through JSObject.setMember.
  static String document(String to, String data, String script) {
    String prefix = "";
    if (to.regionMatches(true, 0, "http://", 0, 7) || to.regionMatches(true, 0, "https://", 0, 8)) {
      prefix = "<base href=\"" + to.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;") + "\">";
    }
    if (script != null) prefix += "<script>" + script.replace("<", "\\u003c") + "</script>";
    if (prefix.isEmpty()) return data;
    var match = HEAD.matcher(data);
    if (!match.find()) { match = PREAMBLE.matcher(data); match.find(); }
    return data.substring(0, match.end()) + prefix + data.substring(match.end());
  }

  private void installBridge() {
    if (committed || script == null || !engine.isJavaScriptEnabled()) return;
    try { engine.executeScript(script); committed = true; }
    catch (RuntimeException e) {
      System.err.println("[apksim] webview: interface installation failed: " + e.getClass().getSimpleName());
    }
  }

  void evaluate(String source, ValueCallback<String> result) {
    enqueue(() -> {
      if (closed) return;
      String answer = "null";
      if (engine != null) {
        try {
          Object value = engine.executeScript("JSON.stringify((0,eval)(" + JSONObject.quote(source) + "))");
          if (value instanceof String s && !s.equals("undefined")) answer = s;
          wake();
        } catch (RuntimeException e) {
          System.err.println("[apksim] webview: evaluation failed: " + e.getClass().getSimpleName());
        }
      }
      String json = answer;
      if (result != null) post(app -> result.onReceiveValue(json));
    });
  }

  private void wake() { activeUntil = System.nanoTime() + 450_000_000L; nextFrame = 0; }
  void resize(int width, int height) { submit(() -> size(width, height)); }

  private void size(int w, int h) {
    width = Math.clamp(w, 1, 8192);
    height = Math.clamp(h, 1, Math.min(8192, (8 << 20) / width));
    view.resize(width, height);
    latest = scratch = null;
    snapshot = null;
  }

  void visible(boolean show) {
    submit(() -> {
      if (visible == show) return;
      visible = show;
      if (show) { stage.show(); timer.start(); }
      else {
        timer.stop();
        stage.hide();
        latest = scratch = null;
        snapshot = null;
      }
    });
  }

  private void draw(long now) {
    nextFrame = now + (System.nanoTime() < activeUntil ? 33_000_000 : 300_000_000);
    LinuxWebView app = owner.get();
    if (app == null) { release(); return; }
    if (snapshot == null) snapshot = new WritableImage(width, height);
    if (scratch == null) scratch = new int[width * height];
    view.snapshot(null, snapshot);
    snapshot.getPixelReader().getPixels(0, 0, width, height, PixelFormat.getIntArgbInstance(), scratch, 0, width);
    if (Arrays.equals(scratch, latest)) return;
    if (!reported) {
      System.err.println("[apksim] webview: Linux frame " + width + "x" + height);
      reported = true;
    }
    int[] sent = scratch;
    scratch = latest;
    latest = sent;
    inFlight = true;
    app.frame(generation, width, height, sent, () -> inFlight = false);
    activeUntil = System.nanoTime() + 150_000_000L;
    inspectLayout();
  }

  /** Only dimensions and the type of the focused field cross over, never field values or page text. */
  private void inspectLayout() {
    if (!engine.isJavaScriptEnabled()) return;
    try {
      Object result = engine.executeScript("(function(){var d=document.documentElement,e=document.activeElement;"
          + "return d?[d.scrollWidth,d.scrollHeight,e&&e.type==='password'?2:e&&(e.isContentEditable||"
          + "/^(INPUT|TEXTAREA)$/.test(e.tagName))?1:0].join(','):''})()");
      if (!(result instanceof String value) || value.isEmpty()) return;
      String[] n = value.split(",");
      int w = Integer.parseInt(n[0]), h = Integer.parseInt(n[1]), kind = Integer.parseInt(n[2]);
      if (w == pageWidth && h == pageHeight && kind == field) return;
      pageWidth = w;
      pageHeight = h;
      field = kind;
      post(app -> app.document(w, h, kind != 0, kind == 2));
    } catch (RuntimeException ignored) { /* document in transition */ }
  }

  void reload() { submit(() -> engine.reload()); }
  void stop() { submit(() -> engine.getLoadWorker().cancel()); }
  void go(int offset) { submit(() -> engine.getHistory().go(offset)); }
  void clearHistory() {
    submit(() -> {
      var h = engine.getHistory();
      int old = h.getMaxSize();
      h.setMaxSize(0);
      h.setMaxSize(old);
      post(app -> app.history(0, 0));
    });
  }

  void tap(float x, float y) {
    submit(() -> {
      view.requestFocus();
      for (boolean down : new boolean[] {true, false}) {
        view.fireEvent(new MouseEvent(down ? MouseEvent.MOUSE_PRESSED : MouseEvent.MOUSE_RELEASED,
            x, y, x, y, MouseButton.PRIMARY, 1, false, false, false, false, down, false, false,
            false, false, true, new PickResult(view, x, y)));
      }
      inspectLayout();
    });
  }

  void scroll(float x, float y, float dx, float dy, boolean direct) {
    // The WebView is sized in Android pixels. WebKit handles zoom, hit testing and
    // scroll chaining through nested overflow containers at the event location.
    submit(() -> view.fireEvent(new ScrollEvent(ScrollEvent.SCROLL, x, y, x, y,
        false, false, false, false, direct, false, dx, dy, dx, dy,
        ScrollEvent.HorizontalTextScrollUnits.NONE, 0, ScrollEvent.VerticalTextScrollUnits.NONE, 0,
        direct ? 1 : 0, new PickResult(view, x, y))));
  }

  void type(String text) {
    submit(() -> view.fireEvent(new KeyEvent(KeyEvent.KEY_TYPED, text, "", KeyCode.UNDEFINED, false, false, false, false)));
  }

  void delete() { key(KeyCode.BACK_SPACE, "\b"); }
  void enter() { key(KeyCode.ENTER, "\r"); }
  private void key(KeyCode code, String text) {
    submit(() -> {
      view.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, false, false, false, false));
      view.fireEvent(new KeyEvent(KeyEvent.KEY_TYPED, text, "", KeyCode.UNDEFINED, false, false, false, false));
      view.fireEvent(new KeyEvent(KeyEvent.KEY_RELEASED, "", "", code, false, false, false, false));
    });
  }

  @Override public void run() { enqueue(this::release); }

  private void release() {
    if (closed) return;
    closed = true;
    if (timer != null) timer.stop();
    if (engine != null) {
      AndroidNavigation.clear(engine);
      engine.getLoadWorker().cancel();
      engine.load(null);
    }
    if (stage != null) stage.close();
    latest = scratch = null;
    snapshot = null;
    engine = null;
    view = null;
    stage = null;
  }
}
