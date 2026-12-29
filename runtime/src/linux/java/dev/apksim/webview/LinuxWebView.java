package dev.apksim.webview;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebMessagePort;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.lang.ref.Cleaner;
import java.nio.IntBuffer;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import javafx.scene.web.AndroidLoadError;
import org.robolectric.fakes.RoboWebMessagePort;
import org.robolectric.fakes.RoboWebSettings;

/**
 * Android half of the optional embedded Linux WebView. The normal WebViewProvider proxy
 * dispatches here on the app thread. Only FxPage touches WebKit on the JavaFX thread.
 */
final class LinuxWebView implements PageInspection {
  private static final Cleaner CLEANER = Cleaner.create();
  private static final WebViewClient DEFAULT = new WebViewClient();
  private final WebView web;
  private final WebView.PrivateAccess view;
  private final WebSettings settings = new RoboWebSettings();
  private final Handler main = new Handler(Looper.getMainLooper());
  final JsBridge bridge = new JsBridge();
  private WebViewClient client = DEFAULT;
  private WebChromeClient chrome;
  private final float density;
  private final int slop;
  private int background = Color.WHITE;
  private Bitmap front, spare;
  private FxPage page;
  private Cleaner.Cleanable cleanup;
  private boolean attached, paused, visible, dragging, editable, password, frameReady;
  private float downX, downY, lastX, lastY;
  private int generation, progress, contentWidth, contentHeight, index, entries;
  private final EnumMap<AndroidLoadError.Kind, Integer> resourceErrors = new EnumMap<>(AndroidLoadError.Kind.class);
  private int failedResources;
  private boolean documentFinished;
  private String url, original, title;
  private volatile boolean destroyed;

  LinuxWebView(WebView web, WebView.PrivateAccess view) {
    this.web = web;
    this.view = view;
    density = web.getResources().getDisplayMetrics().density;
    slop = ViewConfiguration.get(web.getContext()).getScaledTouchSlop();
    settings.setAllowFileAccess(false);
    settings.setAllowFileAccessFromFileURLs(false);
    settings.setAllowUniversalAccessFromFileURLs(false);
    RoboWebSettings.setDefaultUserAgentOverride(WebViewShadows.userAgent(web.getContext()));
  }

  public void init(Map<String, Object> objects, boolean privateBrowsing) {
    if (objects != null) objects.forEach(bridge::add);
    web.setWillNotDraw(false);
    web.setFocusableInTouchMode(true);
  }

  public Handler getHandler(Handler own) { return own; }
  public View findFocus(View own) { return own; }
  public boolean shouldDelayChildPressedState() { return true; }
  public WebSettings getSettings() { return settings; }
  public WebViewClient getWebViewClient() { return client; }
  public void setWebViewClient(WebViewClient c) { client = c == null ? DEFAULT : c; }
  public WebChromeClient getWebChromeClient() { return chrome; }
  public void setWebChromeClient(WebChromeClient c) { chrome = c; }
  public void addJavascriptInterface(Object obj, String name) { if (name != null) bridge.add(name, obj); }
  public void removeJavascriptInterface(String name) { bridge.remove(name); }
  public WebMessagePort[] createWebMessageChannel() { return RoboWebMessagePort.createPair(); }
  public String getUrl() { return url; }
  public String getOriginalUrl() { return original; }
  public String getTitle() { return title; }
  public int getProgress() { return progress; }
  public float getScale() { return density; }
  public int getContentWidth() { return contentWidth; }
  public int getContentHeight() { return contentHeight; }
  public boolean canGoBack() { return canGoBackOrForward(-1); }
  public boolean canGoForward() { return canGoBackOrForward(1); }
  public boolean canGoBackOrForward(int n) { return index + n >= 0 && index + n < entries; }
  public void goBack() { goBackOrForward(-1); }
  public void goForward() { goBackOrForward(1); }
  public void goBackOrForward(int n) { if (page != null && canGoBackOrForward(n)) page.go(n); }
  public void clearHistory() { if (page != null) page.clearHistory(); }
  public void stopLoading() { if (page != null) page.stop(); }
  public void reload() { if (page != null) page.reload(); }

  private FxPage page() {
    if (page == null) {
      var screen = web.getResources().getDisplayMetrics();
      int w = web.getWidth(), h = web.getHeight();
      page = new FxPage(this, w > 0 ? w : screen.widthPixels, h > 0 ? h : screen.heightPixels, screen,
          web.getContext().getDir("webview", 0));
      cleanup = CLEANER.register(this, page);
      visibility();
    }
    return page;
  }

  public void loadUrl(String to) { loadUrl(to, Map.of()); }

