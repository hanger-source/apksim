package dev.apksim.adapterfixture;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

public final class ProfileActivity extends Activity {
  static native long run(int id, int count);
  private static native long pace(int operation);

  private void pacing(TextView label) {
    System.loadLibrary("adapterbench");
    label.setOnClickListener(v -> {
      if (pace(2) == 2) label.setText("Tapped");
    });
    // Let the initial screen settle before measuring either thread.
    label.postDelayed(() -> new Thread(() -> {
      if (pace(0) != 0) throw new IllegalStateException("pacing worker startup");
      try {
        while (pace(1) == 0) Thread.sleep(20);
        if (pace(1) == 1) System.err.println("adapter-pace READY");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        if (pace(3) != 0) throw new IllegalStateException("pacing worker failed or missed input");
      }
      String[] phases = {"hostStart", "host", "guestStart", "idle", "input", "resume"};
      for (int i = 0; i < phases.length; i++) {
        System.err.println("adapter-pace " + phases[i] + " " + pace(10+i) + " " + pace(16+i) + " " + pace(22+i));
      }
      System.err.println("adapter-pace DONE " + pace(4));
    }, "adapter-control").start(), 4000);
  }
  private static final String[] CASES = {
      "integer", "memcpy64", "memcpy4096", "strlen4095", "malloc_free64", "mutex_pair",
      "clock_monotonic", "sin", "crc32_4096_at0", "compress2_4096", "eglGetError", "glGetError",
      "icu_utf8_4095", "jni", "uncompress_4096", "crc32_4096_at8", "crc32_4096_at32",
      "crc32_4096_at1"
  };

  static long batch(int id, int n) {
    if (id != 13) return run(id, n);
    long sum = 0;
    for (int i = 0; i < n; i++) sum += run(-4, i);
    return sum;
  }

  static void measure(int id, String name) {
    long value = batch(id, 64);
    if (value < 0) {
      Log.i("AdapterPerf", "SKIP " + name + " " + value);
      return;
    }
    int n = 128;
    for (;;) {
      long t = run(-2, 0);
      batch(id, n);
      long elapsed = run(-2, 0) - t;
      if (elapsed >= 12000000 || n >= 33554432) break;
      n *= 2;
    }
    for (int i = 0; i < 7; i++) {
      long start = run(-1, 0);
      long cpu = run(-2, 0);
      long result = batch(id, n);
      cpu = run(-2, 0) - cpu;
      long end = run(-1, 0);
      Log.i("AdapterPerf", "BENCH " + name + " " + run(-3, 0) + " " + start + " "
          + end + " " + cpu + " " + n + " " + value + " " + result);
    }
  }

  @Override public void onCreate(Bundle b) {
    super.onCreate(b);
    TextView label = new TextView(this);
    label.setText("Measuring");
    setContentView(label);
    if (Boolean.getBoolean("adapter.pacing")) {
      pacing(label);
      return;
    }
    new Thread(() -> {
      System.loadLibrary("adapterbench");
      measure(8, "crc_before_zlib");
      long packed = run(-5, 1);
      if (packed <= 0) throw new IllegalStateException("zlib round trip " + packed);
      Log.i("AdapterPerf", "ROUNDTRIP " + packed);
      measure(8, "crc_after_zlib");
      for (int id = 0; id < CASES.length; id++) measure(id, CASES[id]);
      Log.i("AdapterPerf", "BENCH_DONE");
      runOnUiThread(() -> label.setText("Complete"));
    }, "adapter-bench").start();
  }
}
