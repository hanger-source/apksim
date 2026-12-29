package com.sun.prism.sw;

import com.sun.javafx.geom.Rectangle;
import com.sun.prism.MaskTextureGraphics;
import com.sun.prism.RTTexture;

/**
 * Prism's software pipeline has no masked blit. WebKit initializes a path
 * clip with a copy of its parent, so compositing it back with SRC_OVER
 * would paint the parent again, even when the clip drew nothing.
 */
interface SoftwareMaskGraphics extends MaskTextureGraphics {
  @Override default void drawPixelsMasked(RTTexture src, RTTexture mask,
      int x, int y, int width, int height, int sx, int sy, int mx, int my) {
    blend((SWRTTexture) src, (SWRTTexture) mask, x, y, width, height, sx, sy, mx, my, false);
  }

  @Override default void maskInterpolatePixels(RTTexture src, RTTexture mask,
      int x, int y, int width, int height, int sx, int sy, int mx, int my) {
    blend((SWRTTexture) src, (SWRTTexture) mask, x, y, width, height, sx, sy, mx, my, true);
  }

  private void blend(SWRTTexture src, SWRTTexture mask,
      int x, int y, int width, int height, int sx, int sy, int mx, int my, boolean replace) {
    SWRTTexture dst = (SWRTTexture) getRenderTarget();
    Rectangle clip = getClipRectNoClone();
    int left = Math.max(0, Math.max(-x, Math.max(-sx, -mx)));
    int top = Math.max(0, Math.max(-y, Math.max(-sy, -my)));
    int right = Math.min(width, Math.min(dst.getContentWidth() - x,
        Math.min(src.getContentWidth() - sx, mask.getContentWidth() - mx)));
    int bottom = Math.min(height, Math.min(dst.getContentHeight() - y,
        Math.min(src.getContentHeight() - sy, mask.getContentHeight() - my)));
    if (clip != null) {
      left = Math.max(left, clip.x - x);
      top = Math.max(top, clip.y - y);
      right = Math.min(right, clip.x + clip.width - x);
      bottom = Math.min(bottom, clip.y + clip.height - y);
    }
    float opacity = getExtraAlpha();
    if (left >= right || top >= bottom || opacity <= 0) return;
    // SW textures share premultiplied ARGB storage with Pisces. The pool can
    // reuse larger allocations, so each texture has its own physical stride.
    int[] background = dst.getDataNoClone(), layer = src.getDataNoClone(), coverage = mask.getDataNoClone();
    for (int row = top; row < bottom; row++) {
      int d = (y + row) * dst.getPhysicalWidth() + x;
      int s = (sy + row) * src.getPhysicalWidth() + sx;
      int m = (my + row) * mask.getPhysicalWidth() + mx;
      for (int col = left; col < right; col++) {
        int a = coverage[m + col] >>> 24;
        if (opacity != 1) a = Math.round(a * opacity);
        if (a == 0) continue;
        int pixel = layer[s + col];
        int keep = 255 - (replace ? a : ((pixel >>> 24) * a + 127) / 255);
        if (keep == 0) background[d + col] = pixel;
        else {
          int old = background[d + col];
          background[d + col] = (mix(pixel >>> 24, old >>> 24, a, keep) << 24)
              | (mix(pixel >>> 16, old >>> 16, a, keep) << 16)
              | (mix(pixel >>> 8, old >>> 8, a, keep) << 8)
              | mix(pixel, old, a, keep);
        }
      }
    }
  }

  private static int mix(int src, int dst, int coverage, int keep) {
    return ((src & 255) * coverage + (dst & 255) * keep + 127) / 255;
  }
}
