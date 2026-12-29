package javafx.scene.web;

import static com.sun.webkit.graphics.WCGraphicsContext.COMPOSITE_DESTINATION_IN;
import static com.sun.webkit.graphics.WCGraphicsContext.COMPOSITE_SOURCE_OVER;

import com.sun.webkit.dom.DOMWindowImpl;
import com.sun.webkit.dom.DocumentImpl;
import com.sun.webkit.dom.ElementImpl;
import org.w3c.dom.css.CSSStyleDeclaration;
import org.w3c.dom.css.CSSValueList;

/**
 * A gradient at its default size covers its positioning box exactly once.
 * When that is also the clip, WebKit can draw it as an image. The JavaFX
 * tiled-pattern command, unlike the image command, loses the layer's blend
 * operation. Never infer an operation from pixels in the renderer.
 */
public final class AndroidMasks {
  private AndroidMasks() {}
  private static final String REPEAT = "mask-repeat";

  // Draw the tile into the empty mask. The surrounding layer applies
  // destination-in to the page when it is restored, exactly once.
  public static int composite(int layer, int op, boolean pattern) {
    return pattern && op == COMPOSITE_DESTINATION_IN && layer == op ? COMPOSITE_SOURCE_OVER : op;
  }

  // Install once on the page document. A navigation drops the observer and
  // its weak references along with that document.
  public static void apply(WebEngine engine) {
    if (engine.isJavaScriptEnabled()) {
      engine.executeScript("""
           (() => {
             const managed = new WeakMap(), repeat = 'mask-repeat'
             const all = (values, expected) => values.split(',').every(v => v.trim() === expected)
             const gradient = /^(?:linear|radial|conic)-gradient\\(/
             function singleTile(style) {
               if (!/(exclude|subtract|intersect)/.test(style.maskComposite) ||
                   style.maskOrigin !== style.maskClip || !all(style.maskSize, 'auto') ||
                   !all(style.maskPosition, '0% 0%')) return false
               // Split the computed list only at top-level commas. In particular
               // an RGB/gradient argument separator is not a layer boundary.
               const images = style.maskImage
               let start = 0, depth = 0, count = 0
               for (let i = 0; i <= images.length; i++) {
                 if (images[i] === '(') depth++
                 else if (images[i] === ')') depth--
                 else if (!depth && (i === images.length || images[i] === ',')) {
                   if (!gradient.test(images.slice(start, i).trim())) return false
                   count++
                   start = i + 1
                 }
               }
               return count >= 2
             }
             function normalize(el) {
               const style = getComputedStyle(el)
               if (managed.has(el)) {
                 const before = managed.get(el)
                 if (el.style.maskRepeat === 'no-repeat') {
                   if (singleTile(style)) return
                   el.style.maskRepeat = before
                 }
                 managed.delete(el)
               }
               if (singleTile(style) && all(style.maskRepeat, 'repeat') && el.style &&
                   !el.style.getPropertyPriority(repeat)) {
                 managed.set(el, el.style.maskRepeat)
                 el.style.maskRepeat = 'no-repeat'
               }
             }
             function visit(root) {
               if (!root || !root.isConnected) return
               normalize(root)
               for (const node of root.querySelectorAll('*')) normalize(node)
             }
             const observer = new MutationObserver(records => {
               const changed = new Set()
               for (const r of records) {
                 if (r.type === 'attributes') {
                   if (r.attributeName === 'class' || managed.has(r.target) ||
                       (r.target.style && r.target.style.maskImage)) changed.add(r.target)
                 } else if (r.target.localName === 'style') changed.add(document.documentElement)
                 else for (const n of r.addedNodes) if (n.nodeType === 1)
                   changed.add(n.localName === 'style' ? document.documentElement : n)
               }
               if (changed.has(document.documentElement)) visit(document.documentElement)
               else for (const node of changed) {
                 let parent = node.parentElement
                 while (parent && !changed.has(parent)) parent = parent.parentElement
                 if (!parent) visit(node)
               }
             })
             document.addEventListener('load', e => {
               if (e.target.localName === 'link' && e.target.relList.contains('stylesheet'))
                 visit(document.documentElement)
             }, true)
             if (document.documentElement) visit(document.documentElement)
             observer.observe(document, {childList:true, subtree:true, attributes:true, attributeFilter:['class','style']})
           })()
          """);
      return;
    }
    // With scripting disabled the document is static. Inspect computed values
    // after loading styles, with no script execution or stylesheet access.
    if (!(engine.getDocument() instanceof DocumentImpl document)
        || !(document.getDefaultView() instanceof DOMWindowImpl window)) return;
    var nodes = document.getElementsByTagName("*");
    for (int i = 0, n = nodes.getLength(); i < n; i++) {
      if (nodes.item(i) instanceof ElementImpl element) normalize(window, element);
    }
  }

  private static void normalize(DOMWindowImpl window, ElementImpl element) {
    var style = window.getComputedStyle(element, null);
    if (style == null) return;
    String op = style.getPropertyValue("mask-composite");
    if (op == null || !(op.contains("exclude") || op.contains("subtract") || op.contains("intersect"))) return;
    String origin = style.getPropertyValue("mask-origin");
    if (origin == null || !origin.equals(style.getPropertyValue("mask-clip"))
        || !only(style, "mask-size", "auto") || !only(style, "mask-position", "0% 0%")
        || !only(style, REPEAT, "repeat")) return;
    if (!(style.getPropertyCSSValue("mask-image") instanceof CSSValueList layers)
        || layers.getLength() < 2) return;
    for (int i = 0, n = layers.getLength(); i < n; i++) {
      String image = layers.item(i).getCssText();
      if (!image.startsWith("linear-gradient(") && !image.startsWith("radial-gradient(")
          && !image.startsWith("conic-gradient(")) return;
    }
    var local = element.getStyle();
    if (local == null || "important".equals(local.getPropertyPriority(REPEAT))) return;
    local.setProperty(REPEAT, "no-repeat", "");
  }

  private static boolean only(CSSStyleDeclaration style, String key, String expected) {
    String value = style.getPropertyValue(key);
    if (value == null || value.isEmpty()) return false;
    for (String part : value.split(",")) if (!expected.equals(part.strip())) return false;
    return true;
  }
}
