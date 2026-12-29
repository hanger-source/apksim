package dev.apksim.webview;

import android.net.Uri;
import android.webkit.WebViewClient;
import dev.apksim.net.PageProxy;

/**
 * What the app hears of a load that failed: Android's code and Chromium's name for it (AwWebResourceError).
 * Each provider translates its own network events before reporting these to Android.
 */
record PageErrors(int code, String text) {
  private static boolean saidTransport;

  static final PageErrors LOOKUP = of("net::ERR_NAME_NOT_RESOLVED", WebViewClient.ERROR_HOST_LOOKUP);
  static final PageErrors BAD_URL = of("net::ERR_INVALID_URL", WebViewClient.ERROR_BAD_URL);
  static final PageErrors REFUSED = of("net::ERR_CONNECTION_REFUSED", WebViewClient.ERROR_CONNECT);
  static final PageErrors UNREACHABLE = of("net::ERR_ADDRESS_UNREACHABLE", WebViewClient.ERROR_HOST_LOOKUP);
  static final PageErrors RESET = of("net::ERR_CONNECTION_RESET", WebViewClient.ERROR_CONNECT);
  static final PageErrors TIMEOUT = of("net::ERR_CONNECTION_TIMED_OUT", WebViewClient.ERROR_TIMEOUT);
  static final PageErrors TLS = of("net::ERR_SSL_PROTOCOL_ERROR", WebViewClient.ERROR_FAILED_SSL_HANDSHAKE);
  static final PageErrors REDIRECTS = of("net::ERR_TOO_MANY_REDIRECTS", WebViewClient.ERROR_REDIRECT_LOOP);
  static final PageErrors NOT_FOUND = of("net::ERR_FILE_NOT_FOUND", WebViewClient.ERROR_UNKNOWN);

  static final PageErrors OFFLINE = new PageErrors(WebViewClient.ERROR_HOST_LOOKUP, "net::ERR_INTERNET_DISCONNECTED");
  static final PageErrors FAILED = new PageErrors(WebViewClient.ERROR_UNKNOWN, "net::ERR_FAILED");

  /** `since`: System.nanoTime() of when the load may have begun, so that the proxy's reason is not another's. */
  static PageErrors of(String domain, long code, String url, long since) {
    if (domain.equals("WebKitErrorDomain") && code == 104) return OFFLINE;  // by the rules (webview.m, useRules and barred)
    if (domain.equals(PageFiles.DOMAIN)) {
      return code == PageFiles.DENIED ? of("net::ERR_ACCESS_DENIED", WebViewClient.ERROR_UNKNOWN)
          : code == PageFiles.NOT_FOUND ? NOT_FOUND : FAILED;
    }
    if (!domain.equals("NSURLErrorDomain")) return FAILED;
    switch ((int) code) {
      case -1000, -1002 -> { return BAD_URL; }
      case -1007 -> { return REDIRECTS; }
      case -1022 -> {
        if (!saidTransport) System.err.println("[apksim] webview: App Transport Security refuses pages: the switch for it did not hold");
        saidTransport = true;
        return FAILED;
      }
      default -> {}
    }
    PageErrors why = proxys(Uri.parse(url), since);
    if (why != null) return why;
    return switch ((int) code) {
      case -1001 -> of("net::ERR_TIMED_OUT", WebViewClient.ERROR_TIMEOUT);
      case -1003, -1006 -> LOOKUP;
      case -1004 -> REFUSED;
      case -1005 -> of("net::ERR_CONNECTION_CLOSED", WebViewClient.ERROR_CONNECT);
      case -1009 -> OFFLINE;
      case -1200, -1205, -1206 -> TLS;
      case -1201, -1204 -> of("net::ERR_CERT_DATE_INVALID", WebViewClient.ERROR_FAILED_SSL_HANDSHAKE);
      case -1202, -1203 -> of("net::ERR_CERT_AUTHORITY_INVALID", WebViewClient.ERROR_FAILED_SSL_HANDSHAKE);
      default -> FAILED;
    };
  }

  private static PageErrors of(String text, int code) {
    return new PageErrors(code, text);
  }

  private static PageErrors proxys(Uri url, long since) {
    PageProxy proxy = Mac.proxy;
    if (proxy == null || url.getHost() == null) return null;
    int port = url.getPort() >= 0 ? url.getPort() : "https".equalsIgnoreCase(url.getScheme()) ? 443 : 80;
    PageProxy.Failure f = proxy.failure(url.getHost(), port, since);
    if (f == null) return null;
    return switch (f.reason()) {
      case UNKNOWN_HOST -> LOOKUP;
      case UNREACHABLE -> UNREACHABLE;
      case OFFLINE, BLOCKED -> OFFLINE;
      case REFUSED -> REFUSED;
      case RESET -> RESET;
      case TIMED_OUT -> TIMEOUT;
      case BAD_CERTIFICATE -> of(certificate(String.valueOf(f.message())), WebViewClient.ERROR_FAILED_SSL_HANDSHAKE);
      case LEAF_REFUSED -> of("net::ERR_CERT_AUTHORITY_INVALID", WebViewClient.ERROR_FAILED_SSL_HANDSHAKE);
      case TLS -> TLS;
      case OTHER -> null;
    };
  }

  /** From the JDK's words for it. */
  private static String certificate(String message) {
    if (message.contains("subject alternative") || message.contains("No name matching")) return "net::ERR_CERT_COMMON_NAME_INVALID";
    return message.contains("validity check failed") || message.contains("NotAfter") || message.contains("NotBefore")
        ? "net::ERR_CERT_DATE_INVALID" : "net::ERR_CERT_AUTHORITY_INVALID";
  }
}
