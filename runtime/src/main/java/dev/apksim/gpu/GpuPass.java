package dev.apksim.gpu;

import dev.apksim.DirectBuffers;
import dev.apksim.HostOs;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;

/** One outstanding frame. Closing it also handles a frame superseded before collection. */
final class GpuPass implements AutoCloseable {
  static final boolean GLES = !HostOs.MAC;
  private final long handle;
  private final CompletableFuture<ByteBuffer> pixels;
  private boolean collected;

  private GpuPass(long handle, CompletableFuture<ByteBuffer> pixels) {
    this.handle = handle;
    this.pixels = pixels;
  }

  static GpuPass submit(long pipeline, ByteBuffer uniforms, int size, float[] matrix, int w, int h,
                        long[] inputs, int clamp) {
    if (GLES) return new GpuPass(0, SkijaRaster.submit((int) pipeline, uniforms, matrix, w, h, inputs, clamp));
    long handle = inputs == null ? GpuNative.submit(pipeline, uniforms, size, matrix, w, h)
        : GpuNative.submitInputs(pipeline, uniforms, size, matrix, w, h, inputs, clamp);
    return handle == 0 ? null : new GpuPass(handle, null);
  }

  ByteBuffer read() {
    collected = true;
    return GLES ? pixels.join() : GpuNative.collectView(handle);
  }

  public void close() {
    if (GLES) pixels.thenAccept(DirectBuffers::free);
    else if (collected) GpuNative.releaseHandle(handle);
    else GpuNative.collect(handle, null);
  }

  static long newInput(int w, int h) {
    if (GLES) return SkijaRaster.available() ? SkijaRaster.input(w, h) : 0;
    GpuNative.ensureLoaded();
    return GpuNative.newInput(w, h);
  }

  static void upload(long texture, ByteBuffer data, int stride) {
    if (GLES) SkijaRaster.upload((int) texture, data, stride);
    else GpuNative.upload(texture, data, stride);
  }

  static void releaseInput(long texture) {
    if (GLES) SkijaRaster.release((int) texture);
    else GpuNative.releaseInput(texture);
  }
}
