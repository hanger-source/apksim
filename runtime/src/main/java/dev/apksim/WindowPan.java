package dev.apksim;

import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.OverScroller;

/**
 * A surface that reports distances but supplies no momentum. Only the tracker
 * sees positions. Apps receive scroll events, never a synthetic press or tap.
 * AppKit momentum, discrete wheels and scripted input stay out of this path.
 */
final class WindowPan {
  private View target;
  private SimWindow.Event anchor;
  private long last;
  private VelocityTracker tracker;
  private OverScroller fling;
  private float x, y;

  boolean active() { return target != null; }
  View target() { return target; }
  long lastSample() { return last; }

  void cancel() {
    if (tracker != null) tracker.recycle();
    if (fling != null) fling.forceFinished(true);
    tracker = null;
    fling = null;
    target = null;
    anchor = null;
    x = y = 0;
  }

  void add(View root, SimWindow.Event e, long at) {
    if (root != target || tracker == null || anchor.type() != e.type()
        || at - last > ShadowSimVelocityTracker.STOPPED_NANOS) {
      cancel();
      target = root;
      tracker = VelocityTracker.obtain();
    }
    x += e.horizontal();
    y += e.value();
    long ms = at / 1_000_000;
    MotionEvent sample = MotionEvent.obtain(ms, ms, MotionEvent.ACTION_MOVE, x, y, 0);
    try {
      tracker.addMovement(sample);
    } finally {
      sample.recycle();
    }
    anchor = e;
    last = at;
  }

  void lift(long at) {
    if (tracker == null) return;
    if (at - last > ShadowSimVelocityTracker.STOPPED_NANOS) {
      cancel(); // held still before lifting
      return;
    }
    ViewConfiguration config = ViewConfiguration.get(target.getContext());
    tracker.computeCurrentVelocity(1000, config.getScaledMaximumFlingVelocity());
    int vx = Math.round(tracker.getXVelocity()), vy = Math.round(tracker.getYVelocity());
    int min = config.getScaledMinimumFlingVelocity();
    if (Math.abs(vx) < min) vx = 0;
    if (Math.abs(vy) < min) vy = 0;
    if ((vx == 0 && vy == 0) || Math.hypot(x, y) < config.getScaledTouchSlop()) {
      cancel();
      return;
    }
    tracker.recycle();
    tracker = null;
    x = y = 0;
    fling = new OverScroller(target.getContext());
    fling.fling(0, 0, vx, vy, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE);
  }

  /** Advance on the same Android clock and input turns as the app. */
  SimWindow.Event next(long now) {
    if (tracker != null) {
      if (now - last < ShadowSimVelocityTracker.STOPPED_NANOS) return null;
      // Some compositors omit both source and axis_stop. Only those streams
      // end at the tracker's own sample gap. A paused finger has no velocity.
      if (anchor.type() == SimWindow.PAN_UNPHASED) lift(last);
      else cancel();
    }
    if (fling == null) return null;
    if (!fling.computeScrollOffset()) {
      cancel();
      return null;
    }
    float dx = fling.getCurrX() - x, dy = fling.getCurrY() - y;
    x = fling.getCurrX();
    y = fling.getCurrY();
    return dx == 0 && dy == 0 ? null
        : new SimWindow.Event(SimWindow.SCROLL_PIXELS, anchor.x(), anchor.y(), dy, dx);
  }
}