  private static final Pattern FIELD = Pattern.compile("[!#$%&'*+.^_|`~0-9a-zA-Z-]+");
  private static final Pattern RESERVED = Pattern.compile(
      "(?i)user-agent|host|connection|content-length|transfer-encoding|upgrade|expect|proxy-.*|cookie|sec-.*");

  public void loadUrl(String to, Map<String, String> headers) {
    if (to == null || destroyed) return;
    if (to.regionMatches(true, 0, "javascript:", 0, 11)) {
      evaluateJavaScript(to.substring(11), null);
      return;
    }
    var fields = new HashMap<String, String>();
    if (headers != null) {
      headers.forEach((name, value) -> {
        if (name == null || value == null || name.isEmpty()) return;
        if (!FIELD.matcher(name).matches() || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0 || value.indexOf(0) >= 0)
          throw new IllegalArgumentException("Invalid HTTP header");
        if (!RESERVED.matcher(name).matches()) fields.put(name, value);
      });
    }
    load(to, null, null, fields);
  }

  public void loadData(String data, String mime, String encoding) {
    loadDataWithBaseURL(null, data, mime, encoding, null);
  }

  public void loadDataWithBaseURL(String base, String data, String mime, String encoding, String history) {
    if (destroyed) return;
    if (data == null) data = "";
    if ("base64".equalsIgnoreCase(encoding) && (base == null || base.startsWith("data:"))) {
      try {
        data = new String(java.util.Base64.getMimeDecoder().decode(data), java.nio.charset.StandardCharsets.UTF_8);
      } catch (IllegalArgumentException bad) {
        fail(base, "bad base64");
        return;
      }
    }
    load(base == null || base.isBlank() ? "about:blank" : base, data, mime, Map.of());
  }

  public void postUrl(String to, byte[] body) { fail(to, "POST unsupported"); }

  private void fail(String to, String reason) {
    int current = ++generation;
    if (page != null) page.stop();
    post(current, () -> failed(to, reason));
  }

  private void load(String to, String data, String mime, Map<String, String> headers) {
    int current = ++generation;
    url = original = to;
    progress = 0;
    if (page == null && data == null && "about:blank".equals(to) && bridge.isEmpty()) {
      post(current, () -> {
        started(to);
        if (generation == current && !destroyed) committed(to);
        if (generation == current && !destroyed) finished(to);
      });
      return;
    }
    // A loadContent document can itself fetch subresources. Do not start that
    // engine at all if this app cannot go online or the run restricts its network.
    if (Mac.NO_NETWORK || System.getProperty("apksim.network") != null ||
        web.getContext().checkSelfPermission(android.Manifest.permission.INTERNET)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
      fail(to, "network restricted");
      return;
    }
    if (!FxPage.canOpen(to)) {
      if (!client.shouldOverrideUrlLoading(web, to)) fail(to, "unsupported scheme");
      return;
    }
    System.err.println("[apksim] webview: Linux load " + (data == null ? "url" : "document") +
        " js=" + settings.getJavaScriptEnabled() + " size=" + web.getWidth() + "x" + web.getHeight());
    page().load(current, to, data, mime, headers, settings.getJavaScriptEnabled(), settings.getUserAgentString(), bridge.script());
  }

  public void evaluateJavaScript(String script, ValueCallback<String> result) {
    if (destroyed) return;
    if (page == null || !settings.getJavaScriptEnabled()) {
      if (result != null) post(generation, () -> result.onReceiveValue("null"));
    } else page.evaluate(script, result);
  }

  void post(int current, Runnable action) {
    main.post(() -> { if (!destroyed && generation == current) action.run(); });
  }

  @Override public void inspect(boolean frame, CompletableFuture<String> reply) {
    if (destroyed || !visible || page == null) {
      reply.complete("{\"status\":\"unavailable\"}");
      return;
    }
    int current = generation, w = web.getWidth(), h = web.getHeight();
    FxPage source = page;
    var document = source.displayed;
    if (document == null || !frameReady) {
      reply.complete("{\"status\":\"loading\"}");
      return;
    }
    source.inspect(document, frame, reply, json -> main.post(() -> {
      if (reply.isDone()) return;
      if (destroyed || !visible || !web.isShown() || generation != current || page != source
          || source.displayed != document) {
        reply.complete("{\"status\":\"gone\"}");
      } else if (front == null || !frameReady || web.getWidth() != w || web.getHeight() != h
          || front.getWidth() != w || front.getHeight() != h) {
        reply.complete("{\"status\":\"resizing\"}");
      } else reply.complete(json);
    }));
  }

  void started(String to) {
    reportLateErrors();
    url = to;
    failedResources = 0;
    documentFinished = false;
    resourceErrors.clear();
    progress = 0;
    client.onPageStarted(web, to, null);
  }

