package dev.apksim.webview;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;
import dev.apksim.NativeBitmaps;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.zip.CRC32;
import javafx.scene.web.AndroidImages.Raster;

/** Android and the Linux WebView use the same host Skia codecs and premultiplied pixels. */
final class WebImages {
  private WebImages() {}

  // The loader transfers ownership of its input. Cache the hash once for lookups,
  // insertions and evictions. Only byte-for-byte matches can share pixels.
  private static final class Encoded {
    final byte[] data;
    final int hash;

    Encoded(byte[] data) {
      this.data = data;
      CRC32 crc = new CRC32();
      crc.update(data);
      hash = (int) crc.getValue();
    }

    @Override public int hashCode() { return hash; }
    @Override public boolean equals(Object other) {
      return other instanceof Encoded image && Arrays.equals(data, image.data);
    }
  }

  // WebKit may decode once to learn the size and again for painting. Keep a
  // bounded working set of complete, identical image bytes within this process.
  private static final LruCache<Encoded, Raster> recent = new LruCache<>(32 << 20) {
    @Override protected int sizeOf(Encoded key, Raster image) {
      return key.data.length + image.pixels().length * Integer.BYTES;
    }
  };

  static void clear() { recent.evictAll(); }

  static Raster decode(byte[] bytes) throws IOException {
    if (bytes.length < 20) return null;
    ByteBuffer header = ByteBuffer.wrap(bytes);
    // The decoder gets a snapshot on every network chunk. Report bounds early,
    // but don't ask Skia for partial pixels or retain unfinished downloads.
    boolean complete;
    if (header.getInt(0) == 0x52494646) { // RIFF
      if (header.getInt(8) != 0x57454250) throw new IOException("Expected WebP");
      long length = Integer.toUnsignedLong(header.order(ByteOrder.LITTLE_ENDIAN).getInt(4)) + 8;
      complete = bytes.length >= length;
    } else {
      complete = header.getInt(bytes.length - 8) == 0x49454e44; // PNG IEND
    }
    Encoded key = complete ? new Encoded(bytes) : null;
    if (complete) {
      Raster hit = recent.get(key);
      if (hit != null) return hit;
    }
    var options = new BitmapFactory.Options();
    options.inJustDecodeBounds = true;
    BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
    int width = options.outWidth, height = options.outHeight;
    if (width <= 0 || height <= 0) return null;
    if ((long) width * height > 16L << 20) throw new IOException("Image exceeds WebView pixel limit");
    if (!complete) return new Raster(width, height, null);

    options.inJustDecodeBounds = false;
    options.inPreferredConfig = Bitmap.Config.ARGB_8888;
    Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
    if (bitmap == null) throw new IOException("Could not decode WebView image");
    try {
      if (bitmap.getConfig() != Bitmap.Config.ARGB_8888 || bitmap.getRowBytes() != width * Integer.BYTES
          || bitmap.getHeight() != height || bitmap.getWidth() != width)
        throw new IOException("Unexpected WebView bitmap layout");
      int[] pixels = new int[width * height];
      bitmap.copyPixelsToBuffer(IntBuffer.wrap(pixels));
      convertChannels(pixels);
      Raster result = new Raster(width, height, pixels);
      if (bytes.length + bitmap.getByteCount() <= recent.maxSize()) recent.put(key, result);
      return result;
    } finally { bitmap.recycle(); }
  }

  // Convert between premultiplied INT_ARGB and Skia's native byte order in either direction.
  static void convertChannels(int[] pixels) {
    if (!NativeBitmaps.bgra()) {
      for (int i = 0; i < pixels.length; i++)
        pixels[i] = Integer.reverseBytes(Integer.rotateLeft(pixels[i], 8));
    }
  }
}
