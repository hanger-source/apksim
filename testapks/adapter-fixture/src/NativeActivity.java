package dev.apksim.adapterfixture;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.system.Os;
import android.text.Layout;
import android.text.Spannable;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import dev.apksim.composeapp.DepJavaFixture;
import dev.apksim.composeapp.PageFixtures;

public class NativeActivity extends Activity {
  private final StringBuilder report = new StringBuilder();

  private void probe(String name, Runnable run) {
    report.append(name).append('=');
    try {
      run.run();
      report.append("ok");
    } catch (LinkageError | RuntimeException e) {
      report.append(e);
      e.printStackTrace();
    }
    report.append(' ');
  }

  private static boolean available(String name) {
    try {
      System.loadLibrary(name);
      return true;
    } catch (UnsatisfiedLinkError expected) {
      return false;
    }
  }

  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    String abi = Build.SUPPORTED_ABIS[0];
    report.append("build=").append(abi).append(' ');
    probe("uname", () -> report.append(Os.uname().machine).append('/'));
    probe("negative", () -> {
      if (available("adapter_absent")) throw new IllegalStateException("unexpected load");
    });
    probe("deps", () -> {
      System.loadLibrary("depjavaparent");
      report.append(DepJavaFixture.childOnLoadRan + "/" + DepJavaFixture.parentValue() + "/"
          + DepJavaFixture.childValue() + "/" + DepJavaFixture.grandValue() + "/"
          + DepJavaFixture.shadowedValue() + "/");
    });
    probe("register", () -> {
      System.loadLibrary("depjavareg");
      report.append(DepJavaFixture.registeredOverride() + "/");
      System.loadLibrary("depjavareguser");
      report.append(DepJavaFixture.regUserValue() + "/" + DepJavaFixture.registeredOverride() + "/");
    });
    probe("relro", () -> {
      System.loadLibrary("pagefixture4k");
      report.append(new PageFixtures().check4k()).append('/');
    });
    probe("marker", () -> {
      for (String cpu : new String[]{"arm64-v8a", "x86_64"}) {
        if (available("marker_" + cpu)) report.append(cpu).append('/');
      }
    });
    // Imports NDK media APIs. Loading must not require a host media implementation.
    probe("media", () -> System.loadLibrary("missingfixture"));
    TextView result = new TextView(this);
    result.setText(report.append("DONE").toString());
    LinearLayout page = new LinearLayout(this);
    page.setOrientation(LinearLayout.VERTICAL);
    page.setBackgroundColor(0xffeef2f6);
    int pad = dp(16);
    page.setPadding(pad, pad, pad, pad);
    TextView selection = label("已选：无");
    TextView details = label("已打开：无");
    page.addView(selection);
    addCard(page, selection, details, "晨读", "每天阅读十分钟", "本周共五次", "从短篇开始");
    addCard(page, selection, details, "夜跑", "每次慢跑三公里", "每周两晚", "沿河往返");
    page.addView(details);
    result.setTextColor(0xff586478);
    result.setTextSize(12);
    page.addView(result, new LinearLayout.LayoutParams(-1, 0, 1));
    TextView remind = label("阅读提醒");
    remind.setGravity(Gravity.CENTER);
    remind.setOnClickListener(v -> {
      v.setSelected(!v.isSelected());
      v.setBackgroundColor(v.isSelected() ? 0xffc8eadc : 0xffffffff);
    });
    remind.setBackgroundColor(0xffffffff);
    page.addView(remind);
    LinearLayout bar = new LinearLayout(this);
    page.addView(bar, -1, dp(72));
    addTab(bar, "首页", android.R.drawable.ic_menu_view);
    addTab(bar, "书架", android.R.drawable.ic_menu_agenda);
    select(bar, bar.getChildAt(0));
    setContentView(page);
  }

  private void addTab(LinearLayout bar, String title, int drawable) {
    LinearLayout tab = new LinearLayout(this);
    tab.setOrientation(LinearLayout.VERTICAL);
    tab.setGravity(Gravity.CENTER);
    ImageView icon = new ImageView(this);
    icon.setImageResource(drawable);
    tab.addView(icon, dp(24), dp(24));
    tab.addView(label(title));
    tab.setOnClickListener(v -> select(bar, v));
    bar.addView(tab, new LinearLayout.LayoutParams(0, -1, 1));
  }

  private void select(LinearLayout bar, View current) {
    for (int i = 0; i < bar.getChildCount(); i++) {
      LinearLayout tab = (LinearLayout) bar.getChildAt(i);
      boolean active = tab == current;
      tab.setSelected(active);
      ImageView icon = (ImageView) tab.getChildAt(0);
      TextView caption = (TextView) tab.getChildAt(1);
      // Deliberately keep the first caption selected independently of its button.
      caption.setSelected(i == 0 || active);
      int color = active ? 0xff145ace : 0xff586478;
      icon.setColorFilter(color);
      caption.setTextColor(color);
    }
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }

  private TextView label(String text) {
    TextView view = new TextView(this);
    view.setText(text);
    view.setTextSize(17);
    view.setTextColor(0xff14263a);
    view.setPadding(0, dp(8), 0, dp(8));
    return view;
  }

  private void addCard(LinearLayout page, TextView selection, TextView details,
                       String title, String first, String second, String description) {
    String prefix = title + "　" + first + "\n" + second + "　";
    String text = prefix + "查看详情";
    // Keep the inline action in the same native text node. A link gesture
    // goes exclusively to Android's span handler, the rest to performClick.
    TextView card = new TextView(this) {
      private boolean link;
      @Override public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
          Layout layout = getLayout();
          float x = event.getX() - getTotalPaddingLeft() + getScrollX();
          float y = event.getY() - getTotalPaddingTop() + getScrollY();
          int line = layout.getLineForOffset(prefix.length());
          link = y >= layout.getLineTop(line) && y < layout.getLineBottom(line)
              && x >= layout.getPrimaryHorizontal(prefix.length()) && x < layout.getLineRight(line);
        }
        if (!link) return super.onTouchEvent(event);
        return LinkMovementMethod.getInstance().onTouchEvent(this, (Spannable) getText(), event);
      }
    };
    card.setText(text, TextView.BufferType.SPANNABLE);
    ((Spannable) card.getText()).setSpan(new ClickableSpan() {
      @Override public void onClick(View widget) {
        details.setText("已打开：" + title + " · " + description);
      }
    }, prefix.length(), text.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
    card.setTextSize(18);
    card.setTextColor(0xff182940);
    card.setLinkTextColor(0xff145ace);
    card.setLineSpacing(dp(6), 1);
    int pad = dp(14);
    card.setPadding(pad, pad, pad, pad);
    card.setBackgroundColor(0xffffffff);
    card.setOnClickListener(v -> selection.setText("已选：" + title));
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
    params.bottomMargin = dp(12);
    page.addView(card, params);
  }
}
