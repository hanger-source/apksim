package dev.apksim;

import android.graphics.Bitmap;
import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.HardwareRenderer;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.media.ImageReader;
import android.renderscript.RSDriverException;
import android.renderscript.RSInvalidStateException;
import android.renderscript.RenderScript;
import dev.apksim.camera.ShadowSimImageReader;
import dev.apksim.video.ShadowSimHardwareRenderer;
import java.util.HashMap;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowRenderScript;
import org.robolectric.util.ReflectionHelpers;

/**
 * The bitmap path through RenderScript. Keep Android's Allocation and ScriptIntrinsicBlur checks. Robolectric
 * gives every object the same id, so a script could neither distinguish its input from its output nor keep a
 * copy of the pixels after the caller drew into the bitmap again. Each context owns its ids and storage.
 */
@SuppressWarnings("deprecation")
@Implements(RenderScript.class)
public class ShadowSimRenderScript extends ShadowRenderScript {
  private static final int BLUR = 5;  // RS_SCRIPT_INTRINSIC_ID_BLUR
  @RealObject private RenderScript context;
  private long next = 2;  // 1 belongs to the framework shadow's context, types and elements
  private final HashMap<Long, Bitmap> pixels = new HashMap<>();
  private final HashMap<Long, Blur> scripts = new HashMap<>();
  private final Paint copy = new Paint();

  public ShadowSimRenderScript() {
    copy.setBlendMode(BlendMode.SRC);
  }

  @Implementation protected static void _nInit() {
    // rs_jni caches field ids here. Our bindings access those objects directly.
  }

  @Implementation protected static int rsnSystemGetPointerSize() {
    return android.os.Process.is64Bit() ? Long.BYTES : Integer.BYTES;
  }

  @Override @Implementation
  protected synchronized long rsnAllocationCreateTyped(long context, long type, int mip, int usage, long pointer) {
    long id = next++;
    pixels.put(id, null);  // the first copy or kernel supplies the pixels
    return id;
  }

  @Override @Implementation
  protected synchronized long rsnAllocationCreateFromBitmap(long context, long type, int mip, Bitmap source, int usage) {
    long id = rsnAllocationCreateTyped(context, type, mip, usage, 0);
    rsnAllocationCopyFromBitmap(context, id, source);
    return id;
  }

  @Override @Implementation
  protected long rsnAllocationCreateBitmapBackedAllocation(long context, long type, int mip, Bitmap source, int usage) {
    return rsnAllocationCreateFromBitmap(context, type, mip, source, usage);
  }

  private Bitmap allocation(long id) {
    if (!pixels.containsKey(id)) throw new RSInvalidStateException("Missing bitmap allocation");
    return pixels.get(id);
  }

  private void copy(Bitmap source, Bitmap target, int[] limits) {
    if (source.getWidth() != target.getWidth() || source.getHeight() != target.getHeight()) {
      throw new RSInvalidStateException("Bitmap allocation sizes differ");
    }
    Canvas canvas = new Canvas(target);
    try {
      if (limits != null) {
        canvas.clipRect(limits[0], limits[2], limits[1] == 0 ? target.getWidth() : limits[1],
            limits[3] == 0 ? target.getHeight() : limits[3]);
      }
      canvas.drawBitmap(source, null, new Rect(0, 0, target.getWidth(), target.getHeight()), copy);
    } finally {
      canvas.setBitmap(null);
    }
  }

  @Implementation
  protected synchronized void rsnAllocationCopyFromBitmap(long context, long id, Bitmap source) {
    Bitmap target = allocation(id);
    if (target == null) pixels.put(id, source.copy(source.getConfig(), true));
    else copy(source, target, null);
  }

  @Implementation
  protected synchronized void rsnAllocationCopyToBitmap(long context, long id, Bitmap target) {
    Bitmap source = allocation(id);
    if (source == null) target.eraseColor(0);
    else copy(source, target, null);
  }

