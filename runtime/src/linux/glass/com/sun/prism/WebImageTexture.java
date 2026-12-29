package com.sun.prism;

import com.sun.prism.sw.SWPipeline;

/** Texture upload and drawing for WebKit's cached images. */
public final class WebImageTexture {
  private WebImageTexture() {}

  private static boolean guardEdge(Texture.WrapMode wrap) {
    return wrap == Texture.WrapMode.CLAMP_TO_EDGE && GraphicsPipeline.getPipeline() instanceof SWPipeline;
  }

  public static Texture createTexture(ResourceFactory factory, Image image, Texture.Usage usage, Texture.WrapMode wrap) {
    if (!guardEdge(wrap)) return factory.createTexture(image, usage, wrap);
    // Pisces interpolates the leading half texel with a negative source
    // coordinate during magnification. Give it a real copy of the first row
    // and column. The guard lives in the texture, never in a per-frame copy.
    int w = image.getWidth(), h = image.getHeight();
    Texture texture = factory.createTexture(image.getPixelFormat(), usage, wrap, w + 1, h + 1);
    if (texture == null) return null;
    try {
      texture.update(image, 1, 1, w, h, true);
      texture.update(image, 0, 1, 1, h, true);
      texture.update(image, 1, 0, w, 1, true);
      texture.update(image, 0, 0, 1, 1, true);
      texture.contentsUseful();
      return texture;
    } catch (RuntimeException | Error e) {
      texture.dispose();
      throw e;
    }
  }

  public static void drawTexture(Graphics graphics, Texture texture,
                                 float x, float y, float x2, float y2,
                                 float u, float v, float u2, float v2) {
    int origin = guardEdge(texture.getWrapMode()) ? 1 : 0;
    graphics.drawTexture(texture, x, y, x2, y2, u + origin, v + origin, u2 + origin, v2 + origin);
  }
}