  void progress(int value) {
    if (value == progress) return;
    progress = value;
    if (chrome != null) chrome.onProgressChanged(web, value);
  }

  void title(String value) {
    title = value;
    if (chrome != null) chrome.onReceivedTitle(web, value);
  }

  void committed(String to) {
    url = to;
    bridge.committed();
    // Retain the buffers for reuse, but never paint the previous document
    // after onPageCommitVisible, even if Android draws before WebKit does.
    frameReady = false;
    web.invalidate();
    client.onPageCommitVisible(web, to);
  }

  void finished(String to) {
    int current = generation;
    System.err.println("[apksim] webview: Linux document finished, failed resources so far=" + failedResources
        + (resourceErrors.isEmpty() ? "" : " " + resourceErrors));
    documentFinished = true;
    resourceErrors.clear();
    progress(100);
    if (!destroyed && current == generation) client.onPageFinished(web, to);
  }

  void failed(String to, String reason) {
    System.err.println("[apksim] webview: Linux failed: " + reason);
    client.onReceivedError(web, WebViewClient.ERROR_UNKNOWN, reason, to);
  }

  void httpError(AndroidLoadError.Http load) {
    var request = new WebResource.Request(Uri.parse(load.url()), load.main(), load.method(), false, false);
    client.onReceivedHttpError(web, request,
        WebResource.response(load.type(), load.encoding(), load.status(), load.headers()));
  }

  void failed(AndroidLoadError load) {
    PageErrors error = switch (load.kind()) {
      case LOOKUP -> PageErrors.LOOKUP;
      case BAD_URL -> PageErrors.BAD_URL;
      case TLS -> PageErrors.TLS;
      case REFUSED -> PageErrors.REFUSED;
      case UNREACHABLE -> PageErrors.UNREACHABLE;
      case RESET -> PageErrors.RESET;
      case TIMEOUT -> PageErrors.TIMEOUT;
      case REDIRECTS -> PageErrors.REDIRECTS;
      case NOT_FOUND -> PageErrors.NOT_FOUND;
      case UNKNOWN -> PageErrors.FAILED;
    };
    // A single outage can affect dozens of images. Keep Android's callbacks
    // one-for-one, but log each error kind only once per phase, without URLs.
    if (!load.main()) failedResources++;
    if (load.main() || resourceErrors.merge(load.kind(), 1, Integer::sum) == 1) {
      System.err.println("[apksim] webview: Linux " + (load.main() ? "document" : "resource")
          + " failed: " + error.text() + (!load.main() && documentFinished ? " after document finish" : ""));
    }
    var request = new WebResource.Request(Uri.parse(load.url()), load.main(), load.method(), false, false);
    client.onReceivedError(web, request, new WebResource.Failure(error.code(), error.text()));
  }

  private void reportLateErrors() {
    if (documentFinished && !resourceErrors.isEmpty()) {
      System.err.println("[apksim] webview: Linux failed resources total=" + failedResources
          + ", after document finish=" + resourceErrors);
    }
  }

  void history(int current, int size) { index = current; entries = size; }

  void document(int w, int h, boolean text, boolean hidden) {
    if (contentWidth != w || contentHeight != h) {
      contentWidth = w;
      contentHeight = h;
      var params = web.getLayoutParams();
      if (params != null && (params.height == -2 || params.width == -2)) web.requestLayout();
    }
    if (editable != text || password != hidden) {
      editable = text;
      password = hidden;
      if (editable) web.requestFocus();
      var im = web.getContext().getSystemService(android.view.inputmethod.InputMethodManager.class);
      if (im != null && web.hasFocus()) im.restartInput(web);
    }
  }

  // At most one frame may wait for Android. The writer owns its array again only
  // after the main thread has finished copying it (or the view has gone away).
  void frame(int current, int width, int height, int[] pixels, Runnable consumed) {
    main.post(() -> {
      try {
        if (destroyed || current != generation || !visible) return;
        if (spare == null || spare.getWidth() != width || spare.getHeight() != height) {
          if (spare != null) spare.recycle();
          spare = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        }
        // The WebKit surface is premultiplied ARGB. Keep Skia's native
        // channel order, just as the host renderer does for other native images.
        WebImages.convertChannels(pixels);
        spare.copyPixelsFromBuffer(IntBuffer.wrap(pixels));
        Bitmap b = front;
        front = spare;
        spare = b;
        frameReady = true;
        web.invalidate();
      } finally { consumed.run(); }
    });
  }

  public void onDraw(Canvas canvas) {
    canvas.drawColor(background);
    if (frameReady && front != null) canvas.drawBitmap(front, web.getScrollX(), web.getScrollY(), null);
  }

