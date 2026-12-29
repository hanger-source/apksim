package dev.apksim.pagerfixture;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.PagerSnapHelper;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager.widget.PagerAdapter;
import androidx.viewpager.widget.ViewPager;
import androidx.viewpager2.widget.ViewPager2;

public final class PagerActivity extends Activity {
  private final int[] colors = {0xff184878, 0xff20b060, 0xff803070};
  private final int[] offsets = new int[5], peaks = new int[5];
  private TextView status;
  private final TextView[] tabs = new TextView[2];

  private void bindTab(ViewPager2 view, int slot, String name) {
    TextView tab = tabs[slot];
    tab.setOnClickListener(v -> System.err.println("adapter-tab " + name + " read "
        + view.getCurrentItem() + " " + view.getScrollState()));
    view.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
      @Override public void onPageSelected(int page) {
        // Like a tab strip, follow selection only. Never infer it from visible pixels.
        tab.setText(name + " page " + (page + 1));
        tab.setBackgroundColor(colors[page]);
        System.err.println("adapter-tab " + name + " selected " + page + " " + view.getCurrentItem());
      }

      @Override public void onPageScrollStateChanged(int state) {
        System.err.println("adapter-tab " + name + " state " + state + " " + view.getCurrentItem());
      }
    });
  }

  private void report(int row, int x) {
    offsets[row] = x;
    peaks[row] = Math.max(peaks[row], x);
    status.setText("pager " + offsets[0] + "/" + peaks[0] + " snap " + offsets[1] + "/" + peaks[1]
        + " list " + offsets[2] + "/" + peaks[2] + " v2 " + offsets[3] + "/" + peaks[3]
        + " locked " + offsets[4] + "/" + peaks[4]);
  }

  private TextView card(String label, int page) {
    TextView text = new TextView(this);
    text.setGravity(Gravity.CENTER);
    text.setTextColor(0xffffffff);
    text.setTextSize(20);
    text.setText(label + " " + (page + 1));
    text.setBackgroundColor(colors[page]);
    return text;
  }

  private ViewPager pager() {
    ViewPager view = new ViewPager(this);
    view.setAdapter(new PagerAdapter() {
      @Override public int getCount() { return colors.length; }
      @Override public boolean isViewFromObject(View v, Object item) { return v == item; }
      @Override public Object instantiateItem(ViewGroup parent, int page) {
        View item = card("ViewPager", page);
        parent.addView(item);
        return item;
      }
      @Override public void destroyItem(ViewGroup parent, int page, Object item) {
        parent.removeView((View) item);
      }
    });
    view.setOnScrollChangeListener((v, x, y, oldX, oldY) -> report(0, x));
    return view;
  }

  private RecyclerView.Adapter<RecyclerView.ViewHolder> pages(String label) {
    return pages(label, colors.length);
  }

  private RecyclerView.Adapter<RecyclerView.ViewHolder> pages(String label, int count) {
    return new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
      @Override public int getItemCount() { return count; }
      @Override public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int type) {
        TextView text = card(label, type);
        text.setLayoutParams(new RecyclerView.LayoutParams(-1, -1));
        return new RecyclerView.ViewHolder(text) {};
      }
      @Override public int getItemViewType(int position) { return position; }
      @Override public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {}
    };
  }

  private RecyclerView strip(boolean snap) {
    RecyclerView view = new RecyclerView(this);
    view.setLayoutManager(new LinearLayoutManager(this, RecyclerView.HORIZONTAL, false));
    view.setAdapter(pages(snap ? "PagerSnapHelper" : "Free list"));
    if (snap) new PagerSnapHelper().attachToRecyclerView(view);
    view.addOnScrollListener(new RecyclerView.OnScrollListener() {
      @Override public void onScrolled(RecyclerView v, int dx, int dy) {
        report(snap ? 1 : 2, v.computeHorizontalScrollOffset());
      }
    });
    return view;
  }

  private ViewPager2 modern(boolean enabled) {
    ViewPager2 view = new ViewPager2(this);
    bindTab(view, enabled ? 0 : 1, enabled ? "v2" : "locked");
    view.setAdapter(pages(enabled ? "ViewPager2" : "ViewPager2 locked"));
    view.setUserInputEnabled(enabled);
    view.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
      @Override public void onPageScrolled(int page, float fraction, int pixels) {
        report(enabled ? 3 : 4, page * view.getWidth() + pixels);
      }
    });
    return view;
  }

  private void observe(ViewPager2 view, int row, int[] travel) {
    bindTab(view, row, row == 0 ? "outer" : "inner");
    view.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
      @Override public void onPageScrolled(int page, float fraction, int pixels) {
        int x = page * view.getWidth() + pixels;
        // Travel also detects an unintended move which snapped back before inspection.
        travel[row] += Math.abs(x - offsets[row]);
        offsets[row] = x;
        status.setText("outer " + offsets[0] + "/" + travel[0] + " inner " + offsets[1] + "/" + travel[1]);
      }
    });
  }

  private ViewPager2 nested() {
    ViewPager2 outer = new ViewPager2(this);
    int[] travel = new int[2];
    observe(outer, 0, travel);
    outer.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
      @Override public int getItemCount() { return 2; }
      @Override public int getItemViewType(int position) { return position; }
      @Override public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int type) {
        View page;
        if (type == 0) {
          ViewPager2 inner = new ViewPager2(PagerActivity.this);
          observe(inner, 1, travel);
          inner.setAdapter(pages("Inner", 2));
          page = inner;
        } else {
          page = card("Outer", 1);
          page.setBackgroundColor(colors[2]);
        }
        page.setLayoutParams(new RecyclerView.LayoutParams(-1, -1));
        return new RecyclerView.ViewHolder(page) {};
      }
      @Override public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {}
    });
    return outer;
  }

  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    status = new TextView(this);
    status.setGravity(Gravity.CENTER);
    status.setTextSize(13);
    root.addView(status, -1, 40);
    LinearLayout labels = new LinearLayout(this);
    for (int i = 0; i < tabs.length; i++) {
      TextView tab = tabs[i] = new TextView(this);
      tab.setGravity(Gravity.CENTER);
      tab.setTextColor(0xffffffff);
      labels.addView(tab, new LinearLayout.LayoutParams(0, -1, 1));
    }
    root.addView(labels, -1, 40);
    if (Boolean.getBoolean("adapter.nested")) {
      root.addView(nested(), -1, -1);
      setContentView(root);
      return;
    }
    report(0, 0);
    root.addView(pager(), -1, 144);
    root.addView(strip(true), -1, 144);
    root.addView(strip(false), -1, 144);
    root.addView(modern(true), -1, 144);
    root.addView(modern(false), -1, 144);
    setContentView(root);
  }
}