  /** Reuse HWUI's raster surface across frames. Only a clipped launch needs an intermediate bitmap. */
  private static final class Blur {
    final RenderNode node = new RenderNode("ScriptIntrinsicBlur");
    final HardwareRenderer renderer = new HardwareRenderer();
    ImageReader reader;
    long input;

    Blur() {
      renderer.setOpaque(false);
      renderer.setContentRoot(node);
    }

    void draw(Bitmap src, Bitmap dst) {
      int w = src.getWidth(), h = src.getHeight();
      if (reader == null || reader.getWidth() != w || reader.getHeight() != h) {
        ImageReader next = ShadowSimImageReader.raster(w, h, 2);
        try {
          renderer.setSurface(next.getSurface());
        } catch (RuntimeException | Error e) {
          next.close();
          throw e;
        }
        if (reader != null) reader.close();
        reader = next;
        node.setPosition(0, 0, w, h);
      }
      try {
        Canvas canvas = node.beginRecording();
        try {
          canvas.drawBitmap(src, null, new Rect(0, 0, w, h), null);
        } finally {
          node.endRecording();
        }
        ShadowSimHardwareRenderer.drawInto(renderer, reader, dst);
      } finally {
        node.discardDisplayList();
      }
    }

    void close() {
      try {
        renderer.destroy();
      } finally {
        if (reader != null) reader.close();
      }
    }
  }

  @Override @Implementation
  protected synchronized long rsnScriptIntrinsicCreate(long context, int intrinsic, long element) {
    if (intrinsic != BLUR) throw new RSDriverException("Unsupported RenderScript intrinsic " + intrinsic);
    long id = next++;
    scripts.put(id, new Blur());
    return id;
  }

  private Blur blur(long id) {
    Blur b = scripts.get(id);
    if (b == null) throw new RSInvalidStateException("Missing blur script");
    return b;
  }

  @Implementation
  protected synchronized void rsnScriptSetVarF(long context, long id, int slot, float radius) {
    if (slot != 0) throw new RSInvalidStateException("Invalid blur radius slot");
    // Match the intrinsic's sigma (0.4 * radius + 0.6) to HWUI's radius / sqrt(3) + 0.5.
    float r = (float) ((0.4 * radius + 0.1) * Math.sqrt(3));
    blur(id).node.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP));
  }

  @Implementation
  protected synchronized void rsnScriptSetVarObj(long context, long id, int slot, long value) {
    if (slot != 1) throw new RSInvalidStateException("Invalid blur input slot");
    blur(id).input = value;
  }

  @Implementation
  protected synchronized void rsnScriptForEach(long context, long id, int slot, long[] inputs, long output,
      byte[] params, int[] limits) {
    Blur b = blur(id);
    Bitmap src = allocation(b.input), dst = allocation(output);
    if (src == null) throw new RSInvalidStateException("Missing blur input pixels");
    int w = src.getWidth(), h = src.getHeight();
    if (dst == null) pixels.put(output, dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888));
    if (dst.getWidth() != w || dst.getHeight() != h) throw new RSInvalidStateException("Blur allocation sizes differ");
    if (limits == null && dst.getConfig() == Bitmap.Config.ARGB_8888) {
      b.draw(src, dst);
    } else {
      Bitmap result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
      try {
        b.draw(src, result);
        copy(result, dst, limits);
      } finally {
        result.recycle();
      }
    }
  }

  @Implementation
  protected synchronized void rsnObjDestroy(long context, long id) {
    Bitmap bitmap = pixels.remove(id);
    if (bitmap != null) bitmap.recycle();
    Blur b = scripts.remove(id);
    if (b != null) b.close();
  }

  @Override @Implementation
  protected synchronized void destroy() {
    // RenderScript.create() shares a process context until releaseAllContexts().
    if (ReflectionHelpers.<Boolean>getField(context, "mIsProcessContext")) return;
    for (Bitmap bitmap : pixels.values()) if (bitmap != null) bitmap.recycle();
    pixels.clear();
    for (Blur b : scripts.values()) b.close();
    scripts.clear();
    super.destroy();
  }
}
