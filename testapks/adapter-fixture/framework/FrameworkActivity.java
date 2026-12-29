package dev.apksim.adapterfixture;

import android.app.Activity;
import android.content.res.Resources;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Canvas;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.opengl.*;
import android.os.Bundle;
import android.os.Debug;
import android.view.Surface;
import android.widget.TextView;
import java.io.*;

public final class FrameworkActivity extends Activity {
  private final StringBuilder result = new StringBuilder();
  private TextView view;
  private boolean connected;
  private interface Test { void run() throws Exception; }

  private static void require(boolean ok, String detail) {
    if (!ok) throw new AssertionError(detail);
  }

  private void probe(String name, Test test) {
    try {
      test.run();
      result.append(name).append("=OK ");
    } catch (Exception | AssertionError | LinkageError failure) {
      System.err.println("adapter-framework " + name + " " + failure);
      failure.printStackTrace();
      result.append(name).append("=ERR ");
    }
  }

  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    probe("egl", () -> {
      EGLDisplay d = EGL14.EGL_NO_DISPLAY;
      EGLSurface s = EGL14.EGL_NO_SURFACE;
      EGLContext c = EGL14.EGL_NO_CONTEXT;
      EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
      require(d != null && c != null && s != null && d == EGL14.EGL_NO_DISPLAY
          && c == EGL14.EGL_NO_CONTEXT && s == EGL14.EGL_NO_SURFACE, "sentinels replaced");
      require(d == EGL14.eglGetCurrentDisplay() && c == EGL14.eglGetCurrentContext()
          && s == EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
          && s == EGL14.eglGetCurrentSurface(EGL14.EGL_READ), "unbound current handles");
    });
    probe("storage", this::storage);
    probe("cursor", () -> {
      try (SQLiteDatabase db = SQLiteDatabase.create(null)) {
        for (int i = 0; i < 16; i++) {
          Cursor cursor = db.rawQuery("SELECT CAST(? AS INTEGER)", new String[]{String.valueOf(i)});
          try (Cursor row = cursor) {
            require(row.moveToFirst() && row.getInt(0) == i && !row.moveToNext(), "query " + i);
          }
          require(cursor.isClosed() && db.isOpen(), "cursor lifetime");
        }
      }
    });
    probe("surfaces", this::surfaces);
    probe("bufferSize", this::bufferSize);
    probe("themeParent", this::themeParent);
    probe("tracks", this::tracks);
    probe("recorder", () -> new MediaRecorder(this).release());
    probe("encoder", this::encoder);
    result.append("DONE debug=");
    view = new TextView(this);
    setContentView(view);
    connected = Debug.isDebuggerConnected();
    view.setText(result.toString() + connected);
    view.postDelayed(poll, 100);
  }

  private final Runnable poll = new Runnable() {
    public void run() {
      boolean next = Debug.isDebuggerConnected();
      if (next != connected) {
        connected = next;
        view.setText(result.toString() + next);
      }
      view.postDelayed(this, 100);
    }
  };

  @Override protected void onDestroy() {
    if (view != null) view.removeCallbacks(poll);
    super.onDestroy();
  }

  private void storage() throws Exception {
    File file = new File(getFilesDir(), "ordinary.apk");
    try (FileOutputStream out = new FileOutputStream(file)) { out.write(1); }
    // Hidden Android framework APIs, absent from the public compile SDK.
    Class<?> inc = Class.forName("android.os.incremental.IncrementalManager");
    try (FileInputStream in = new FileInputStream(file)) {
      require(Boolean.FALSE.equals(inc.getMethod("isIncrementalFileFd", FileDescriptor.class)
          .invoke(null, in.getFD())), "regular fd");
      require(Boolean.FALSE.equals(inc.getMethod("isIncrementalPath", String.class)
          .invoke(null, file.getPath())), "ordinary path");
      require(inc.getMethod("unsafeGetFileSignature", String.class).invoke(null, file.getPath()) == null,
          "unexpected IncFS metadata");
      require(in.read() == 1, "caller fd changed");
    }
  }

  private void bufferSize() throws Exception {
    SurfaceTexture texture = new SurfaceTexture(false);
    try {
      texture.setDefaultBufferSize(73, 41);
      Surface surface = new Surface(texture);
      try {
        postFrame(surface, 73, 41);
        texture.setDefaultBufferSize(37, 89);
        postFrame(surface, 37, 89);
      } finally { surface.release(); }
    } finally { texture.release(); }
  }

  private static void postFrame(Surface surface, int w, int h) throws Exception {
    Canvas frame = surface.lockCanvas(null);
    try {
      require(frame.getWidth() == w && frame.getHeight() == h,
          "expected " + w + "x" + h + ", got " + frame.getWidth() + "x" + frame.getHeight());
      frame.drawColor(0xff265ea8);
    } finally { surface.unlockCanvasAndPost(frame); }
  }

  private void themeParent() throws Exception {
    Resources res = getResources();
    int leaf = res.getIdentifier("ProbeLeaf", "style", getPackageName());
    int middle = res.getIdentifier("ProbeMiddle", "style", getPackageName());
    int root = res.getIdentifier("ProbeRoot", "style", getPackageName());
    require(leaf != 0 && middle != 0 && root != 0, "missing packaged styles");
    Resources.Theme theme = res.newTheme();
    theme.applyStyle(leaf, true);
    android.util.TypedValue accent = new android.util.TypedValue();
    require(theme.resolveAttribute(android.R.attr.colorAccent, accent, true)
        && accent.data == 0xff265ea8, "inherited accent");
    // Theme's framework query traverses the AssetManager used by this APK.
    java.lang.reflect.Method parent = Resources.Theme.class.getDeclaredMethod("getParentThemeIdentifier", int.class);
    parent.setAccessible(true);
    for (int[] edge : new int[][]{{leaf, middle}, {middle, root}, {root, 0}}) {
      int actual = (int) parent.invoke(theme, edge[0]);
      require(actual == edge[1], res.getResourceName(edge[0]) + " parent expected " + edge[1] + ", got " + actual);
    }
  }

  private void surfaces() {
    SurfaceTexture a = new SurfaceTexture(false), b = new SurfaceTexture(false);
    Surface first = new Surface(a), second = new Surface(b);
    try {
      MediaPlayer m = new MediaPlayer();
      try {
        m.setSurface(first);
        m.setSurface(second);
        require(first.isValid(), "replaced surface");
        m.setDisplay(null);
        require(second.isValid(), "cleared display");
        m.setSurface(first);
        m.reset();
        require(first.isValid(), "reset surface");
        m.setSurface(second);
      } finally { m.release(); }
      require(first.isValid() && second.isValid(), "released caller surface");
    } finally {
      first.release();
      second.release();
      a.release();
      b.release();
    }
  }

  private String asset(String name) throws IOException {
    File clip = new File(getFilesDir(), name);
    try (InputStream in = getAssets().open(name); OutputStream out = new FileOutputStream(clip)) {
      byte[] bytes = new byte[8192];
      for (int n; (n = in.read(bytes)) > 0;) out.write(bytes, 0, n);
    }
    return clip.getPath();
  }

  private void tracks() throws Exception {
    MediaPlayer m = new MediaPlayer();
    try {
      m.setDataSource(asset("clip.mp4"));
      m.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING);
      try {
        m.setVideoScalingMode(-5);
        throw new AssertionError("invalid scaling mode accepted");
      } catch (IllegalArgumentException expected) {}
      m.prepare();
      require(m.getVideoWidth() == 640 && m.getVideoHeight() == 360, "dimensions");
      MediaPlayer.TrackInfo[] tracks = m.getTrackInfo();
      require(tracks != null && tracks.length == 2, "tracks=" + (tracks == null ? "null" : tracks.length));
      int video = MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_VIDEO, audio = MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO;
      require(tracks[0].getTrackType() == video && tracks[1].getTrackType() == audio, "track types");
      require(m.getSelectedTrack(video) == 0 && m.getSelectedTrack(audio) == 1
          && m.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE) == -1, "selection");
      m.selectTrack(1);
      require(m.getSelectedTrack(audio) == 1, "audio reselection");
      m.reset();
      require(m.getVideoWidth() == 0 && m.getVideoHeight() == 0, "dimensions survived reset");
      m.setDataSource(asset("aac-lc.m4a"));
      m.prepare();
      tracks = m.getTrackInfo();
      require(tracks.length == 1 && tracks[0].getTrackType() == audio && m.getSelectedTrack(audio) == 0
          && m.getSelectedTrack(video) == -1 && m.getVideoWidth() == 0, "stale tracks after reset");
    } finally { m.release(); }
  }

  private void encoder() throws Exception {
    for (int i = 0; i < 2; i++) {
      try (RandomAccessFile file = new RandomAccessFile(new File(getFilesDir(), "record.mp4"), "rw")) {
        file.setLength(0);
        prepareEncoder(file.getFD(), i == 0);
        file.seek(4);
        require(file.readInt() == 0x66747970, "no MP4 ftyp header on caller descriptor");
      }
    }
  }

  private void prepareEncoder(FileDescriptor fd, boolean reset) throws Exception {
    MediaRecorder recorder = new MediaRecorder(this);
    Surface input = null;
    try {
      recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
      recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
      recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
      recorder.setVideoSize(320, 240);
      recorder.setVideoFrameRate(24);
      recorder.setOutputFile(fd);
      recorder.prepare();
      input = recorder.getSurface();
      require(input.isValid(), "missing encoder surface");
      if (reset) {
        recorder.reset();
        try {
          recorder.getSurface();
          throw new AssertionError("reset returned stale input");
        } catch (IllegalStateException expected) {}
      }
    } finally {
      try { recorder.release(); }
      finally { if (input != null) input.release(); }
    }
    require(!input.isValid(), "surface remains valid after caller release");
  }
}
