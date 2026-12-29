package javafx.scene.web;

import java.net.URLConnection;
import java.net.http.HttpClient;
import java.util.Objects;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;

/** WebKit owns one HTTP client per toolkit, shared by its pages. Configure it
 * before the first load, without changing process-wide HTTPS defaults. */
public final class AndroidTls {
  private static volatile SSLContext context;

  private AndroidTls() {}

  public static synchronized void install(SSLContext tls) {
    if (context != null) throw new IllegalStateException("WebKit TLS already configured");
    context = Objects.requireNonNull(tls);
  }

  public static HttpClient.Builder configure(HttpClient.Builder client) {
    return client.sslContext(context);
  }

  public static URLConnection configure(URLConnection connection) {
    if (connection instanceof HttpsURLConnection https) {
      https.setSSLSocketFactory(context.getSocketFactory());
    }
    return connection;
  }
}
