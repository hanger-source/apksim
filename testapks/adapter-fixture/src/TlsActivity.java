package dev.apksim.adapterfixture;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.security.KeyStore;
import java.security.Provider;
import java.security.Security;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.ManagerFactoryParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.TrustManagerFactorySpi;
import javax.net.ssl.X509TrustManager;

public final class TlsActivity extends Activity {
  // This app trusts no servers. Its provider must not become the system WebView's verifier.
  public static final class AppTrust extends TrustManagerFactorySpi implements X509TrustManager {
    @Override protected void engineInit(KeyStore store) {}
    @Override protected void engineInit(ManagerFactoryParameters params) {}
    @Override protected TrustManager[] engineGetTrustManagers() { return new TrustManager[]{this}; }
    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    @Override public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
      throw new CertificateException("No app client trust");
    }
    @Override public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
      System.err.println("adapter-tls app verifier invoked");
      throw new CertificateException("No app server trust");
    }
  }

  private final Provider provider = new Provider("AdapterTrust", 1.0, "Fixture app trust policy") {};
  private WebView page;

  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    String algorithm = TrustManagerFactory.getDefaultAlgorithm();
    provider.put("TrustManagerFactory." + algorithm, AppTrust.class.getName());
    try {
      int rank = Security.insertProviderAt(provider, 1);
      TrustManagerFactory factory = TrustManagerFactory.getInstance(algorithm);
      factory.init((KeyStore) null);
      if (rank != 1 || factory.getProvider() != provider || !(factory.getTrustManagers()[0] instanceof AppTrust))
        throw new IllegalStateException("App provider not first");
      System.err.println("adapter-tls app provider first");
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
    page = new WebView(this);
    page.getSettings().setJavaScriptEnabled(true);
    page.setWebViewClient(new WebViewClient() {
      @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
        System.err.println("adapter-tls retained " + (Security.getProviders()[0] == provider));
        System.err.println("adapter-tls error " + request.getUrl().getHost() + " "
            + error.getErrorCode() + " " + error.getDescription());
      }
    });
    setContentView(page);
    int web = Integer.getInteger("adapter.webPort");
    int bad = Integer.getInteger("adapter.badPort");
    page.loadDataWithBaseURL("https://web.apksim.test:" + web + "/",
        "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>"
        + "<style>body{margin:0;background:#222}img{display:block;width:100%;height:300px}</style>"
        + "<img src='https://web.apksim.test:" + web + "/pixel' onerror=\"this.style.background='#803070'\">"
        + "<img src='https://bad.apksim.test:" + bad + "/pixel' onerror=\"this.style.background='#20b060'\">",
        "text/html", "UTF-8", null);
  }

  @Override protected void onDestroy() {
    page.destroy();
    if (Security.getProvider(provider.getName()) == provider) Security.removeProvider(provider.getName());
    super.onDestroy();
  }
}
