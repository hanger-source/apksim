package javafx.scene.web;

import com.sun.javafx.iio.ImageFormatDescription;
import com.sun.javafx.iio.ImageFrame;
import com.sun.javafx.iio.ImageLoadListener;
import com.sun.javafx.iio.ImageLoader;
import com.sun.javafx.iio.ImageLoaderFactory;
import com.sun.javafx.iio.ImageMetadata;
import com.sun.javafx.iio.ImageStorage;
import com.sun.webkit.dom.HTMLImageElementImpl;
import java.io.IOException;
import java.io.InputStream;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;

/** Expose the host Android bitmap decoder to WebKit via JavaFX's image-loader SPI.
 * Keep android.graphics types on the application side of the module boundary. */
public final class AndroidImages {
  private AndroidImages() {}

  /** Inspect the current document on the FX thread without running page scripts
   * or logging page content. Bound the native calls for large image galleries. */
  public static String status(WebEngine engine) {
    var document = engine.getDocument();
    if (document == null) return "no document";
    var images = document.getElementsByTagName("img");
    int total = images.getLength(), pending = 0, ready = 0, unassigned = 0, zeroWidth = 0;
    int sampled = Math.min(total, 128);
    for (int i = 0; i < sampled; i++) {
      if (!(images.item(i) instanceof HTMLImageElementImpl image)) continue;
      if (!image.getComplete()) pending++;
      else if (image.getNaturalWidth() > 0) ready++;
      // WebKit also reports complete for an empty <img> awaiting a script.
      // A <picture> can supply the source through a sibling <source>.
      else if (!image.hasAttribute("src") && !image.hasAttribute("srcset")
          && !"picture".equalsIgnoreCase(image.getParentNode().getNodeName())) unassigned++;
      else zeroWidth++;
    }
    return "images=" + total + " sampled=" + sampled + " ready=" + ready + " pending=" + pending
        + " unassigned=" + unassigned + " zeroWidth=" + zeroWidth;
  }

  public record Raster(int width, int height, int[] pixels) {}

  public interface Decoder {
    Raster decode(byte[] bytes) throws IOException;
  }

  private static final class WebP implements ImageFormatDescription {
    public String getFormatName() { return "WebP"; }
    public List<String> getExtensions() { return List.of("webp"); }
    public List<String> getMIMESubtypes() { return List.of("webp"); }
    public List<Signature> getSignatures() { return List.of(new Signature(new byte[] {'R', 'I', 'F', 'F'})); }
  }

  private record Factory(ImageFormatDescription format, Decoder decoder) implements ImageLoaderFactory {
    public ImageFormatDescription getFormatDescription() { return format; }
    public ImageLoader createImageLoader(InputStream input) { return new Loader(this, input); }
  }

  private static boolean installed;

  /** Called on the FX thread before the first WebView. Other formats keep their original loaders. */
  public static void install(Decoder decoder) {
    if (installed) return;
    ImageStorage storage = ImageStorage.getInstance();
    for (var format : storage.getSupportedDescriptions()) {
      if ("PNG".equalsIgnoreCase(format.getFormatName())) storage.addImageLoaderFactory(new Factory(format, decoder));
    }
    storage.addImageLoaderFactory(new Factory(new WebP(), decoder));
    installed = true;
  }

  private static final class Loader implements ImageLoader {
    private final Factory factory;
    private final InputStream input;
    private final List<ImageLoadListener> listeners = new ArrayList<>();

    Loader(Factory factory, InputStream input) { this.factory = factory; this.input = input; }
    public ImageFormatDescription getFormatDescription() { return factory.format; }
    public void addListener(ImageLoadListener listener) { listeners.add(listener); }
    public void removeListener(ImageLoadListener listener) { listeners.remove(listener); }
    public void dispose() { listeners.clear(); }

    public ImageFrame load(int index, double requestedWidth, double requestedHeight, boolean preserveRatio,
                           boolean smooth, float screenScale, float imageScale) throws IOException {
      if (index != 0) return null;
      byte[] data = input.readNBytes((16 << 20) + 1);
      if (data.length > 16 << 20) throw new IOException("Image exceeds WebView byte limit");
      Raster raster = factory.decoder.decode(data);
      if (raster == null) return null;
      ImageMetadata meta = new ImageMetadata(null, true, null, null, null, null, null,
          raster.width, raster.height, null, null, null);
      for (var listener : listeners) listener.imageLoadMetaData(this, meta);
      if (raster.pixels == null) return null;
      return new ImageFrame(ImageStorage.ImageType.INT_ARGB_PRE, IntBuffer.wrap(raster.pixels),
          raster.width, raster.height, raster.width, imageScale, meta);
    }
  }
}
