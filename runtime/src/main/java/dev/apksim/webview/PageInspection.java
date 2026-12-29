package dev.apksim.webview;

import android.webkit.WebView;
import java.lang.reflect.Proxy;
import java.util.concurrent.CompletableFuture;

/** Read the page belonging to this displayed WebView, on its engine's own thread. */
public interface PageInspection {
  void inspect(boolean frame, CompletableFuture<String> reply);

  static void read(WebView view, boolean frame, CompletableFuture<String> reply) {
    var provider = view.getWebViewProvider();
    if (provider != null && Proxy.isProxyClass(provider.getClass())
        && Proxy.getInvocationHandler(provider) instanceof SimWebView.Provider owner && owner.web() == view) {
      owner.backend().inspect(frame, reply);
    } else {
      reply.complete("{\"status\":\"unavailable\"}");
    }
  }
}