  public void setBackgroundColor(int color) { background = color; web.invalidate(); }

  public void onMeasure(int widthSpec, int heightSpec) {
    int w = Math.max(1, (int) Math.ceil(contentWidth * density));
    int h = Math.max(1, (int) Math.ceil(contentHeight * density));
    if (View.MeasureSpec.getMode(widthSpec) != View.MeasureSpec.UNSPECIFIED) w = View.MeasureSpec.getSize(widthSpec);
    if (contentHeight == 0 && View.MeasureSpec.getMode(heightSpec) == View.MeasureSpec.AT_MOST) h = View.MeasureSpec.getSize(heightSpec);
    view.setMeasuredDimension(View.resolveSize(w, widthSpec), View.resolveSize(h, heightSpec));
  }

  public void onSizeChanged(int w, int h, int oldWidth, int oldHeight) {
    if (page != null && w > 0 && h > 0) page.resize(w, h, web.getResources().getDisplayMetrics());
    visibility();
  }

  public void onAttachedToWindow() { attached = true; visibility(); }
  public void onDetachedFromWindow() { attached = false; visibility(); }
  public void onWindowVisibilityChanged(int state) { visibility(); }
  public void onVisibilityChanged(View changed, int state) { visibility(); }
  public void onPause() { paused = true; visibility(); }
  public void onResume() { paused = false; visibility(); }

  private void visibility() {
    boolean now = !destroyed && attached && !paused && web.isShown() && web.getWindowVisibility() == View.VISIBLE
        && web.getWidth() > 0 && web.getHeight() > 0;
    if (page != null) page.visible(now);
    visible = now;
  }

  public boolean onGenericMotionEvent(MotionEvent e) {
    if (page == null || e.getActionMasked() != MotionEvent.ACTION_SCROLL ||
        !e.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) return view.super_onGenericMotionEvent(e);
    page.scroll(e.getX(), e.getY(),
        -e.getAxisValue(MotionEvent.AXIS_HSCROLL) * view.getHorizontalScrollFactor(),
        e.getAxisValue(MotionEvent.AXIS_VSCROLL) * view.getVerticalScrollFactor(), false);
    return true;
  }

  public boolean onTouchEvent(MotionEvent e) {
    if (page == null) return true;
    float x = e.getX(), y = e.getY();
    int action = e.getActionMasked();
    if (action == MotionEvent.ACTION_DOWN) {
      dragging = false;
      lastX = downX = x;
      lastY = downY = y;
    } else if (action == MotionEvent.ACTION_MOVE) {
      if (!dragging && Math.hypot(x - downX, y - downY) >= slop) {
        dragging = true;
        web.requestDisallowInterceptTouchEvent(true);
      }
      if (dragging) {
        page.scroll(downX, downY, x - lastX, y - lastY, true);
        lastX = x;
        lastY = y;
      }
    } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
      if (action == MotionEvent.ACTION_UP && !dragging) { web.requestFocus(); page.tap(x, y); }
      dragging = false;
    }
    return true;
  }

  public boolean dispatchKeyEvent(KeyEvent e) {
    if (page == null || !editable || PageField.theSystems(e) || client.shouldOverrideKeyEvent(web, e))
      return view.super_dispatchKeyEvent(e);
    if (e.getAction() == KeyEvent.ACTION_DOWN) {
      if (e.getKeyCode() == KeyEvent.KEYCODE_DEL) page.delete();
      else if (e.getKeyCode() == KeyEvent.KEYCODE_ENTER) page.enter();
      else if (e.getUnicodeChar() > 0) page.type(Character.toString(e.getUnicodeChar()));
      else return view.super_dispatchKeyEvent(e);
    }
    return true;
  }

  public boolean onCheckIsTextEditor() { return editable; }
  public InputConnection onCreateInputConnection(EditorInfo info) {
    if (!editable || page == null) return null;
    info.inputType = android.text.InputType.TYPE_CLASS_TEXT |
        (password ? android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD : android.text.InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT);
    return new BaseInputConnection(web, false) {
      @Override public boolean commitText(CharSequence text, int position) {
        if (page == null) return false;
        page.type(text.toString());
        return true;
      }
      @Override public boolean deleteSurroundingText(int before, int after) {
        if (page == null || before != 1 || after != 0) return false;
        page.delete();
        return true;
      }
    };
  }

  public void destroy() {
    if (destroyed) return;
    destroyed = true;
    reportLateErrors();
    bridge.clear();
    if (cleanup != null) cleanup.clean();
    page = null;
    if (front != null) front.recycle();
    if (spare != null) spare.recycle();
    front = spare = null;
  }
}
