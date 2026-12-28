package dev.apksim.adapterfixture;

import android.app.Activity;
import android.graphics.Color;
import android.icu.text.Normalizer2;
import android.os.Bundle;
import android.webkit.WebView;
import android.widget.EditText;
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
    setContentView(layout);
    page.loadDataWithBaseURL("https://fixture.invalid/",
        "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>"
        + "<style>body{margin:0;background:transparent}button{position:fixed;top:0;left:0;"
        + "width:50%;height:100%;border:0;background:#e04030;appearance:none;-webkit-appearance:none}</style>"
        + "<button onclick=\"this.style.background='#20b060'\">Tap</button>",
        "text/html", "utf-8", null);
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
