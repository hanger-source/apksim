package com.sun.webkit.network;

import com.sun.webkit.Invoker;
import com.sun.webkit.WebPage;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import javafx.scene.web.AndroidNavigation;

/** The main resource of loadDataWithBaseURL is already in memory. Deliver it
 * through WebKit's own loader callbacks so its origin is set before any script. */
final class AndroidDocument extends URLLoaderBase {
  private volatile boolean cancelled;

  static URLLoaderBase load(WebPage page, boolean async, String url, String method, long handle) {
    // WebEngine.load is asynchronous. A synchronous subresource never claims it.
    if (!async) return null;
    var document = AndroidNavigation.takeDocument(page, url, method);
    if (document == null) return null;
    var loader = new AndroidDocument();
    Invoker.getInvoker().postOnEventThread(() -> loader.send(document, url, handle));
    return loader;
  }

  @Override protected void fwkCancel() { cancelled = true; }

  private void send(AndroidNavigation.Document document, String url, long handle) {
    if (cancelled) return;
    byte[] bytes = document.content().getBytes(StandardCharsets.UTF_8);
    twkDidReceiveResponse(200, document.mime(), "UTF-8", bytes.length, "Cache-Control: no-store\n", url, handle);
    // Each callback can cancel this navigation, including from an inline script.
    if (!cancelled && bytes.length != 0) {
      var buffer = ByteBuffer.allocateDirect(Math.min(bytes.length, 32 * 1024));
      for (int at = 0; !cancelled && at < bytes.length; ) {
        int size = Math.min(buffer.capacity(), bytes.length - at);
        buffer.clear().put(bytes, at, size).flip();
        twkDidReceiveData(buffer, 0, size, handle);
        at += size;
      }
    }
    if (!cancelled) twkDidFinishLoading(handle);
  }
}
