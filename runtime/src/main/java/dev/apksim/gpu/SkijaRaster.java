package dev.apksim.gpu;

import static android.opengl.EGL14.*;
import static android.opengl.GLES30.*;

import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import dev.apksim.DirectBuffers;
import dev.apksim.ThreadQos;
import dev.apksim.gl.Gl;
import io.github.humbleui.skija.*;
import io.github.humbleui.types.Rect;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * Offscreen GLES3 using the same EGL display accounting as app contexts. Only
 * this worker touches its context. No app surface, program or current binding
 * is borrowed. All inputs are copied before the caller may reuse them.
 */
final class SkijaRaster {
  private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(() -> {
      ThreadQos.ui();
      try { r.run(); } finally { close(); }
    }, "apksim-gles-raster");
    t.setDaemon(true);
    return t;
  });
  private static EGLDisplay display;
  private static EGLContext context;
  private static EGLSurface surface;
  private static volatile boolean tried, ready;
  private static volatile String renderer = "unused";
  private static DirectContext gpu;
  private static Surface target;
  private static int next;
  private static final Map<Integer, RuntimeEffect> programs = new HashMap<>();
  private static final Map<Integer, ImageInfo> sizes = new HashMap<>();
  private static final Map<Integer, Image> images = new HashMap<>();

  private SkijaRaster() {}

  static String renderer() { return renderer; }

  private static <T> T run(Supplier<T> op) {
    return CompletableFuture.supplyAsync(op, worker).join();
  }

  private static void close() {
    trimTarget();
    images.values().forEach(Image::close);
    programs.values().forEach(RuntimeEffect::close);
    if (gpu != null) gpu.close();
    if (display == null) return;
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (context != null && context.getNativeHandle() != 0) eglDestroyContext(display, context);
    if (surface != null && surface.getNativeHandle() != 0) eglDestroySurface(display, surface);
    eglTerminate(display);
    display = null;
  }

  static boolean available() {
    if (tried) return ready;
    if (!Gl.on()) return false;
    return run(() -> {
      if (tried) return ready;
      try {
        EGLDisplay d = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (d == null || d.getNativeHandle() == 0 || !eglInitialize(d, null, 0, null, 0)) return false;
        display = d;
        EGLConfig[] configs = new EGLConfig[1];
        int[] config = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, 0x40, EGL_NONE};
        int[] n = new int[1];
        if (!eglChooseConfig(d, config, 0, configs, 0, 1, n, 0) || n[0] == 0) return false;
        context = eglCreateContext(d, configs[0], EGL_NO_CONTEXT, new int[]{EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE}, 0);
        surface = eglCreatePbufferSurface(d, configs[0], new int[]{EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE}, 0);
        if (context == null || surface == null || context.getNativeHandle() == 0 || surface.getNativeHandle() == 0
            || !eglMakeCurrent(d, surface, surface, context)) return false;
        renderer = glGetString(GL_RENDERER);
        System.err.println("[apksim] GLES raster: " + renderer);
        if (renderer == null || renderer.matches("(?i).*(llvmpipe|softpipe|swiftshader|software rasterizer).*")) return false;
        gpu = DirectContext.makeGL();
        return ready = gpu != null;
      } catch (LinkageError | RuntimeException e) {
        System.err.println("[apksim] Skija context: " + e);
        return false;
      } finally {
        tried = true;
        if (!ready) {
          System.err.println("[apksim] GLES raster unavailable: " + renderer + " EGL " + eglGetError());
          close();
        }
      }
    });
  }

  record Program(int id, AgslTranslator.Program layout) {}

  static Program compile(String source) throws AgslTranslator.Unsupported {
    // Skia parses the original Android source and supplies its own tightly packed offsets.
    RuntimeEffect fx;
    try {
      fx = RuntimeEffect.makeForShader(source);
    } catch (RuntimeException e) {
      // Skija reports SkSL diagnostics as RuntimeException, including Android-only builtins.
      throw new AgslTranslator.Unsupported("Skia: " + e.toString().lines().findFirst().orElse("compile error"));
    }
    var fields = new HashMap<String, AgslTranslator.Field>();
    for (var u : fx.getUniforms()) {
      String type = u.getType().name();
      fields.put(u.getName(), new AgslTranslator.Field(u.getName(), type, u.getOffset(),
          u.getSizeInBytes(), type.startsWith("INT")));
    }
    var children = new ArrayList<String>();
    for (var child : fx.getChildren()) {
      if (child.getType() != RuntimeEffectChildType.SHADER || children.size() == 8) {
        fx.close();
        throw new AgslTranslator.Unsupported("input " + child.getType());
      }
      children.add(child.getName());
    }
    var layout = new AgslTranslator.Program(null, fields, fx.getUniformSize(), children);
    return run(() -> {
      programs.put(++next, fx);
      return new Program(next, layout);
    });
  }

  private static ImageInfo info(int w, int h) {
    return new ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.PREMUL);
  }

  private static void trimTarget() {
    if (target != null) target.close();
    target = null;
  }

  static void trim() {
    if (ready) worker.execute(SkijaRaster::trimTarget);
  }

  static int input(int w, int h) {
    return run(() -> {
      sizes.put(++next, info(w, h));
      return next;
    });
  }

  static void upload(int id, ByteBuffer pixels, int stride) {
    run(() -> {
      ImageInfo size = sizes.get(id);
      // makeRasterFromPixmap borrows the address until a later draw. Both
      // Bitmap scratch storage and ImageReader planes expire after upload.
      // Copy once into a GPU surface and keep its immutable texture snapshot.
      try (var pixmap = Pixmap.make(size, pixels.duplicate().clear(), stride);
           var source = Surface.makeRenderTarget(gpu, true, ImageInfo.makeN32Premul(size.getWidth(), size.getHeight()))) {
        source.writePixels(pixmap, 0, 0);
        Image previous = images.put(id, source.makeImageSnapshot());
        if (previous != null) previous.close();
      }
      return null;
    });
  }

  static void release(int id) {
    worker.execute(() -> {
      sizes.remove(id);
      Image image = images.remove(id);
      if (image != null) image.close();
    });
  }

  private static Canvas canvas(int w, int h) {
    if (target == null || target.getWidth() != w || target.getHeight() != h) {
      trimTarget();
      target = Surface.makeRenderTarget(gpu, true, ImageInfo.makeN32Premul(w, h));
    }
    return target.getCanvas().clear(0);
  }

  private static boolean read(ByteBuffer out, int w, int h) {
    try (var dst = Pixmap.make(info(w, h), out, w * 4)) {
      return target.readPixels(dst, 0, 0);
    }
  }

  static CompletableFuture<ByteBuffer> submit(int id, ByteBuffer data, float[] transform,
                                               int w, int h, long[] inputs, int clamp) {
    byte[] copy = new byte[data.capacity()];
    data.duplicate().clear().get(copy);
    Matrix33 matrix = transform.length == 9 ? new Matrix33(transform.clone()) : Matrix33.IDENTITY;
    return CompletableFuture.supplyAsync(() -> {
      RuntimeEffect fx = programs.get(id);
      Shader[] children = new Shader[inputs == null ? 0 : inputs.length];
      try (var bytes = Data.makeFromBytes(copy, 0, fx.getUniformSize()); var paint = new Paint()) {
        for (int i = 0; i < children.length; i++) {
          var tile = (clamp & (1 << i)) != 0 ? FilterTileMode.CLAMP : FilterTileMode.DECAL;
          children[i] = images.get((int) inputs[i]).makeShader(tile, tile, SamplingMode.LINEAR, null);
        }
        try (Shader shader = fx.makeShader(bytes, children, matrix)) {
          canvas(w, h).drawPaint(paint.setShader(shader));
        }
        ByteBuffer out = ByteBuffer.allocateDirect(w * h * 4);
        boolean ok = false;
        try {
          ok = read(out, w, h);
          return ok ? out : null;
        } finally {
          if (!ok) DirectBuffers.free(out);
        }
      } finally {
        for (Shader shader : children) if (shader != null) shader.close();
      }
    }, worker);
  }

  static boolean scale(int input, int l, int t, int r, int b, int w, int h, ByteBuffer out) {
    return run(() -> {
      canvas(w, h).drawImageRect(images.get(input), Rect.makeLTRB(l, t, r, b), Rect.makeWH(w, h),
          SamplingMode.LINEAR, null, false);
      return read(out, w, h);
    });
  }
}
