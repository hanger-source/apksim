package javafx.scene.web;

import com.sun.webkit.dom.DOMWindowImpl;
import com.sun.webkit.dom.DocumentImpl;
import com.sun.webkit.dom.ElementImpl;
import com.sun.webkit.dom.HTMLElementImpl;
import com.sun.webkit.dom.HTMLInputElementImpl;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.Text;
import org.w3c.dom.css.CSSStyleDeclaration;

/**
 * A read of the main frame via WebKit's native DOM bindings. The page's JS world
 * must never supply an inspector, a JSON encoder or a substitute for hit testing.
 * Holds only the nodes from the last visible result, for stable item identities.
 */
public final class AndroidInspection {
  private static final AtomicLong PAGES = new AtomicLong();
  private final String page = Long.toString(PAGES.incrementAndGet());
  private Map<Node, Integer> previous = Map.of();
  private int nextId;

  public Map<String, Object> read(WebEngine engine) {
    if (!(engine.getDocument() instanceof DocumentImpl doc)
        || !(doc.getDefaultView() instanceof DOMWindowImpl window)
        || !(doc.getBody() instanceof HTMLElementImpl body)) return Map.of("status", "loading");
    int w = window.getInnerWidth(), h = window.getInnerHeight();
    if (w <= 0 || h <= 0) return Map.of("status", "resizing");
    Snapshot scan = new Snapshot(doc, window);
    scan.walk(body, new Box(0, 0, w, h), window.getScrollX(), window.getScrollY(), 0, null, null, false);
    for (var item : scan.items) {
      if (item.get("caption") instanceof String caption) {
        String label = (String) item.get("text");
        if (label.isEmpty()) item.put("text", caption);
        if (label.isEmpty() || label.equals(caption)) item.remove("caption");
      }
    }
    previous = scan.ids;
    boolean scrollable = scan.scrolling instanceof ElementImpl root && root.getScrollHeight() > h + 1;
    String status = "loading".equals(doc.getReadyState()) ? "loading" : scan.partial ? "partial" : "ready";
    return Map.of("page", page, "status", status, "width", w, "height", h,
        "scrollable", scrollable, "items", scan.items, "painted", scan.painted);
  }

  private record Box(double l, double t, double r, double b) {
    Box clip(Box other) {
      return new Box(Math.max(l, other.l), Math.max(t, other.t), Math.min(r, other.r), Math.min(b, other.b));
    }
    boolean empty() { return r - l < 1 || b - t < 1; }
    List<Double> edges() { return List.of(l, t, r, b); }
  }

  private static String role(HTMLElementImpl e, String tag) {
    if (e instanceof HTMLInputElementImpl input) {
      return switch (input.getType()) {
        case "button", "submit", "reset", "image" -> "Button";
        case "checkbox" -> "CheckBox";
        case "radio" -> "RadioButton";
        case "search" -> "SearchField";
        default -> "TextField";
      };
    }
    if (tag.equals("textarea") || e.getIsContentEditable()) return "TextField";
    if (tag.equals("select")) return "ComboBox";
    return switch (attr(e, "role")) {
      case "button" -> "Button";
      case "link" -> "Link";
      case "checkbox" -> "CheckBox";
      case "radio" -> "RadioButton";
      case "switch" -> "Switch";
      case "tab" -> "Tab";
      case "option" -> "Option";
      case "menuitem" -> "MenuItem";
      case "combobox" -> "ComboBox";
      case "textbox" -> "TextField";
      case "searchbox" -> "SearchField";
      case "img" -> "Image";
      default -> e.webkitMatchesSelector("a[href]") ? "Link" : tag.equals("img") ? "Image"
          : e.webkitMatchesSelector("button,summary,[onclick],[tabindex='0']") ? "Button" : "";
    };
  }

  private static String attr(Element e, String key) {
    String value = e.getAttribute(key);
    if (value == null) return "";
    return value.substring(0, Math.min(value.length(), 1024)).strip();
  }

  private static void state(Map<String, Object> item, String name, String value) {
    if ("true".equals(value) || "false".equals(value)) item.put(name, Boolean.valueOf(value));
  }

