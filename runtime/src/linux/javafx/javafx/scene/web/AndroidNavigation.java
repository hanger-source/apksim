package javafx.scene.web;

import com.sun.javafx.webkit.Accessor;
import com.sun.webkit.WebPage;
import java.net.URI;
import java.util.Map;
import java.util.TreeMap;
import java.util.WeakHashMap;

/** WebView.loadUrl's additional headers belong to one navigation of one view.
 * WebEngine must still load the real URL so origin, history and subresources work normally. */
public final class AndroidNavigation {
  private record Request(URI address, Map<String, String> fields) {}
  private static final Map<WebPage, Request> pending = new WeakHashMap<>();

  private AndroidNavigation() {}

  private static URI address(String url) {
    int hash = url.indexOf('#');
    return URI.create(hash < 0 ? url : url.substring(0, hash)).normalize();
  }

  public static void load(WebEngine engine, String url, Map<String, String> fields) {
    WebPage page = Accessor.getPageFor(engine);
    synchronized (pending) {
      pending.remove(page);
      if (!fields.isEmpty()) pending.put(page, new Request(address(url), fields));
    }
    engine.load(url);
  }

  public static void clear(WebEngine engine) {
    synchronized (pending) { pending.remove(Accessor.getPageFor(engine)); }
  }

  /** Called once when WebKit dispatches a resource. Leave other pages, redirects and assets alone. */
  public static String headers(WebPage page, String url, String method, String original) {
    Request request;
    synchronized (pending) {
      request = pending.get(page);
      if (request == null || !"GET".equals(method)) return original;
      try {
        if (!request.address().equals(address(url))) return original;
      } catch (IllegalArgumentException malformed) {
        return original;
      }
      pending.remove(page);
    }
    var extra = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
    extra.putAll(request.fields());
    StringBuilder lines = new StringBuilder();
    for (String line : original.split("\n")) {
      int colon = line.indexOf(':');
      if (colon > 0 && !extra.containsKey(line.substring(0, colon))) lines.append(line).append('\n');
    }
    extra.forEach((key, value) -> lines.append(key).append(": ").append(value).append('\n'));
    return lines.toString();
  }
}
