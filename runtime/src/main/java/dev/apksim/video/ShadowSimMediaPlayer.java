package dev.apksim.video;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.MediaDataSource;
import android.media.MediaFormat;
import android.media.MediaPlayer;
import android.media.MediaPlayer.TrackInfo;
import android.net.Uri;
import android.os.Parcel;
import android.view.Surface;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.HttpCookie;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.util.DataSource;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * MediaPlayer over files: a data source nobody registered with addMediaInfo() is a sound or movie of the length its
 * container says (see {@link MediaProbe}) that plays silently and unseen, so prepare, start, onPrepared, getDuration,
 * a movie's getVideoWidth/Height and onCompletion are as on a device, where Robolectric's ShadowMediaPlayer throws
 * "Don't know what to do with dataSource" and ended the app (issue 488). A source registered by someone else stays as
 * registered; one this class registered is probed again at every call (Robolectric's keys are coarse: every
 * MediaDataSource is one key, a path its string, so a file rewritten in place or another MediaDataSource would get the
 * first one's duration). A local file that cannot be opened throws FileNotFoundException, as a device does. A source
 * whose length nothing here can read (a file of another kind) gets a placeholder length in a running instance; in
 * a test run it stays Robolectric's error, since a test that forgot addMediaInfo() should hear of it.
 */
@Implements(MediaPlayer.class)
public class ShadowSimMediaPlayer extends ShadowMediaPlayer {
  /** The MediaInfo this class put there, which it may therefore replace. */
  private static final Map<DataSource, MediaInfo> OURS = new ConcurrentHashMap<>();

  private static final boolean TEST_RUN = System.getProperty("apksim.instrument") != null;

  @RealObject private MediaPlayer real;
  private Streams streams = Streams.EMPTY;
  private final Map<Integer, Integer> selected = new HashMap<>();
  private Surface output;
  private int scalingMode = MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT;
  private volatile Input remote;
  private Thread download;
  private MediaInfo preparedInfo;

  /** A source's duration, -1 when it cannot be read. */
  private interface Probe {
    int durationMs() throws IOException;
  }

  private interface Input {
    MediaInput open() throws IOException;
  }

  private static void known(DataSource ds, Probe probe) throws IOException {
    MediaInfo there = getMediaInfo(ds);
    if (there != null && there != OURS.get(ds)) return;
    Map<DataSource, Exception> failing = ReflectionHelpers.getStaticField(ShadowMediaPlayer.class, "exceptions");
    if (failing.containsKey(ds)) return;  // addException(): the source's own failure, whatever is there
    int ms = probe.durationMs();
    if (TEST_RUN && ms < 0) return;
    MediaInfo info = new MediaInfo(ms < 0 ? MediaProbe.UNKNOWN_MS : ms, 0);
    OURS.put(ds, info);
    addMediaInfo(ds, info);
  }

  // Keep only playback metadata. The extractor's sample tables can be large
  // and the file itself belongs to the caller, not to a TrackInfo.
  private record Track(int type, String mime, String language) {
    TrackInfo info() {
      MediaFormat format = new MediaFormat();
      format.setString(MediaFormat.KEY_MIME, mime);
      format.setString(MediaFormat.KEY_LANGUAGE, language);
      return ReflectionHelpers.callConstructor(TrackInfo.class,
          ClassParameter.from(int.class, type), ClassParameter.from(MediaFormat.class, format));
    }
  }

  private record Streams(int width, int height, List<Track> tracks) {
    static final Streams EMPTY = new Streams(0, 0, List.of());
  }

  private void inspect(Input input) {
    streams = Streams.EMPTY;
    try (MediaInput in = input.open()) {
      streams = streamsOf(in);
    } catch (IOException | RuntimeException e) {
      // No metadata if this source cannot be opened for inspection.
    }
  }

  private static Streams streamsOf(MediaInput in) {
    if (in == null) return Streams.EMPTY;
    try {
      Mp4 file = ShadowSimMediaExtractor.container(in);
      if (file == null) return Streams.EMPTY;
      List<Track> tracks = file.tracks.stream().filter(t -> t.video() || t.audio())
          .map(t -> new Track(t.video() ? TrackInfo.MEDIA_TRACK_TYPE_VIDEO : TrackInfo.MEDIA_TRACK_TYPE_AUDIO,
              t.mime, t.language)).toList();
      Mp4.Track t = file.first(true);
      if (t == null) return new Streams(0, 0, tracks);
      boolean rotated = t.rotation == 90 || t.rotation == 270;
      return rotated ? new Streams(t.height, t.width, tracks) : new Streams(t.width, t.height, tracks);
    } catch (IOException | RuntimeException e) {
      return Streams.EMPTY;
    }
  }

  private void publishTracks() {
    selected.clear();
    for (int i = 0; i < streams.tracks.size(); i++) selected.putIfAbsent(streams.tracks.get(i).type, i);
    // Android's prepare builds the public index, including any external
    // subtitle tracks. Robolectric's preparation skips that framework step.
    if (!streams.tracks.isEmpty()) ReflectionHelpers.callInstanceMethod(real, "populateInbandTracks");
  }

  @Implementation
  protected void _setVideoSurface(Surface surface) {
    if (getState() == State.END) throw new IllegalStateException("MediaPlayer released");
    // setDisplay and setSurface both reach here. Retain only the current
    // target. Replacing it never releases the application's Surface.
    output = surface;
  }

  /** Keep the framework's validation and public track indexing in MediaPlayer. */
  @Implementation
  protected int native_invoke(Parcel request, Parcel reply) {
    if (getState() == State.END) throw new IllegalStateException("MediaPlayer released");
    int position = request.dataPosition();
    try {
      request.setDataPosition(0);
      request.enforceInterface("android.media.IMediaPlayer");
      int command = request.readInt();
      switch (command) {
        case 1 -> reply.writeTypedArray(streams.tracks.stream().map(Track::info).toArray(TrackInfo[]::new), 0);
        case 4, 5 -> {
          int index = request.readInt();
          if (index < 0 || index >= streams.tracks.size()) return -22;
          int type = streams.tracks.get(index).type;
          if (command == 4) selected.put(type, index);
          else selected.remove(type, index);
        }
        case 6 -> scalingMode = request.readInt();
        case 7 -> reply.writeInt(selected.getOrDefault(request.readInt(), -1));
        default -> { return -38; }  // INVALID_OPERATION, not a successful empty reply
      }
      return 0;
    } finally {
      request.setDataPosition(position);
    }
  }

  @Implementation
  @Override
  protected int getVideoWidth() {
    int set = super.getVideoWidth();
    return set != 0 || !ready() ? set : streams.width;
  }

  @Implementation
  @Override
  protected int getVideoHeight() {
    int set = super.getVideoHeight();
    return set != 0 || !ready() ? set : streams.height;
  }

  private boolean ready() {
    return switch (getState()) {
      case PREPARED, STARTED, PAUSED, STOPPED, PLAYBACK_COMPLETED -> true;
      default -> false;
    };
  }

  /**
   * The duration of the app's descriptor, read in place. Positional reads leave its offset alone, and nothing here
   * closes it: a channel read on an interrupted thread would close the stream and with it the app's descriptor
   * (ClosedByInterruptException), so the flag is cleared for the read and put back after.
   */
  private static int fdDuration(FileDescriptor fd, long offset, long length) {
    boolean interrupted = Thread.interrupted();
    try {
      FileChannel ch = new FileInputStream(fd).getChannel();
      long size = Math.max(0, Math.min(ch.size() - offset, length < 0 ? Long.MAX_VALUE : length));
      return MediaProbe.readMs(new MediaProbe.Source() {
        @Override public long length() { return size; }
        @Override public int read(long pos, byte[] b, int off, int len) throws IOException {
          if (pos >= size) return -1;
          return ch.read(ByteBuffer.wrap(b, off, (int) Math.min(len, size - pos)), offset + pos);
        }
      });
    } catch (Exception e) {
      return -1;
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  /** A local file's duration; FileNotFoundException when it cannot be read, as a device's setDataSource throws. */
  private static int pathDuration(String path) throws IOException {
    try (RandomAccessFile f = new RandomAccessFile(path, "r")) {
      return MediaProbe.readMs(new MediaProbe.Source() {
        @Override public long length() throws IOException { return f.length(); }
        @Override public int read(long pos, byte[] b, int off, int len) throws IOException {
          f.seek(pos);
          return f.read(b, off, len);
        }
      });
    }
  }

  private static boolean local(String path) {
    return path.startsWith("/") || path.startsWith("file:");
  }

  private static String filePath(String path) {
    return path.startsWith("file:") ? Uri.parse(path).getPath() : path;
  }

  private static int uriDuration(Context context, Uri uri) throws IOException {
    String scheme = uri.getScheme();
    if (scheme == null || ContentResolver.SCHEME_FILE.equals(scheme)) return pathDuration(uri.getPath());
    if (!ContentResolver.SCHEME_CONTENT.equals(scheme) && !ContentResolver.SCHEME_ANDROID_RESOURCE.equals(scheme)) {
      return -1;  // http(s), rtsp...: nothing to read here
    }
    try (AssetFileDescriptor afd = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
      if (afd == null) return -1;
      return fdDuration(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
    } catch (FileNotFoundException | SecurityException e) {
      // A device's MediaPlayer falls back to the Uri as a string here and fails at prepare; a placeholder length
      // keeps the app going.
      return -1;
    }
  }

  /** Registration only. In particular a UI thread calling prepareAsync must never wait for the server. */
  private void remote(DataSource ds, String path, Map<String, String> headers, List<HttpCookie> cookies) throws IOException {
    streams = Streams.EMPTY;
    known(ds, () -> {
      Map<String, String> copy = headers == null ? null : Map.copyOf(headers);
      List<HttpCookie> jar = cookies == null ? null : List.copyOf(cookies);
      remote = () -> MediaHttp.open(path, copy, jar);
      return MediaProbe.UNKNOWN_MS;
    });
  }

  private record Movie(int duration, Streams streams) {}
  private static Movie fetch(Input source) throws IOException {
    try (MediaInput in = source.open()) {
      return new Movie(MediaProbe.durationMs(in), streamsOf(in));
    }
  }

  private void loaded(Movie movie) {
    streams = movie.streams;
    preparedInfo = new MediaInfo(movie.duration, 0);
    remote = null;
    download = null;
  }

  @Override
  public MediaInfo getMediaInfo() {
    return preparedInfo == null ? super.getMediaInfo() : preparedInfo;
  }

  @Implementation
  @Override
  protected void prepare() {
    if (remote != null) {
      try {
        loaded(fetch(remote));
      } catch (IOException e) {
        setState(State.ERROR);
        ShadowSimMediaPlayer.<RuntimeException>raise(e);
      }
    }
    super.prepare();
    publishTracks();
  }

  @Override
  public void invokePreparedListener() {
    publishTracks();
    super.invokePreparedListener();
  }

  // ShadowMediaPlayer omits the checked exception from MediaPlayer.prepare().
  @SuppressWarnings("unchecked")
  private static <T extends Throwable> void raise(Throwable e) throws T { throw (T) e; }

  @Implementation
  @Override
  protected void prepareAsync() {
    Input source = remote;
    if (source == null) {
      super.prepareAsync();
      return;
    }
    // A negative delay asks Robolectric to enter PREPARING without scheduling its own callback.
    preparedInfo = new MediaInfo(MediaProbe.UNKNOWN_MS, -1);
    super.prepareAsync();
    android.os.Handler handler = getHandler();
    download = Thread.ofPlatform().daemon().name("apksim-media-download").unstarted(() -> {
      Movie movie;
      try {
        movie = fetch(source);
      } catch (IOException | RuntimeException error) {
        handler.post(() -> {
          if (source != remote || getState() != State.PREPARING) return;
          cancelDownload();
          invokeErrorListener(MediaPlayer.MEDIA_ERROR_UNKNOWN, MediaPlayer.MEDIA_ERROR_IO);
        });
        return;
      }
      handler.post(() -> {
        if (source != remote || getState() != State.PREPARING) return;
        loaded(movie);
        invokePreparedListener();
      });
    });
    download.start();
  }

  private void cancelDownload() {
    remote = null;
    preparedInfo = null;
    if (download != null) download.interrupt();
    download = null;
  }

  private void clearPlayback() {
    cancelDownload();
    selected.clear();
    streams = Streams.EMPTY;
    output = null;
    scalingMode = MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT;
  }

  @Implementation @Override protected void _reset() { clearPlayback(); super._reset(); }
  @Implementation @Override protected void _release() { clearPlayback(); super._release(); }

  @Implementation
  @Override
  protected void setDataSource(String path) throws IOException {
    if (MediaHttp.accepts(path)) {
      remote(DataSource.toDataSource(path), path, null, null);
      super.setDataSource(path);
      return;
    }
    known(DataSource.toDataSource(path), () -> local(path) ? pathDuration(filePath(path)) : -1);
    super.setDataSource(path);
    inspect(() -> MediaInput.local(path) ? MediaInput.path(path) : null);
  }

  @Implementation
  @Override
  protected void setDataSource(String path, Map<String, String> headers) throws IOException {
    if (MediaHttp.accepts(path)) {
      remote(DataSource.toDataSource(path, headers), path, headers, null);
      super.setDataSource(path, headers);
      return;
    }
    known(DataSource.toDataSource(path, headers), () -> local(path) ? pathDuration(filePath(path)) : -1);
    super.setDataSource(path, headers);
    inspect(() -> MediaInput.local(path) ? MediaInput.path(path) : null);
  }

  // Robolectric's (Context, Uri) and (Context, Uri, Map) overloads call this one.
  @Implementation
  @Override
  protected void setDataSource(Context context, Uri uri, Map<String, String> headers, List<HttpCookie> cookies) throws IOException {
    if (MediaHttp.accepts(uri.toString())) {
      remote(DataSource.toDataSource(context, uri, headers, cookies), uri.toString(), headers, cookies);
      super.setDataSource(context, uri, headers, cookies);
      return;
    }
    known(DataSource.toDataSource(context, uri, headers, cookies), () -> uriDuration(context, uri));
    super.setDataSource(context, uri, headers, cookies);
    inspect(() -> MediaInput.uri(context, uri));
  }

  @Implementation
  @Override
  protected void setDataSource(FileDescriptor fd, long offset, long length) throws IOException {
    known(DataSource.toDataSource(fd, offset, length), () -> fdDuration(fd, offset, length));
    super.setDataSource(fd, offset, length);
    inspect(() -> MediaInput.descriptor(fd, offset, length));
  }

  @Implementation
  @Override
  protected void setDataSource(AssetFileDescriptor afd) throws IOException {
    known(DataSource.toDataSource(afd), () -> fdDuration(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength()));
    super.setDataSource(afd);
    inspect(() -> MediaInput.descriptor(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength()));
  }

  // The app's own reader is not called: it may block on a network or decrypt as it goes. A placeholder length.
  @Implementation
  @Override
  protected void setDataSource(MediaDataSource source) throws IOException {
    known(DataSource.toDataSource(source), () -> -1);
    super.setDataSource(source);
  }
}
