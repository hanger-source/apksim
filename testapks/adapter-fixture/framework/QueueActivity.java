package dev.apksim.adapterfixture;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.TextView;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class QueueActivity extends Activity {
  private final StringBuilder result = new StringBuilder();
  private final HandlerThread[] threads = new HandlerThread[6];

  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    TextView status = new TextView(this);
    status.setText("Testing empty queues");
    setContentView(status);
    new Thread(() -> {
      try {
        CountDownLatch ready = new CountDownLatch(threads.length);
        for (int i = 0; i < threads.length; i++) {
          HandlerThread thread = new HandlerThread("fixture-idle-" + i);
          threads[i] = thread;
          thread.start();
          new Handler(thread.getLooper()).post(ready::countDown);
        }
        await(ready);
        try {
          idle();
        } catch (LinkageError | SecurityException unavailable) {
          System.err.println("adapter-queue counters unavailable " + unavailable);
          result.append("idle=BLOCKED ");
        }
        delivery(threads[0]);
        shutdown(threads[1], false);
        shutdown(threads[2], true);
      } catch (Exception | LinkageError failure) {
        System.err.println("adapter-queue " + failure);
        failure.printStackTrace();
      } finally {
        for (HandlerThread thread : threads) if (thread != null && thread.isAlive()) thread.quit();
        for (HandlerThread thread : threads) {
          if (thread == null) continue;
          try {
            thread.join(1000);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        }
        record("stopped", Arrays.stream(threads).allMatch(t -> t != null && !t.isAlive()));
        runOnUiThread(() -> status.setText(result.toString() + "DONE"));
      }
    }, "fixture-queue-check").start();
  }

  private void record(String name, boolean ok) {
    result.append(name).append(ok ? "=OK " : "=ERR ");
  }

  private static void await(CountDownLatch latch) throws InterruptedException {
    if (!latch.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("queue timeout");
  }

  private void idle() throws InterruptedException {
    Handler main = new Handler(Looper.getMainLooper());
    ThreadMXBean bean = ManagementFactory.getThreadMXBean();
    long[] ids = Arrays.stream(threads).mapToLong(Thread::getId).toArray();
    long[] waits = new long[ids.length];
    int[] groups = new int[20];
    long start = SystemClock.uptimeMillis();
    // Only the main queue gets work. Sample after distinct clock advances.
    for (int tick = -1; tick < groups.length; tick++) {
      CountDownLatch pulse = new CountDownLatch(1);
      main.postDelayed(pulse::countDown, 25);
      await(pulse);
      ThreadInfo[] info = bean.getThreadInfo(ids, 0);
      for (int i = 0; i < ids.length; i++) {
        if (info[i] == null) throw new IllegalStateException("lost worker " + i);
        long now = info[i].getWaitedCount();
        if (tick >= 0 && now > waits[i]) groups[tick]++;
        waits[i] = now;
      }
    }
    long elapsed = SystemClock.uptimeMillis() - start;
    long waves = Arrays.stream(groups).filter(n -> n >= 4).count();
    System.err.println("adapter-queue elapsedMs=" + elapsed + " rewaits=" + Arrays.toString(groups));
    // Allow an isolated spurious wake or startup disturbance.
    record("idle", elapsed >= 500 && waves <= 1);
  }

  private void delivery(HandlerThread thread) throws InterruptedException {
    Handler h = new Handler(thread.getLooper());
    StringBuffer order = new StringBuffer();
    CountDownLatch done = new CountDownLatch(1);
    Runnable old = () -> order.append('X');
    h.post(() -> {
      order.append('I');
      h.postDelayed(old, 30);
      h.post(() -> order.append('N'));
      h.postAtFrontOfQueue(() -> order.append('F'));
      h.removeCallbacks(old);
      long due = SystemClock.uptimeMillis() + 100;
      h.postAtTime(() -> {
        order.append(SystemClock.uptimeMillis() >= due ? 'D' : 'E');
        done.countDown();
      }, due);
    });
    await(done);
    System.err.println("adapter-queue order=" + order);
    record("delivery", order.toString().equals("IFND"));
  }

  private void shutdown(HandlerThread thread, boolean safe) throws InterruptedException {
    Handler h = new Handler(thread.getLooper());
    StringBuffer events = new StringBuffer();
    h.post(() -> {
      h.post(() -> events.append('R'));
      h.postDelayed(() -> events.append('L'), 60000);
      if (safe) thread.quitSafely(); else thread.quit();
      events.insert(0, 'Q');
    });
    thread.join(3000);
    String name = safe ? "safe" : "quit";
    System.err.println("adapter-queue " + name + "=" + events);
    record(name, !thread.isAlive() && events.toString().equals(safe ? "QR" : "Q"));
  }
}
