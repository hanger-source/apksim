package dev.apksim.video;

import android.graphics.Canvas;
import android.graphics.Movie;
import android.graphics.Paint;
import android.graphics.RecordingCanvas;
import java.awt.AlphaComposite;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.w3c.dom.Node;

/** Android's legacy, seekable GIF player. ImageIO decodes individual frames, Movie composites by time. */
@SuppressWarnings("deprecation")
@Implements(Movie.class)
public class ShadowSimMovie {
  private record Frame(int end, int x, int y, int width, int height, String disposal) {}

  private ImageReader reader;
  private BufferedImage image;
  private Frame[] frames;
  private int index = -1;
  private int[] previous;
  private boolean opaque = true;

  @Implementation
  protected static Movie decodeStream(InputStream source) {
    if (source == null) return null;
    // The caller may close the asset as soon as decodeStream returns. Never retain its descriptor.
    try {
      byte[] bytes = source.readAllBytes();
      return decodeByteArray(bytes, 0, bytes.length);
    } catch (IOException e) {
      return null;
    }
  }

  @Implementation
  protected static Movie decodeByteArray(byte[] bytes, int offset, int length) {
    Objects.checkFromIndexSize(offset, length, bytes.length);
    if (length < 13 || bytes[offset] != 'G' || bytes[offset + 1] != 'I' || bytes[offset + 2] != 'F') return null;
    ImageReader reader = ImageIO.getImageReadersByFormatName("gif").next();
    var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes, offset, length));
    reader.setInput(stream);
    boolean ready = false;
    try {
      int count = reader.getNumImages(true);
      if (count < 1) return null;
      Node screen = field(reader.getStreamMetadata(), "LogicalScreenDescriptor");
      int width = number(screen, "logicalScreenWidth"), height = number(screen, "logicalScreenHeight");
      if (width < 1 || height < 1 || 4L * width * height > RecordingCanvas.MAX_BITMAP_SIZE) return null;
      Movie movie = Shadow.newInstanceOf(Movie.class);
      ShadowSimMovie m = Shadow.extract(movie);
      m.reader = reader;
      m.frames = new Frame[count];
      int time = 0;
      for (int i = 0; i < count; i++) {
        IIOMetadata meta = reader.getImageMetadata(i);
        Node area = field(meta, "ImageDescriptor"), control = field(meta, "GraphicControlExtension");
        int x = number(area, "imageLeftPosition"), y = number(area, "imageTopPosition");
        int w = number(area, "imageWidth"), h = number(area, "imageHeight");
        if (w < 1 || h < 1 || x + w > width || y + h > height) return null;
        if (control != null) time = Math.addExact(time, number(control, "delayTime") * 10);
        m.frames[i] = new Frame(time, x, y, w, h,
            control == null ? "none" : attribute(control, "disposalMethod"));
        if (i == 0 && (w < width || h < height)) m.opaque = false;
        if (control != null && Boolean.parseBoolean(attribute(control, "transparentColorFlag"))) m.opaque = false;
      }
      m.image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
      m.advance();
      ready = true;
      return movie;
    } catch (IOException | IllegalArgumentException | IndexOutOfBoundsException | ArithmeticException e) {
      return null;
    } finally {
      if (!ready) {
        reader.dispose();
        try {
          stream.close();
        } catch (IOException ignored) {
          // Memory-only stream, no caller's file to close.
        }
      }
    }
  }

  private static Node field(IIOMetadata meta, String name) {
    Node root = meta.getAsTree(meta.getNativeMetadataFormatName());
    for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) if (name.equals(n.getNodeName())) return n;
    return null;
  }

  private static String attribute(Node n, String key) {
    return n.getAttributes().getNamedItem(key).getNodeValue();
  }

  private static int number(Node n, String key) {
    return Integer.parseInt(attribute(n, key));
  }

  @Implementation protected int width() { return image.getWidth(); }
  @Implementation protected int height() { return image.getHeight(); }
  @Implementation protected int duration() { return frames[frames.length - 1].end; }
  @Implementation protected boolean isOpaque() { return opaque; }

  @Implementation
  protected synchronized boolean setTime(int ms) {
    int next = 0;
    while (next + 1 < frames.length && ms >= frames[next].end) next++;
    if (next == index) return false;
    if (next < index) index = -1;
    try {
      while (index < next) advance();
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  private void advance() throws IOException {
    BufferedImage frame = reader.read(index + 1);
    var g = image.createGraphics();
    try {
      g.setComposite(AlphaComposite.Clear);
      if (index < 0) {
        g.fillRect(0, 0, width(), height());
      } else {
        Frame old = frames[index];
        if ("restoreToBackgroundColor".equals(old.disposal)) g.fillRect(old.x, old.y, old.width, old.height);
        if ("restoreToPrevious".equals(old.disposal)) {
          image.setRGB(old.x, old.y, old.width, old.height, previous, 0, old.width);
        }
      }
      Frame f = frames[++index];
      previous = "restoreToPrevious".equals(f.disposal)
          ? image.getRGB(f.x, f.y, f.width, f.height, null, 0, f.width) : null;
      g.setComposite(AlphaComposite.SrcOver);
      g.drawImage(frame, f.x, f.y, null);
    } finally {
      g.dispose();
    }
  }

  @Implementation
  protected synchronized void draw(Canvas canvas, float x, float y, Paint paint) {
    int[] colors = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
    canvas.drawBitmap(colors, 0, width(), x, y, width(), height(), true, paint);
  }

  @Implementation
  protected void draw(Canvas canvas, float x, float y) {
    draw(canvas, x, y, null);
  }

  @Implementation protected static void nativeDestructor(long unused) {
    // No native movie: the reader and pixels are owned by the Java object.
  }
}
