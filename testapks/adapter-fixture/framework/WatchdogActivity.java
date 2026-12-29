package dev.apksim.adapterfixture;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

public final class WatchdogActivity extends Activity {
  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    TextView view = new TextView(this);
    view.setTextColor(0xffffffff);
    view.setBackgroundColor(0xff184878);
    view.setText("Watchdog ready");
    boolean block = Boolean.getBoolean("adapter.block");
    view.setOnClickListener(v -> {
      v.setOnClickListener(null);
      // Let the tap command finish before starting the measured turn.
      v.postDelayed(() -> work(view, block), 200);
    });
    setContentView(view);
  }

  private void work(TextView view, boolean block) {
    System.err.println("adapter-watchdog start " + (block ? "block" : "pause"));
    try {
      // One long sleep would expire during SIGSTOP. Short steps leave work
      // in this same turn after SIGCONT, long enough for a watchdog poll.
      if (block) Thread.sleep(12000);
      else for (int i = 0; i < 24; i++) Thread.sleep(25);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return;
    }
    view.setText("Watchdog resumed");
    view.setBackgroundColor(0xff20b060);
    System.err.println("adapter-watchdog finished");
  }
}
