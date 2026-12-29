package dev.apksim.webview;

import android.util.DisplayMetrics;
import android.webkit.ValueCallback;
import dev.apksim.net.Net;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javafx.application.Platform;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.web.AndroidImages;
import javafx.scene.web.AndroidInspection;
import javafx.scene.web.AndroidLoadError;
import javafx.scene.web.AndroidMasks;
import javafx.scene.web.AndroidNavigation;
import javafx.scene.web.AndroidSurface;
import javafx.scene.web.AndroidTls;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import org.json.JSONObject;

/**
 * One JavaFX WebKit page. The embedded Glass display lives inside Android's window.
 * Frame delivery stops with visibility. A displayed page keeps only a weak reference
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
  private AndroidSurface surface;
  // Only the identity travels to Android. DOM access stays on the FX thread.
  volatile AndroidInspection displayed;
  private final ArrayDeque<Runnable> afterPaint = new ArrayDeque<>();
  private int width, height, generation;
  private boolean visible, closed, inline, committed, bridgeInstalled, reported;
  private long started;
  private String base, script;
  private int pageWidth, pageHeight, field;

  FxPage(LinuxWebView owner, int w, int h, DisplayMetrics screen, File data) {
    this.owner = new WeakReference<>(owner);
    density = screen.density;
    AndroidSurface.configureDisplay(screen.widthPixels, screen.heightPixels, density);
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
        AndroidTls.install(Net.newPlatformTls());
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
      AndroidImages.install(WebImages::decode);
      view = new WebView();
      view.setContextMenuEnabled(false);
      engine = view.getEngine();
      AndroidLoadError.listen(view, error -> post(app -> app.failed(error)),
          response -> post(app -> app.httpError(response)));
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
        if (doc != null && !closed && engine.getLoadWorker().isRunning()) commit(base);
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
            retireDocument();
            started = System.nanoTime();
            committed = bridgeInstalled = reported = false;
            post(app -> app.started(to));
            reportSlowLoad(new WeakReference<>(this), started);
          }
          case SUCCEEDED -> {
            AndroidNavigation.clear(engine);
            commit(to);
            if (!engine.isJavaScriptEnabled()) applyMasks();
            var history = engine.getHistory();
            int index = history.getCurrentIndex(), size = history.getEntries().size();
            post(app -> { app.history(index, size); app.finished(to); });
            report("document loaded " + AndroidImages.status(engine));
          }
          // WebKit's page listener reports the main-frame failure with its
          // request. Do not notify the client again from the load worker.
          case FAILED -> AndroidNavigation.clear(engine);
          case CANCELLED -> {
            AndroidNavigation.clear(engine);
            report("load stopped");
          }
          default -> {}
        }
      });
      size(w, h);
      surface = new AndroidSurface(view, width, height, density, this::draw);
    } catch (Exception | LinkageError e) {
      System.err.println("[apksim] webview: WebKit initialization failed: " + e.getClass().getName());
      if (surface != null) surface.hide();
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
      surface.discard();
      script = js ? bridge : null;
      try {
        engine.setJavaScriptEnabled(js);
        if (agent != null && !agent.isBlank()) engine.setUserAgent(agent);
        if (data == null) AndroidNavigation.load(engine, to, headers);
        else {
          String type = mime == null || mime.isBlank() ? "text/html" : mime.split(";", 2)[0].trim();
          String content = "text/html".equalsIgnoreCase(type) ? document(data, script) : data;
          if (to.regionMatches(true, 0, "http://", 0, 7) || to.regionMatches(true, 0, "https://", 0, 8)) {
            AndroidNavigation.loadDocument(engine, to, content, type);
          } else {
            engine.loadContent(content, type);
          }
        }
      } catch (RuntimeException e) {
        AndroidNavigation.clear(engine);
        post(app -> app.failed(to, e.getClass().getSimpleName()));
      }
    });
  }

  // Preserve the document's doctype. Its first script may already call an
  // @JavascriptInterface. Never export Java objects through JSObject.setMember.
  static String document(String data, String script) {
    if (script == null) return data;
    String prefix = "<script>" + script.replace("<", "\\u003c") + "</script>";
    var match = HEAD.matcher(data);
    if (!match.find()) { match = PREAMBLE.matcher(data); match.find(); }
    return data.substring(0, match.end()) + prefix + data.substring(match.end());
  }

  // The main document can paint while subresources are still loading. Notify
  // Android once per navigation, even with JavaScript or the bridge disabled.
  private void applyMasks() {
    try {
      AndroidMasks.apply(engine);
    } catch (RuntimeException e) {
      System.err.println("[apksim] webview: mask layout failed: " + e.getClass().getSimpleName());
    }
  }

  private void commit(String to) {
    if (!committed) {
      committed = true;
      displayed = new AndroidInspection();
      surface.discard();
      if (engine.isJavaScriptEnabled()) applyMasks();
      post(app -> app.committed(to));
      report("document committed");
    }
    if (bridgeInstalled || script == null || !engine.isJavaScriptEnabled()) return;
    try { engine.executeScript(script); bridgeInstalled = true; }
    catch (RuntimeException e) {
      System.err.println("[apksim] webview: interface installation failed: " + e.getClass().getSimpleName());
    }
  }

  private void report(String event) {
    System.err.println("[apksim] webview: Linux " + event + " view=" + Integer.toHexString(System.identityHashCode(this))
        + " load=" + generation + " elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
  }

  // A pending diagnostic must not keep a closed WebKit page or its engine alive.
  private static void reportSlowLoad(WeakReference<FxPage> ref, long navigation) {
    CompletableFuture.delayedExecutor(5, TimeUnit.SECONDS, Platform::runLater).execute(() -> {
      FxPage page = ref.get();
      if (page == null || page.closed || page.started != navigation || !page.engine.getLoadWorker().isRunning()) return;
      page.report("loading " + (page.committed ? AndroidImages.status(page.engine) : "waiting for document"));
    });
  }

  void evaluate(String source, ValueCallback<String> result) {
    enqueue(() -> {
      if (closed) return;
      String answer = "null";
      if (engine != null) {
        try {
          Object value = engine.executeScript("JSON.stringify((0,eval)(" + JSONObject.quote(source) + "))");
          if (value instanceof String s && !s.equals("undefined")) answer = s;
        } catch (RuntimeException e) {
          System.err.println("[apksim] webview: evaluation failed: " + e.getClass().getSimpleName());
        }
      }
      String json = answer;
      if (result != null) post(app -> result.onReceiveValue(json));
    });
  }

  void resize(int width, int height, DisplayMetrics screen) {
    AndroidSurface.configureDisplay(screen.widthPixels, screen.heightPixels, density);
    submit(() -> size(width, height));
  }

  private void size(int w, int h) {
    width = Math.clamp(w, 1, 8192);
    height = Math.clamp(h, 1, Math.min(8192, (8 << 20) / width));
    if (surface != null) surface.resize(width, height);
  }

  void visible(boolean show) {
    submit(() -> {
      if (visible == show) return;
      visible = show;
      if (show) surface.show();
      else {
        surface.hide();
        finishReads();
        WebImages.clear();
      }
    });
  }

  private void draw(int[] pixels, Runnable consumed) {
    LinuxWebView app = owner.get();
    if (app == null) { consumed.run(); release(); return; }
    if (!committed && engine.getLoadWorker().isRunning()) { consumed.run(); return; }
    if (!reported) {
      report("frame " + width + "x" + height);
      reported = true;
    }
    app.frame(generation, width, height, pixels, consumed);
    finishReads();
    inspectLayout();
  }

  void inspect(AndroidInspection document, boolean frame, CompletableFuture<String> reply,
               Consumer<String> send) {
    enqueue(() -> {
      if (reply.isDone()) return;
      Runnable read = () -> {
        if (reply.isDone()) return;
        if (closed || !visible || document != displayed) {
          reply.complete("{\"status\":\"gone\"}");
          return;
        }
        try {
          send.accept(new JSONObject(document.read(engine)).toString());
        } catch (RuntimeException | LinkageError failure) {
          reply.completeExceptionally(failure);
        }
      };
      if (!frame || closed || !visible || document != displayed) {
        read.run();
        return;
      }
      try {
        if (afterPaint.isEmpty()) surface.requestPaint();
        afterPaint.add(read);
        reply.whenComplete((v, ex) -> { if (ex != null) enqueue(() -> afterPaint.remove(read)); });
      } catch (RuntimeException | LinkageError failure) {
        reply.completeExceptionally(failure);
      }
    });
  }

  private void finishReads() {
    while (!afterPaint.isEmpty()) afterPaint.remove().run();
  }

  private void retireDocument() {
    displayed = null;
    finishReads();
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
      surface.tap(x, y);
      inspectLayout();
    });
  }

  void scroll(float x, float y, float dx, float dy, boolean direct) {
    submit(() -> surface.scroll(x, y, dx, dy, direct));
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
    retireDocument();
    if (engine != null) {
      surface.hide();
      if (visible) WebImages.clear();
      AndroidNavigation.clear(engine);
      engine.getLoadWorker().cancel();
      engine.load(null);
    }
    engine = null;
    view = null;
    surface = null;
  }
}
