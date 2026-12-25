package dev.apksim.video;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/** Synchronous NDK decoder. Each outstanding index owns its buffer until queued or released. */
final class NdkDecoder {
  private final MediaCodec codec;
  private final Map<Integer, ByteBuffer> inputs = new HashMap<>();
  private final Map<Integer, ByteBuffer> outputs = new HashMap<>();
  private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

  NdkDecoder(String mime) throws IOException {
    codec = MediaCodec.createDecoderByType(mime);
  }

  void configure(MediaFormat format, Surface surface) {
    codec.configure(format, surface, null, 0);
  }

  void start() { codec.start(); }
  void stop() { codec.stop(); clearBuffers(); }
  void flush() { codec.flush(); clearBuffers(); }
  void release() { codec.release(); clearBuffers(); }

  private void clearBuffers() {
    inputs.clear();
    outputs.clear();
  }

  int dequeueInput(long timeoutUs) { return codec.dequeueInputBuffer(timeoutUs); }

  ByteBuffer input(int index) {
    return inputs.computeIfAbsent(index, i -> {
      ByteBuffer b = codec.getInputBuffer(i);
      return b == null || b.isDirect() ? b : ByteBuffer.allocateDirect(b.capacity());
    });
  }

  void queue(int index, int offset, int size, long time, int flags) {
    ByteBuffer buffer = inputs.get(index);
    if (buffer != null) {
      ByteBuffer target = codec.getInputBuffer(index);
      if (!target.isDirect()) target.clear().position(offset).put(buffer.duplicate().position(offset).limit(offset + size));
    }
    codec.queueInputBuffer(index, offset, size, time, flags);
    inputs.remove(index);
  }

  int dequeueOutput(ByteBuffer result, long timeoutUs) {
    int index = codec.dequeueOutputBuffer(info, timeoutUs);
    if (index >= 0) {
      result.order(ByteOrder.nativeOrder()).putInt(info.offset).putInt(info.size)
          .putLong(info.presentationTimeUs).putInt(info.flags);
    }
    return index;
  }

  ByteBuffer output(int index) {
    return outputs.computeIfAbsent(index, i -> direct(codec.getOutputBuffer(i)));
  }

  void releaseOutput(int index, boolean render) {
    codec.releaseOutputBuffer(index, render);
    outputs.remove(index);
  }

  MediaFormat format() { return codec.getOutputFormat(); }

  private static ByteBuffer direct(ByteBuffer b) {
    if (b == null || b.isDirect()) return b;
    return ByteBuffer.allocateDirect(b.capacity()).put(b.duplicate().clear()).flip();
  }

  static void setBuffer(MediaFormat format, String key, ByteBuffer data) {
    format.setByteBuffer(key, ByteBuffer.allocateDirect(data.remaining()).put(data).flip());
  }

  static ByteBuffer buffer(MediaFormat format, String key) {
    ByteBuffer b = format.getByteBuffer(key);
    return b == null ? null : direct(b.slice());
  }
}
