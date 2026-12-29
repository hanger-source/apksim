package dev.apksim.webview;

import android.net.Uri;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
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

  static WebResourceResponse response(String type, String encoding, int status, Map<String, String> headers) {
    // The public constructor rejects nonstandard statuses, e.g. 999.
    return new WebResourceResponse(true, type, encoding, status, reason(status), headers, null);
  }

  /** WebKit does not give the server's words. Android's for a server that has none (HTTP/2) are the last. */
  private static String reason(int status) {
    return switch (status) {
      case 400 -> "Bad Request";
      case 401 -> "Unauthorized";
      case 403 -> "Forbidden";
      case 404 -> "Not Found";
      case 405 -> "Method Not Allowed";
      case 429 -> "Too Many Requests";
      case 500 -> "Internal Server Error";
      case 502 -> "Bad Gateway";
      case 503 -> "Service Unavailable";
      case 504 -> "Gateway Timeout";
      default -> "UNKNOWN REASON";
    };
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
