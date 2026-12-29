package dev.apksim;

import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * The last step of View's generic motion dispatch. AndroidX handles the wheel outside the touch
 * lifecycle: RecyclerView can move and still return false. Paged lists also need the drag and release
 * transitions so their own SnapHelper, selection callbacks and tab indicators agree on the page.
 */
public final class WheelScroll {
  private WheelScroll() {}

  // AndroidX belongs to the APK. Bind the wheel lifecycle to RecyclerView itself, including for
  // non-public subclasses such as ViewPager2's RecyclerViewImpl.
  private record Recycler(Method listener, Method state, Method setState) {}

  private static final ClassValue<Recycler> RECYCLERS = new ClassValue<>() {
    @Override protected Recycler computeValue(Class<?> type) {
      if (type == ViewGroup.class) return null;
      if (!type.getName().equals("androidx.recyclerview.widget.RecyclerView")) return get(type.getSuperclass());
      try {
        // setScrollState drives both the layout manager and every scroll listener in AndroidX order.
        Method set = type.getDeclaredMethod("setScrollState", int.class);
        set.setAccessible(true);
        return new Recycler(type.getMethod("getOnFlingListener"), type.getMethod("getScrollState"), set);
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

  private static boolean snaps(Object listener) {
    if (listener == null) return false;
    for (Class<?> c = listener.getClass(); c != null; c = c.getSuperclass()) {
      if (c.getName().equals("androidx.recyclerview.widget.SnapHelper")) return true;
    }
    return false;
  }

  public static boolean dispatch(View target, MotionEvent event) {
    if (event.getActionMasked() != MotionEvent.ACTION_SCROLL || !event.isFromSource(InputDevice.SOURCE_MOUSE)
        || !(target instanceof ViewGroup group)) return target.onGenericMotionEvent(event);
    Recycler api = RECYCLERS.get(group.getClass());
    if (api == null) return target.onGenericMotionEvent(event);
    try {
      if (!acceptsInput(group)) return false;
      if (group.isAttachedToWindow() && snaps(api.listener.invoke(group))) {
        int dx = (int) Math.signum(event.getAxisValue(MotionEvent.AXIS_HSCROLL));
        int dy = (int) -Math.signum(event.getAxisValue(MotionEvent.AXIS_VSCROLL));
        if ((dx != 0 && group.canScrollHorizontally(dx)) || (dy != 0 && group.canScrollVertically(dy))) {
          if (!Release.start(group, api)) return false;
        }
      }
      // RecyclerView offsets/recycles children; its own scrollX and scrollY generally stay zero.
      // Don't send a wheel sample that moved a nested list to the outer pager as well.
      View first = group.getChildAt(0);
      int x = first == null ? 0 : first.getLeft(), y = first == null ? 0 : first.getTop();
      boolean handled = group.onGenericMotionEvent(event);
      return handled || first != group.getChildAt(0) || first != null && (first.getLeft() != x || first.getTop() != y);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("RecyclerView wheel dispatch", e);
    }
  }

  // ACTION_SCROLL has no UP. Keep each moving list in its own drag until the last wheel or
  // momentum sample. All accesses, including Host's idle check, run on the Android main thread.
  private static final IdentityHashMap<ViewGroup, Release> pending = new IdentityHashMap<>();

  static boolean pending() {
    return !pending.isEmpty();
  }

  static void beforeTouch(View root) {
    if (pending.isEmpty()) return;
    // A delayed IDLE must not end a subsequent finger drag in this window.
    for (Release release : List.copyOf(pending.values())) {
      if (release.view.getRootView() == root) {
        Release.queue.removeCallbacks(release);
        release.run();
      }
    }
  }

  private record Release(ViewGroup view, Recycler api) implements Runnable {
    private static final Handler queue = new Handler(Looper.getMainLooper());
    private static final int QUIET_MS = 100;
    private static final int IDLE = 0, DRAGGING = 1;

    static boolean start(ViewGroup view, Recycler api) throws ReflectiveOperationException {
      Release release = pending.get(view);
      if ((int) api.state.invoke(view) != DRAGGING) api.setState.invoke(view, DRAGGING);
      else if (release == null) return false;  // a real touch owns the drag
      if (release == null) {
        release = new Release(view, api);
        pending.put(view, release);
      } else queue.removeCallbacks(release);
      if (!queue.postDelayed(release, QUIET_MS)) release.run();
      return true;
    }

    @Override public void run() {
      if (pending.get(view) != this) return;
      pending.remove(view);
      if (!view.isAttachedToWindow()) return;
      try {
        if ((int) api.state.invoke(view) == DRAGGING) api.setState.invoke(view, IDLE);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("RecyclerView wheel release", e);
      }
    }
  }
}
