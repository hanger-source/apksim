package dev.apksim;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

/** The Android device owns its clipboard. Each host decides when to exchange text with it. */
final class DeviceClipboard {
  private final Context context;
  private ClipboardManager manager;

  DeviceClipboard(Context context) {
    this.context = context;
  }

  private ClipboardManager manager() {
    if (manager == null) manager = context.getSystemService(ClipboardManager.class);
    return manager;
  }

  void onChange(ClipboardManager.OnPrimaryClipChangedListener listener) {
    manager().addPrimaryClipChangedListener(listener);
  }

  private ClipData.Item first() {
    ClipData clip = manager().getPrimaryClip();
    return clip == null || clip.getItemCount() == 0 ? null : clip.getItemAt(0);
  }

  String text() {
    ClipData.Item item = first();
    return item == null ? null : String.valueOf(item.coerceToText(context));
  }

  /** A plain text transfer must never open an app-provided URI. */
  String plainText() {
    ClipData.Item item = first();
    return item == null || item.getText() == null ? null : item.getText().toString();
  }

  void set(String label, String text) {
    manager().setPrimaryClip(ClipData.newPlainText(label, text));
  }

  private boolean copySelection() {
    View root = Host.keyTarget(Host.rootViews());
    View view = root == null ? null : root.findFocus();
    // Let the focused editor enforce its copy policy, including password and selection restrictions.
    return view != null && view.isShown() && view.hasWindowFocus() && !FlightRecorder.passwordFocused(true)
        && view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null);
  }

  // The control socket splits words and folds line breaks. --base64 carries plain
  // text losslessly, including literal "(empty)" and "error:" at the start of a line.
  String command(String[] args) {
    boolean encoded = args.length > 1 && args[1].equals("--base64");
    int op = encoded ? 2 : 1;
    String action = args.length > op ? args[op] : "get";
    if (action.equals("set") && args.length > op + 1) {
      String value;
      if (encoded) {
        if (args.length != op + 2) return Answers.failed("error: expected one encoded value");
        try {
          value = new String(Base64.getDecoder().decode(args[op + 1]), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) {
          return Answers.failed("error: invalid clipboard encoding");
        }
      } else {
        value = String.join(" ", Arrays.copyOfRange(args, op + 1, args.length));
      }
      set("apksim", value);
      return "ok";
    }
    if (args.length > op + 1 || !(action.equals("get") || action.equals("copy")))
      return Answers.failed("error: usage: clipboard [--base64] [get|copy|set TEXT]");
    if (action.equals("copy") && !copySelection()) return "no-selection";
    if (!encoded) {
      String value = text();
      return value == null ? "(empty)" : value;
    }
    String value = plainText();
    if (value == null || value.isEmpty()) return "empty";
    return "text " + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }
}