  private final class Snapshot {
    final DocumentImpl doc;
    final DOMWindowImpl window;
    final Element scrolling, focused;
    final Map<Node, Integer> ids = new HashMap<>();
    final List<Map<String, Object>> items = new ArrayList<>();
    final List<Map<String, Object>> painted = new ArrayList<>();
    int budget = 2400;
    boolean partial;

    Snapshot(DocumentImpl doc, DOMWindowImpl window) {
      this.doc = doc;
      this.window = window;
      // OpenJFX ships native selector and CSSOM bindings, but not the
      // generated Document.activeElement / scrollingElement entry points.
      focused = doc.querySelector(":focus");
      scrolling = "BackCompat".equals(doc.getCompatMode()) ? doc.getBody() : doc.getDocumentElement();
    }

    Map<String, Object> item(Node node, Integer parent, Box box, String type, String text) {
      Integer id = previous.get(node);
      if (id == null) id = ++nextId;
      ids.put(node, id);
      Map<String, Object> result = new LinkedHashMap<>();
      result.put("id", id);
      if (parent != null) result.put("parent", parent);
      result.put("role", type);
      result.put("text", text);
      result.put("box", box.edges());
      items.add(result);
      return result;
    }

    // Offset parents determine layout. Scrolling of intervening containers is
    // accounted for separately during descent. Skip unprovable geometry.
    Box bounds(ElementImpl e, double sx, double sy) {
      double x = e.getOffsetLeft() - sx, y = e.getOffsetTop() - sy;
      int depth = 0;
      for (Element p = e.getOffsetParent(); p instanceof ElementImpl a; p = a.getOffsetParent()) {
        if (++depth > 80) { partial = true; return new Box(0, 0, 0, 0); }
        x += a.getOffsetLeft() + a.getClientLeft();
        y += a.getOffsetTop() + a.getClientTop();
      }
      return new Box(x, y, x + e.getOffsetWidth(), y + e.getOffsetHeight());
    }

    Element center(Box b) {
      return doc.elementFromPoint((int) ((b.l + b.r) / 2), (int) ((b.t + b.b) / 2));
    }

    boolean hits(HTMLElementImpl e, Box b, boolean action) {
      Element hit = center(b);
      if (hit == null) return false;
      if (e.equals(hit)) return true;
      if (!e.contains(hit)) return false;
      if (action) {
        for (Node p = hit; p != null && !e.equals(p); p = p.getParentNode()) {
          if (p instanceof HTMLElementImpl child) {
            String type = role(child, child.getTagName().toLowerCase(Locale.ROOT));
            if (!type.isEmpty() && !type.equals("Image")) return false;
          }
        }
      }
      return true;
    }

