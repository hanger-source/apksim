package com.sun.webkit.network;

import com.sun.webkit.WebPage;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.channels.UnresolvedAddressException;
import java.util.HashMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javafx.scene.web.AndroidLoadError;
import javafx.scene.web.WebView;

/** Information the Android side needs during WebKit's native error dispatch. */
public final class AndroidDelivery {
  private static final Pattern CHARSET = Pattern.compile("(?i);\\s*charset\\s*=\\s*\"?([^;\"\\s]+)");
  private final Consumer<AndroidLoadError.Http> http;
  private boolean main;

  public AndroidDelivery(WebView view, Consumer<AndroidLoadError.Http> http) {
    this.http = http;
    view.getProperties().put(AndroidDelivery.class, this);
  }

  public void mainResponse() { main = true; }

  // A 4xx/5xx may finish normally, including images and fetches that emit no
  // document event. WebKit identifies the main frame synchronously during
  // response delivery. Do not infer ownership from a URL or the current page.
  static void response(int status, String type, String encoding, long length, String headers,
                       String url, long handle, WebPage page, String verb) {
    if (status < 400 || page == null || !(page.getPageClient().getContainer() instanceof WebView view)
        || !(view.getProperties().get(AndroidDelivery.class) instanceof AndroidDelivery target)) {
      URLLoaderBase.twkDidReceiveResponse(status, type, encoding, length, headers, url, handle);
      return;
    }
    boolean outer = target.main;
    target.main = false;
    try {
      URLLoaderBase.twkDidReceiveResponse(status, type, encoding, length, headers, url, handle);
      var fields = new HashMap<String, String>();
      if (headers != null) {
        for (String line : headers.split("\n")) {
          int colon = line.indexOf(':');
          if (colon > 0) fields.put(line.substring(0, colon), line.substring(colon + 1).strip());
        }
      }
      // Android separates the media type from the character set. The loader's
      // encoding argument may instead denote a transfer coding such as gzip.
      String charset = null;
      if (type != null && type.contains(";")) {
        var match = CHARSET.matcher(type);
        if (match.find()) charset = match.group(1);
        type = type.substring(0, type.indexOf(';')).strip();
      }
      target.http.accept(new AndroidLoadError.Http(url, verb, target.main, status, type, charset, fields));
    } finally {
      target.main = outer;
    }
  }

  private static final ThreadLocal<String> method = new ThreadLocal<>();

  public static String method() { return method.get(); }

  // HttpClient reports an unresolved endpoint inside a ConnectException.
  // Give WebKit its normal UnknownHostException before it assigns the code.
  static Throwable cause(Throwable error) {
    if (error instanceof ConnectException) {
      for (Throwable t = error.getCause(); t != null; t = t.getCause()) {
        if (t instanceof UnknownHostException) return t;
        if (t instanceof UnresolvedAddressException) {
          return new UnknownHostException("Name resolution failed").initCause(error);
        }
      }
    }
    return error;
  }

  static void failed(int code, String url, String message, long handle, String verb) {
    String outer = method.get();
    method.set(verb);
    try {
      URLLoaderBase.twkDidFail(code, url, message, handle);
    } finally {
      if (outer == null) method.remove();
      else method.set(outer);
    }
  }
}
