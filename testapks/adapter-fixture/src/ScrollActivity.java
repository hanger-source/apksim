package dev.apksim.adapterfixture;

import android.app.Activity;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Local article with two fixed Android labels and an independently scrolling reading area. */
public class ScrollActivity extends Activity {
  private WebView page;
  private TextView header;
  private String mode;

  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    header = new TextView(this);
    TextView footer = new TextView(this);
    header.setBackgroundColor(0xff184878);
    footer.setBackgroundColor(0xff184878);
    header.setTextColor(0xffffffff);
    footer.setTextColor(0xffffffff);
    header.setOnClickListener(v -> show(mode.equals("frame") ? "nested" : mode.equals("nested") ? "inline" : "frame"));
    header.setOnGenericMotionListener((v, event) -> {
      if (event.getActionMasked() != MotionEvent.ACTION_SCROLL) return false;
      header.setText("wheel H=" + event.getAxisValue(MotionEvent.AXIS_HSCROLL)
          + " V=" + event.getAxisValue(MotionEvent.AXIS_VSCROLL));
      return true;
    });
    page = new WebView(this);
    page.getSettings().setJavaScriptEnabled(true);
    page.setWebChromeClient(new WebChromeClient() {
      @Override public void onReceivedTitle(WebView view, String title) {
        if (title != null && title.startsWith("reading ")) footer.setText(title);
      }
    });
    root.addView(header, -1, 80);
    root.addView(page, new LinearLayout.LayoutParams(-1, 0, 1));
    root.addView(footer, -1, 80);
    setContentView(root);
    String origin = System.getProperty("adapter.http");
    if (origin != null && origin.matches("http://127[.]0[.]0[.]1:[0-9]+")) {
      header.setText("阅读须知 · 跨源文档");
      header.setOnClickListener(null);
      page.loadUrl(origin + "/reader");
    } else {
      show("frame");
    }
  }

  private void show(String next) {
    mode = next;
    boolean document = mode.equals("frame");
    boolean embedded = !mode.equals("inline");
    header.setText("阅读须知 · " + (document ? "嵌入文档" : embedded ? "嵌套滚动" : "页内滚动"));
    String base = "<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
        + "<style>body{margin:0}iframe{display:block;border:0;width:100%;height:100vh}</style>";
    String article = "<style>#reader{" + (document ? "min-height:100vh;" : "height:100vh;overflow:auto;")
        + "background:#184878;color:white}"
        + "button{border:0;padding:0;background:#e04030;color:white;font-size:18px;width:100%;height:80px;"
        + "appearance:none;-webkit-appearance:none}section{height:80px;overflow:auto;white-space:nowrap}"
        + "section button{background:#2070c0}section button+button{background:#20b060}"
        + "p{margin:0;padding:20px;min-height:100px;background:#8040b0}</style>"
        + "<div id=reader><button id=expand>展开说明</button><div id=bodyText hidden></div></div>"
        + "<script>let rows=[], picked=0;"
        + "function report(){top.document.title='reading " + mode + " '"
        + "+[+!bodyText.hidden,Math.round(" + (document ? "window.scrollY" : "reader.scrollTop") + "),"
        + "Math.round(top.scrollY),Math.round(" + (document ? "reader.scrollTop" : "window.scrollY") + "),"
        + "picked,...rows.map(r=>Math.round(r.scrollLeft))].join('/')}"
        + "for(let i=1;i<=3;i++){let row=document.createElement('section');"
        + "row.innerHTML='<button>第 '+i+' 行 · 上午</button><button>第 '+i+' 行 · 下午</button>';"
        + "row.lastChild.onclick=()=>{picked=i;row.lastChild.style.background='#ffce20';report()};"
        + "row.onscroll=report;rows.push(row);bodyText.appendChild(row)}"
        + "for(let i=1;i<=16;i++){let p=document.createElement('p');"
        + "p.textContent='第 '+i+' 节　阅读结束后，请将书本放回原位，保持桌面整洁。';bodyText.appendChild(p)}"
        + "expand.onclick=()=>{bodyText.hidden=false;expand.textContent='已展开';report()};"
        + "reader.onscroll=report;window.onscroll=report;top.onscroll=report;report()</script>";
    // Give the outer document room to move so a misrouted swipe is observable.
    String content = embedded ? "<iframe srcdoc=\"" + TextUtils.htmlEncode(base + article) + "\"></iframe>" : article;
    page.loadDataWithBaseURL("https://fixture.invalid/", base + content + "<div style='height:100vh'></div>",
        "text/html", "utf-8", null);
  }
}
