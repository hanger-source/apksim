package dev.apksim;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.Locale;

/** The desktop header is a separate, cached texture. Android and the stream never see its pixels. */
final class SdlTitleBar {
  private String title;
  private final BufferedImage icon;
  private final String back;
  private final Font font = new Font(Font.DIALOG, Font.PLAIN, 13);

  SdlTitleBar(String title, BufferedImage icon) {
    this.title = title;
    this.icon = icon;
    String language = System.getProperty("apksim.locale", Locale.getDefault().getLanguage());
    back = language.startsWith("zh") ? "返回" : "Back";
  }

  void title(String title) {
    this.title = title;
  }

  // One button is one slot wide, except Back which has two. SDL owns all hit testing.
  int[] paint(int width, int slot, int px, int py, int hot, int down, boolean dark, boolean maximized) {
    BufferedImage image = new BufferedImage(px, py, BufferedImage.TYPE_INT_ARGB);
    Graphics2D g = image.createGraphics();
    try {
      g.scale((double) px / width, (double) py / slot);
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
      g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
      g.setFont(font);
      Color ink = new Color(dark ? 0xe8ebf0 : 0x20262d);
      Color line = new Color(dark ? 0x484e55 : 0xdadfe5);
      g.setColor(new Color(dark ? 0x282c31 : 0xf6f7f9));
      g.fillRect(0, 0, width, slot);
      int cy = slot / 2;
      int baseline = cy + (g.getFontMetrics().getAscent() - g.getFontMetrics().getDescent()) / 2;
      g.setColor(line);
      g.fillRect(0, slot - 1, width, 1);
      g.fillRect(2 * slot, cy - 8, 1, 16);
      if (hot != 0) {
        int x = hot == 1 ? 0 : width - (5 - hot) * slot;
        g.setColor(hot == 4 ? new Color(hot == down ? 0xbb2436 : 0xd83c4b)
            : new Color(dark ? 255 : 0, dark ? 255 : 0, dark ? 255 : 0, hot == down ? 43 : 24));
        g.fillRoundRect(x + 3, 3, (hot == 1 ? 2 : 1) * slot - 6, slot - 6, 10, 10);
      }
      g.setColor(ink);
      g.setStroke(new BasicStroke(1.65f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
      g.drawPolyline(new int[]{18, 12, 18}, new int[]{cy - 6, cy, cy + 6}, 3);
      g.drawLine(12, cy, 25, cy);
      g.drawString(back, 31, baseline);
      int x = 2 * slot + 10;
      if (icon != null) {
        g.drawImage(icon, x, cy - 9, 18, 18, null);
        x += 24;
      }
      int available = width - 3 * slot - x - 6;
      var fm = g.getFontMetrics();
      if (fm.stringWidth(title) <= available) g.drawString(title, x, baseline);
      else {
        // Keep the instance number at the right on narrow screens.
        int start = 0, end = title.length();
        while (start < end) {
          int next = title.offsetByCodePoints(end, -1);
          if (fm.stringWidth(title.substring(0, start) + "…" + title.substring(next)) > available) break;
          end = next;
          if (start == end) break;
          next = title.offsetByCodePoints(start, 1);
          if (fm.stringWidth(title.substring(0, next) + "…" + title.substring(end)) > available) break;
          start = next;
        }
        g.drawString(title.substring(0, start) + "…" + title.substring(end), x, baseline);
      }
      g.setStroke(new BasicStroke(1.35f));
      x = width - slot * 5 / 2;
      g.drawLine(x - 5, cy, x + 5, cy);
      x += slot;
      if (maximized) {
        g.drawRect(x - 5, cy - 2, 7, 7);
        g.drawPolyline(new int[]{x - 2, x - 2, x + 5, x + 5, x + 3},
            new int[]{cy - 3, cy - 5, cy - 5, cy + 2, cy + 2}, 5);
      } else g.drawRect(x - 5, cy - 5, 10, 10);
      x += slot;
      if (hot == 4) g.setColor(Color.WHITE);
      g.drawLine(x - 5, cy - 5, x + 5, cy + 5);
      g.drawLine(x - 5, cy + 5, x + 5, cy - 5);
      return ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
    } finally {
      g.dispose();
    }
  }
}
