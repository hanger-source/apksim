package dev.apksim.adapterfixture;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

public final class WheelActivity extends Activity {
  private PopupWindow window;
  private ScrollView base, panel;
  private TextView status;

  private ScrollView list(String name, int color) {
    ScrollView scroll = new ScrollView(this);
    LinearLayout rows = new LinearLayout(this);
    rows.setOrientation(LinearLayout.VERTICAL);
    for (int i = 0; i < 160; i++) {
      TextView row = new TextView(this);
      row.setText(name + " " + (i + 1));
      row.setTextSize(18);
      row.setTextColor(0xffffffff);
      row.setGravity(Gravity.CENTER_VERTICAL);
      row.setPadding(16, 0, 0, 0);
      row.setBackgroundColor(i % 2 == 0 ? color : color + 0x101010);
      rows.addView(row, -1, 96);
    }
    scroll.addView(rows);
    boolean trace = Boolean.getBoolean("adapter.traceScroll");
    scroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> {
      report();
      if (trace) System.err.println("adapter-scroll " + android.os.SystemClock.uptimeMillis()
          + " " + name + " y=" + y + " dy=" + (y - oldY));
    });
    return scroll;
  }

  private void report() {
    status.setText("baseY=" + base.getScrollY() + " panelY=" + panel.getScrollY());
  }

  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    status = new TextView(this);
    status.setTextSize(18);
    status.setTextColor(0xff14263a);
    status.setBackgroundColor(0xffffffff);
    base = list("Article", 0xff184878);
    panel = list("Index", 0xff803070);
    root.addView(status, -1, 64);
    root.addView(base, -1, -1);
    setContentView(root);
    // A non-focusable popup lets events outside its bounds reach the activity.
    window = new PopupWindow(panel, 200, 280, false);
    window.setTouchModal(false);
    root.post(() -> {
      if (isFinishing() || isDestroyed()) return;
      window.showAtLocation(root, Gravity.TOP | Gravity.LEFT, 220, 216);
      report();
    });
  }

  @Override protected void onDestroy() {
    window.dismiss();
    super.onDestroy();
  }
}
