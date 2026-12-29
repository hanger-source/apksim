package dev.apksim;

import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import java.lang.reflect.Method;

/**
 * The last step of View's generic motion dispatch. AndroidX handles a mouse wheel outside the touch
 * lifecycle: RecyclerView can move and still return false, and a SnapHelper never sees a transition
 * back to IDLE. Let the actual target consume the event, then ask its own helper where to settle.
 */
public final class WheelScroll {
  private WheelScroll() {}

  // AndroidX belongs to the APK. Resolve its public API on the declaring classes, including for
  // non-public subclasses such as ViewPager2's RecyclerViewImpl and PagerSnapHelperImpl.
  private record Recycler(Method listener, Method layout, Method state, Method scroll) {}

  private static final ClassValue<Recycler> RECYCLERS = new ClassValue<>() {
    @Override protected Recycler computeValue(Class<?> type) {
      if (type == ViewGroup.class) return null;
      if (!type.getName().equals("androidx.recyclerview.widget.RecyclerView")) return get(type.getSuperclass());
      try {
        return new Recycler(type.getMethod("getOnFlingListener"), type.getMethod("getLayoutManager"),
            type.getMethod("getScrollState"), type.getMethod("smoothScrollBy", int.class, int.class));
      } catch (NoSuchMethodException e) {
        System.err.println("[apksim] RecyclerView wheel API unavailable: " + e);
        return null;
      }
    }
  };

  private static boolean acceptsInput(View view) throws ReflectiveOperationException {
    ViewParent parent = view.getParent();
    if (parent == null || !parent.getClass().getName().equals("androidx.viewpager2.widget.ViewPager2")) return true;
    // ViewPager2 normally enforces these at touch dispatch. A mouse wheel bypasses that gate.
    return (boolean) parent.getClass().getMethod("isUserInputEnabled").invoke(parent)
        && !(boolean) parent.getClass().getMethod("isFakeDragging").invoke(parent);
  }

  public static boolean dispatch(View target, MotionEvent event) {
    if (event.getActionMasked() != MotionEvent.ACTION_SCROLL || !event.isFromSource(InputDevice.SOURCE_MOUSE)
        || !(target instanceof ViewGroup group)) return target.onGenericMotionEvent(event);
    Recycler api = RECYCLERS.get(group.getClass());
    if (api == null) return target.onGenericMotionEvent(event);
    try {
      if (!acceptsInput(group)) return false;
      // RecyclerView offsets/recycles children; its own scrollX and scrollY generally stay zero.
      View first = group.getChildAt(0);
      int x = first == null ? 0 : first.getLeft(), y = first == null ? 0 : first.getTop();
      boolean handled = group.onGenericMotionEvent(event);
      if (first == null || (first == group.getChildAt(0) && first.getLeft() == x && first.getTop() == y))
        return handled;

      // A moved nested list must not also scroll its parent. Free lists keep their precise offset.
      Object listener = api.listener.invoke(group);
      if (listener != null && group.isAttachedToWindow()) {
        for (Class<?> c = listener.getClass(); c != null; c = c.getSuperclass()) {
          if (c.getName().equals("androidx.recyclerview.widget.SnapHelper")) {
            new Settle(group, api, listener, c, api.layout.invoke(group)).schedule();
            break;
          }
        }
      }
      return true;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("RecyclerView wheel dispatch", e);
    }
  }

  private record Settle(ViewGroup view, Recycler api, Object listener, Class<?> snap, Object layout)
      implements Runnable {
    // ACTION_SCROLL has no UP. Re-arm only this target while wheel or momentum samples arrive.
    // Use a private Handler so removing our message can never cancel callbacks owned by the app.
    private static final Handler queue = new Handler(Looper.getMainLooper());
    private static final int QUIET_MS = 100;

    void schedule() {
      queue.removeCallbacksAndMessages(view);
      queue.postDelayed(this, view, QUIET_MS);
    }

    @Override public void run() {
      if (layout == null || !view.isAttachedToWindow() || !view.isShown()) return;
      try {
        if (api.listener.invoke(view) != listener || api.layout.invoke(view) != layout
            || (int) api.state.invoke(view) != 0 || !acceptsInput(view)) return;
        Class<?> manager = api.layout.getReturnType();
        View nearest = (View) snap.getMethod("findSnapView", manager).invoke(listener, layout);
        if (nearest == null) return;
        int[] d = (int[]) snap.getMethod("calculateDistanceToFinalSnap", manager, View.class)
            .invoke(listener, layout, nearest);
        if (d != null && (d[0] != 0 || d[1] != 0)) api.scroll.invoke(view, d[0], d[1]);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("RecyclerView wheel settling", e);
      }
    }
  }
}
