package javafx.scene.web;

import static com.sun.webkit.graphics.WCGraphicsContext.COMPOSITE_DESTINATION_IN;
import static com.sun.webkit.graphics.WCGraphicsContext.COMPOSITE_SOURCE_OVER;

import com.sun.webkit.dom.DocumentImpl;
import com.sun.webkit.dom.ElementImpl;
import org.w3c.dom.DOMException;
import org.w3c.dom.css.CSSMediaRule;
import org.w3c.dom.css.CSSRuleList;
import org.w3c.dom.css.CSSStyleDeclaration;
import org.w3c.dom.css.CSSStyleRule;
import org.w3c.dom.css.CSSStyleSheet;
import org.w3c.dom.css.CSSValueList;

/**
 * A gradient at its default size covers its positioning box exactly once.
 * When that is also the clip, WebKit can draw it as an image. The JavaFX
 * tiled-pattern command, unlike the image command, loses the layer's blend
 * operation. Never infer an operation from pixels in the renderer.
 */
public final class AndroidMasks {
  private AndroidMasks() {}
  private static final int SECURITY_ERR = 18; // DOM Level 3, absent from the Java DOM Level 2 API.

  // Draw the tile into the empty mask. The surrounding layer applies
  // destination-in to the page when it is restored, exactly once.
  public static int composite(int layer, int op, boolean pattern) {
    return pattern && op == COMPOSITE_DESTINATION_IN && layer == op ? COMPOSITE_SOURCE_OVER : op;
  }

  public static void apply(WebEngine engine) {
    if (!(engine.getDocument() instanceof DocumentImpl doc)) return;
    var sheets = doc.getStyleSheets();
    for (int i = 0, n = sheets.getLength(); i < n; i++) {
      if (!(sheets.item(i) instanceof CSSStyleSheet sheet)) continue;
      try {
        rules(sheet.getCssRules());
      } catch (DOMException e) {
        // A document can include stylesheets that its CSSOM cannot access.
        if (e.code != DOMException.INVALID_ACCESS_ERR && e.code != SECURITY_ERR)
          System.err.println("[apksim] webview: mask rule access failed (" + e.code + ")");
      }
    }
    var inline = doc.querySelectorAll("[style*='mask']");
    for (int i = 0, n = inline.getLength(); i < n; i++) {
      if (inline.item(i) instanceof ElementImpl element) normalize(element.getStyle());
    }
  }

  private static void rules(CSSRuleList rules) {
    if (rules == null) return;
    for (int i = 0, n = rules.getLength(); i < n; i++) {
      var rule = rules.item(i);
      if (rule instanceof CSSStyleRule style) normalize(style.getStyle());
      else if (rule instanceof CSSMediaRule media) rules(media.getCssRules());
    }
  }

  private static void normalize(CSSStyleDeclaration style) {
    if (style == null) return;
    String prefix = "mask-";
    String op = style.getPropertyValue("mask-composite");
    if (op == null || op.isEmpty()) {
      prefix = "-webkit-mask-";
      op = style.getPropertyValue("-webkit-mask-composite");
    }
    if (op == null || op.isEmpty() || op.equals("add") || op.equals("source-over")) return;
    // Work only on a complete declaration, never fill in missing longhands
    // that might come from another rule. CSSOM supplies canonical layer lists.
    String origin = style.getPropertyValue(prefix + "origin");
    if (origin == null || origin.isEmpty() || !origin.equals(style.getPropertyValue(prefix + "clip"))
        || !only(style, prefix + "size", "auto")
        || !only(style, prefix + "position", "0% 0%")
        || !only(style, prefix + "repeat", "repeat")) return;
    if (!(style.getPropertyCSSValue(prefix + "image") instanceof CSSValueList layers)
        || layers.getLength() < 2) return;
    for (int i = 0, n = layers.getLength(); i < n; i++) {
      String image = layers.item(i).getCssText();
      if (!image.startsWith("linear-gradient(") && !image.startsWith("radial-gradient(")
          && !image.startsWith("conic-gradient(")) return;
    }
    String key = prefix + "repeat";
    style.setProperty(key, "no-repeat", style.getPropertyPriority(key));
  }

  private static boolean only(CSSStyleDeclaration style, String key, String expected) {
    String value = style.getPropertyValue(key);
    if (value == null || value.isEmpty()) return false;
    for (String part : value.split(",")) if (!expected.equals(part.strip())) return false;
    return true;
  }
}
