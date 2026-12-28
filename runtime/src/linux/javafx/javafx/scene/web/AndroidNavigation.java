package javafx.scene.web;

import com.sun.javafx.webkit.Accessor;
import com.sun.webkit.WebPage;
import java.net.URI;
import java.util.Map;
import java.util.TreeMap;
import java.util.WeakHashMap;

/** One-shot inputs to the next navigation of one WebView. A document supplied
 * by Android and an ordinary URL with additional headers are mutually exclusive. */
public final class AndroidNavigation {
  public record Document(String content, String mime) {}
  private record Request(URI address, Map<String, String> fields, Document document) {}
  private static final Map<WebPage, Request> pending = new WeakHashMap<>();

  private AndroidNavigation() {}

  private static URI address(String url) {
    int hash = url.indexOf('#');
    String raw = hash < 0 ? url : url.substring(0, hash);
    URI uri = URI.create(raw);
    if (uri.getHost() == null || uri.getScheme() == null) return uri;
    // WebKit drops default ports, escapes non-ASCII text and supplies a root
    // path before dispatching the request. Keep encoded path separators intact.
    String authority = uri.getRawAuthority();
    if ((uri.getPort() == 443 && uri.getScheme().equalsIgnoreCase("https"))
        || (uri.getPort() == 80 && uri.getScheme().equalsIgnoreCase("http"))) {
      authority = authority.substring(0, authority.lastIndexOf(':'));
    }
    String path = uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
    URI canonical = URI.create(uri.getScheme() + "://" + authority + path + query).normalize();
    return URI.create(canonical.toASCIIString());
  }

  public static void load(WebEngine engine, String url, Map<String, String> fields) {
    WebPage page = Accessor.getPageFor(engine);
    synchronized (pending) {
      pending.remove(page);
      if (!fields.isEmpty()) pending.put(page, new Request(address(url), fields, null));
    }
    engine.load(url);
  }

  /** loadContent with a base element still has an opaque origin. Android
   * loadDataWithBaseURL gives an HTTP(S) document the base URL's origin. */
  public static void loadDocument(WebEngine engine, String base, String content, String mime) {
    URI uri = address(base);
    if (uri.getHost() == null || uri.getRawUserInfo() != null ||
        !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
      throw new IllegalArgumentException("Invalid WebView document base");
    }
    WebPage page = Accessor.getPageFor(engine);
    synchronized (pending) {
      pending.put(page, new Request(uri, Map.of(), new Document(content, mime)));
    }
    engine.load(base);
  }

  public static void clear(WebEngine engine) {
    synchronized (pending) { pending.remove(Accessor.getPageFor(engine)); }
  }

  private static Request take(WebPage page, String url, String method, boolean document) {
    synchronized (pending) {
      Request request = pending.get(page);
      if (request == null || (request.document != null) != document || !"GET".equals(method)) return null;
      try {
        if (!request.address.equals(address(url))) return null;
      } catch (IllegalArgumentException malformed) {
        return null;
      }
      return pending.remove(page);
    }
  }

  public static Document takeDocument(WebPage page, String url, String method) {
    Request request = take(page, url, method, true);
    return request == null ? null : request.document;
  }

  /** Leave other pages, redirects and assets alone. */
  public static String headers(WebPage page, String url, String method, String original) {
    Request request = take(page, url, method, false);
    if (request == null) return original;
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
