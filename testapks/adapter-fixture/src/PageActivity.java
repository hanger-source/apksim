package dev.apksim.adapterfixture;

import android.app.Activity;
import android.graphics.Color;
import android.icu.text.Normalizer2;
import android.os.Bundle;
import android.view.View;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebResourceError;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

public class PageActivity extends Activity {
  private TextView status;
  private boolean stopped;

  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout layout = new LinearLayout(this);
    layout.setOrientation(LinearLayout.VERTICAL);
    layout.setBackgroundColor(0xff184878);
    status = new TextView(this);
    status.setTextColor(Color.WHITE);
    status.setTextSize(18);
    status.setText("中文 " + Normalizer2.getNFCInstance().normalize("Cafe\u0301")
        + " glyph=" + status.getPaint().hasGlyph("中"));
    layout.addView(status, -1, 100);
    EditText input = new EditText(this);
    input.setSingleLine();
    input.setShowSoftInputOnFocus(false);
    input.setHint("Type here");
    input.setBackgroundColor(Color.WHITE);
    layout.addView(input, -1, 100);
    WebView page = new WebView(this);
    page.setBackgroundColor(Color.TRANSPARENT);
    page.getSettings().setJavaScriptEnabled(true);
    layout.addView(page, -1, -1);
    if (Boolean.getBoolean("adapter.damage")) {
      // Keep the window still between updates, including after input and resume.
      input.setCursorVisible(false);
      FrameLayout root = new FrameLayout(this);
      root.addView(layout);
      patch(root, 44, 240, 48, 0xffffce20);
      patch(root, 288, 640, 144, 0xffc030ac);
      setContentView(root);
    } else if (Boolean.getBoolean("adapter.mixed")) {
      FrameLayout root = new FrameLayout(this);
      root.addView(layout);
      TextView cover = new TextView(this);
      cover.setText("Show right side");
      cover.setTextColor(Color.WHITE);
      cover.setGravity(android.view.Gravity.CENTER);
      cover.setBackgroundColor(0xff803070);
      FrameLayout.LayoutParams bounds = new FrameLayout.LayoutParams(240, 260);
      bounds.leftMargin = 240;
      bounds.topMargin = 300;
      cover.setOnClickListener(v -> root.removeView(v));
      root.addView(cover, bounds);
      setContentView(root);
    } else {
      setContentView(layout);
    }
    String origin = System.getProperty("adapter.http");
    if (origin != null && origin.matches("http://127[.]0[.]0[.]1:[0-9]+")) {
      status.setText("Replace page");
      status.setOnClickListener(v -> page.loadUrl(origin + "/next"));
      page.setWebViewClient(new WebViewClient() {
        private void report(String kind, WebResourceRequest request, int code) {
          System.err.println("adapter-http " + kind + " " + request.getUrl().getPath()
              + " " + request.getMethod() + " " + request.isForMainFrame() + " " + code);
        }

        @Override public void onReceivedHttpError(WebView v, WebResourceRequest request, WebResourceResponse response) {
          report("http", request, response.getStatusCode());
        }

        @Override public void onReceivedError(WebView v, WebResourceRequest request, WebResourceError error) {
          report("network", request, error.getErrorCode());
        }

        @Override public void onPageFinished(WebView v, String url) {
          if (url.equals(origin + "/next")) status.setText("Replacement finished");
        }
      });
      page.loadUrl(origin + "/main");
      return;
    }
    page.loadDataWithBaseURL("https://fixture.invalid/",
        "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>"
        + "<style>body{margin:0;background:transparent}button{position:fixed;top:0;left:0;"
        + "width:50%;height:100%;border:0;background:#e04030;appearance:none;-webkit-appearance:none}</style>"
        + "<button onclick=\"this.style.background='#20b060'\">Tap</button>",
        "text/html", "utf-8", null);
  }

  private void patch(FrameLayout root, int x, int y, int size, int color) {
    View patch = new View(this);
    patch.setBackgroundColor(0xff606060);
    patch.setOnClickListener(v -> {
      v.setSelected(!v.isSelected());
      v.setBackgroundColor(v.isSelected() ? color : 0xff606060);
    });
    FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(size, size);
    params.leftMargin = x;
    params.topMargin = y;
    root.addView(patch, params);
  }

  @Override protected void onStop() {
    stopped = true;
    super.onStop();
  }

  @Override protected void onResume() {
    super.onResume();
    if (stopped) status.setText("RESUMED");
  }
}
