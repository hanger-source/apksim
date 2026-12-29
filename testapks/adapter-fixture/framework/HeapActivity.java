package dev.apksim.adapterfixture;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.View;
import java.util.Arrays;
import java.util.zip.CRC32;

public final class HeapActivity extends Activity {
  private static byte[][] allocate(int mib) {
    byte[][] data = new byte[mib * 4][256 * 1024];
    for (int i = 0; i < data.length; i++) Arrays.fill(data[i], (byte) (i + 1));
    return data;
  }

  private static long checksum(byte[][] data) {
    CRC32 crc = new CRC32();
    for (byte[] block : data) crc.update(block);
    return crc.getValue();
  }

  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    setContentView(new AnimatedPage());
  }

  private final class AnimatedPage extends View {
    private final byte[][] live = allocate(48);
    private byte[][] temporary = allocate(96);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private long first, last, longest, collected, nextSample;
    private int frames, taps, samples;

    AnimatedPage() {
      super(HeapActivity.this);
      paint.setTextSize(24);
      paint.setColor(0xffffffff);
      setOnClickListener(v -> taps++);
    }

    private void report(String phase) {
      Runtime vm = Runtime.getRuntime();
      long committed = vm.totalMemory();
      System.err.println("adapter-heap " + phase + " committed=" + committed
          + " used=" + (committed - vm.freeMemory()) + " frames=" + frames
          + " maxGapUs=" + longest / 1000 + " taps=" + taps
          + " elapsedMs=" + (collected == 0 ? 0 : (System.nanoTime() - collected) / 1000000));
    }

    @Override protected void onDraw(Canvas canvas) {
      long now = System.nanoTime();
      if (frames++ == 0) first = last = now;
      longest = Math.max(longest, now - last);
      last = now;
      canvas.drawColor((taps & 1) == 0 ? 0xff184878 : 0xff20b060);
      canvas.drawText("Heap animation   |   Taps " + taps, 24, 80, paint);
      float x = 40 + (getWidth() - 80) * (float) (.5 + .5 * Math.sin((now - first) * 4e-9));
      canvas.drawCircle(x, getHeight() / 2f, 32, paint);
      postInvalidateOnAnimation();

      if (temporary != null && now - first >= 1000000000L) {
        report("peak");
        // Include the collection pause in the first interval, but exclude startup.
        longest = 0;
        temporary = null;
        System.gc();
        collected = System.nanoTime();
        nextSample = collected + 1000000000L;
        report("collected");
      } else if (collected != 0 && now >= nextSample && samples < 10) {
        nextSample += 1000000000L;
        report("sample");
        longest = 0;
        if (++samples == 10) System.err.println("adapter-heap crc32=" + checksum(live));
      }
    }
  }
}
