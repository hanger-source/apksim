package javafx.scene.web;

import com.sun.javafx.webkit.Accessor;
import com.sun.webkit.LoadListenerClient;
import com.sun.webkit.network.AndroidDelivery;
import java.util.Map;
import java.util.function.Consumer;

/** WebKit finishes the document independently of subresource and fetch failures. */
public record AndroidLoadError(String url, String method, boolean main, Kind kind) {
  // WebKit reports cancelled subresources through RESOURCE_FAILED even when
  // their owning document is stopped normally by a navigation.
  private static final int CANCELLED = -999;
  public enum Kind { LOOKUP, BAD_URL, TLS, REFUSED, UNREACHABLE, RESET, TIMEOUT, REDIRECTS, NOT_FOUND, UNKNOWN }

  public record Http(String url, String method, boolean main, int status, String type,
                     String encoding, Map<String, String> headers) {}

  public static void listen(WebView view, Consumer<AndroidLoadError> receiver, Consumer<Http> http) {
    var page = Accessor.getPageFor(view.getEngine());
    var delivery = new AndroidDelivery(view, http);
    page.addLoadListenerClient(new LoadListenerClient() {
      @Override public void dispatchLoadEvent(long frame, int state, String url, String type,
                                              double progress, int error) {
        if (state == CONTENTTYPE_RECEIVED && frame == page.getMainFrame()) delivery.mainResponse();
        if (state == LOAD_FAILED) send(url, frame == page.getMainFrame(), error);
      }

      @Override public void dispatchResourceLoadEvent(long frame, int state, String url, String type,
                                                      double progress, int error) {
        if (state == RESOURCE_FAILED) send(url, false, error);
      }

      private void send(String url, boolean main, int code) {
        if (code == CANCELLED) return;
        Kind kind = switch (code) {
          case UNKNOWN_HOST -> Kind.LOOKUP;
          case MALFORMED_URL -> Kind.BAD_URL;
          case SSL_HANDSHAKE -> Kind.TLS;
          case CONNECTION_REFUSED -> Kind.REFUSED;
          case NO_ROUTE_TO_HOST -> Kind.UNREACHABLE;
          case CONNECTION_RESET -> Kind.RESET;
          case CONNECTION_TIMED_OUT -> Kind.TIMEOUT;
          case TOO_MANY_REDIRECTS -> Kind.REDIRECTS;
          case FILE_NOT_FOUND -> Kind.NOT_FOUND;
          default -> Kind.UNKNOWN;
        };
        receiver.accept(new AndroidLoadError(url, AndroidDelivery.method(), main, kind));
      }
    });
  }
}