    void walk(HTMLElementImpl e, Box clip, double sx, double sy, int depth, Integer parent,
              Map<String, Object> owner, boolean disabled) {
      if (--budget < 0 || items.size() + painted.size() >= 400 || depth > 80) { partial = true; return; }
      String tag = e.getTagName().toLowerCase(Locale.ROOT);
      switch (tag) {
        case "script", "style", "noscript", "template", "option", "object", "embed", "audio" -> { return; }
      }
      if (e instanceof HTMLInputElementImpl field && switch (field.getType()) {
        case "hidden", "password", "file" -> true;
        default -> false;
      }) return;
      if (e.webkitMatchesSelector("[hidden],[inert],[aria-hidden=true]")) return;
      CSSStyleDeclaration style = window.getComputedStyle(e, null);
      if (style == null || "none".equals(style.getPropertyValue("display"))
          || "0".equals(style.getPropertyValue("opacity"))
          || "hidden".equals(style.getPropertyValue("content-visibility"))) return;
      if (!"none".equals(style.getPropertyValue("transform"))) { partial = true; return; }
      if ("fixed".equals(style.getPropertyValue("position"))) {
        sx = sy = 0;
        clip = new Box(0, 0, window.getInnerWidth(), window.getInnerHeight());
      }
      Box rect = bounds(e, sx, sy), box = rect.clip(clip);
      String overflowX = style.getPropertyValue("overflow-x"), overflowY = style.getPropertyValue("overflow-y");
      boolean visible = !box.empty() && "visible".equals(style.getPropertyValue("visibility"));
      // An explicit control on a canvas can be hit independently of the
      // pixels it paints. Never descend into its fallback or a subframe.
      boolean frame = tag.equals("iframe") || tag.equals("frame");
      boolean pixels = frame || tag.equals("canvas") || tag.equals("video");
      if (visible && pixels) painted.add(Map.of("type", tag, "box", box.edges()));
      if (frame) return;
      boolean scroll = visible && !pixels && ("auto".equals(overflowY) || "scroll".equals(overflowY))
          && e.getScrollHeight() > e.getClientHeight() + 1;
      String type = role(e, tag);
      boolean image = type.equals("Image");
      boolean field = type.equals("SearchField") || type.equals("TextField");
      boolean action = !type.isEmpty() && !image;
      disabled |= e.webkitMatchesSelector(":disabled,[readonly],[aria-disabled=true]");
      if (visible && (action || image && owner == null || scroll) && hits(e, box, action)) {
        if (items.size() + painted.size() >= 400) { partial = true; return; }
        String label = field ? attr(e, "placeholder") : "";
        if (label.isEmpty()) label = attr(e, "aria-label");
        if (label.isEmpty() && image) label = attr(e, "alt");
        if (label.isEmpty()) label = attr(e, "title");
        var current = item(e, parent, box, type.isEmpty() ? "ScrollArea" : type, label);
        current.put("clickable", action);
        current.put("enabled", !disabled);
        current.put("field", field);
        current.put("scrollable", scroll);
        current.put("focused", e.equals(focused));
        state(current, "selected", attr(e, "aria-selected"));
        if (e instanceof HTMLInputElementImpl input && (type.equals("CheckBox") || type.equals("RadioButton")))
          current.put("checked", input.getChecked());
        else state(current, "checked", attr(e, e.hasAttribute("aria-checked") ? "aria-checked" : "aria-pressed"));
        if (action) owner = current;
        parent = ids.get(e);
      } else if (action) owner = null;
      if (pixels || field || image || tag.equals("input") || tag.equals("select") || tag.equals("textarea")) return;
      boolean clipsX = !"visible".equals(overflowX), clipsY = !"visible".equals(overflowY);
      if (!e.equals(scrolling)) {
        if (clipsX || clipsY) {
          double l = rect.l + e.getClientLeft(), t = rect.t + e.getClientTop();
          clip = clip.clip(new Box("visible".equals(overflowX) ? clip.l : l,
              "visible".equals(overflowY) ? clip.t : t, "visible".equals(overflowX) ? clip.r : l + e.getClientWidth(),
              "visible".equals(overflowY) ? clip.b : t + e.getClientHeight()));
          if (clip.empty()) return;
        }
        sx += e.getScrollLeft();
        sy += e.getScrollTop();
      }
      for (Node child = e.getFirstChild(); child != null; child = child.getNextSibling()) {
        if (budget <= 0 || items.size() + painted.size() >= 400) { partial = true; break; }
        if (child instanceof HTMLElementImpl node) {
          walk(node, clip, sx, sy, depth + 1, parent, owner, disabled);
        } else if (visible && child instanceof Text text) {
          --budget;
          if (text.getLength() == 0) continue;
          if (text.getLength() > 1024) { partial = true; continue; }
          String str = text.getData().strip();
          if (str.isEmpty()) continue;
          // A clipped paragraph or overlapping child has no unambiguous native
          // text rectangle. Don't report invisible portions as actionable text.
          String security = style.getPropertyValue("-webkit-text-security");
          if (!rect.equals(box) || !e.equals(center(box))
              || clipsX && e.getScrollWidth() > e.getClientWidth() + 1
              || clipsY && e.getScrollHeight() > e.getClientHeight() + 1
              || (security != null && !security.isEmpty() && !"none".equals(security))
              || "0px".equals(style.getPropertyValue("font-size"))
              || "rgba(0, 0, 0, 0)".equals(style.getPropertyValue("color"))) { partial = true; continue; }
          if (owner == null) item(text, parent, box, "StaticText", str);
          else {
            String old = (String) owner.getOrDefault("caption", "");
            String caption = old.isEmpty() ? str : old + " " + str;
            owner.put("caption", caption.substring(0, Math.min(1024, caption.length())));
          }
        }
      }
    }
  }
}
