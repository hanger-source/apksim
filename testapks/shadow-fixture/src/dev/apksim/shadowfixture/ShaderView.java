package dev.apksim.shadowfixture;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.view.View;

/** Three bands: a translucent shader, a sampled child, a scaled bitmap.
 * Tap to change both uniforms and image generation, then stop animating. */
final class ShaderView extends View {
  private final RuntimeShader paintShader = new RuntimeShader(
      "uniform float flip; uniform float2 size; half4 main(float2 p) {"
      + "float r = mix(p.x / size.x, 1.0 - p.x / size.x, flip);"
      + "return half4(r * 0.5, 0.125, (p.y / size.y) * 0.5, 0.5); }");
  private final RuntimeShader inputShader = new RuntimeShader(
      "uniform shader image; uniform float2 scale; half4 main(float2 p) {"
      + "return image.eval(p * scale); }");
  private final Bitmap tile = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
  private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private int step;

  ShaderView(Activity activity) {
    super(activity);
    update();
    setOnClickListener(v -> {
      step = 1;
      update();
      invalidate();
    });
  }

  private void update() {
    tile.eraseColor(step == 0 ? 0xff2060d0 : 0xffd04020);
    Paint stripe = new Paint();
    stripe.setColor(0xff40c060);
    new Canvas(tile).drawRect(16, 0, 32, 32, stripe);
    BitmapShader image = new BitmapShader(tile, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
    image.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
    inputShader.setInputShader("image", image);
  }

  @Override protected void onDraw(Canvas canvas) {
    int w = getWidth(), h = getHeight() / 3;
    canvas.drawColor(0xff102030);
    paintShader.setFloatUniform("flip", Math.min(step, 8) / 8f);
    paintShader.setFloatUniform("size", w, h);
    paint.setShader(paintShader);
    canvas.drawRect(0, 0, w, h, paint);
    canvas.save();
    canvas.translate(0, h);
    inputShader.setFloatUniform("scale", 32f / w, 32f / h);
    paint.setShader(inputShader);
    canvas.drawRect(0, 0, w, h, paint);
    canvas.restore();
    paint.setShader(null);
    canvas.drawBitmap(tile, null, new Rect(0, h * 2, w, h * 3), paint);
    if (step > 0 && step < 9) {
      // Re-record once with identical final uniforms to publish the pipelined frame.
      step++;
      postInvalidateOnAnimation();
    }
  }
}
