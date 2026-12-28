package com.sun.webkit.network;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.channels.UnresolvedAddressException;

/** Information the Android side needs during WebKit's native error dispatch. */
public final class AndroidDelivery {
  private AndroidDelivery() {}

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
