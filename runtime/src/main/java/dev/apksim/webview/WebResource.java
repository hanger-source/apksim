package dev.apksim.webview;

import android.net.Uri;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import java.util.HashMap;
import java.util.Map;

/** Android callback values shared by the native and embedded WebKit providers. */
final class WebResource {
  private WebResource() {}

  record Request(Uri url, boolean main, String method, boolean redirect, boolean gesture, Map<String, String> headers) implements WebResourceRequest {
    Request(Uri url, boolean main, String method, boolean redirect, boolean gesture) {
      this(url, main, method, redirect, gesture, new HashMap<>());
    }

    @Override public Uri getUrl() { return url; }
    @Override public boolean isForMainFrame() { return main; }
    @Override public boolean isRedirect() { return redirect; }
    @Override public boolean hasGesture() { return gesture; }
    @Override public String getMethod() { return method; }
    @Override public Map<String, String> getRequestHeaders() { return headers; }
  }

  static final class Failure extends WebResourceError {
    private final int code;
    private final String description;

    Failure(int code, String description) {
      this.code = code;
      this.description = description;
    }

    // Robolectric's instrumented class has this, which javac does not see.
    public Object $$robo$getData() {
      return RoboData.of(this);
    }

    @Override public int getErrorCode() { return code; }
    @Override public CharSequence getDescription() { return description; }
  }
}
