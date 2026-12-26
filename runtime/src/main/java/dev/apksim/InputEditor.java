package dev.apksim;

import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import java.lang.ref.WeakReference;
import java.util.List;

/**
 * The editor the input method actually serves. A view can host many fields and a hardware
 * keyboard need never raise the software one. Only on Android's main thread.
 */
final class InputEditor {
  private static WeakReference<EditorInfo> last = new WeakReference<>(null);
  private static long generation;

  /** Keep no editor contents, and no strong reference to the connection or its view across edits. */
  static String current(List<View> roots) {
    try {
      View root = Host.keyTarget(roots);
      View view = root == null ? null : root.findFocus();
      EditorInfo info = view == null || !view.isShown() || !view.hasWindowFocus()
          ? null : ShadowSimInputMethodManager.editorInfo(view);
      if (info != last.get()) {
        last = new WeakReference<>(info);
        generation++;
      }
      if (info == null || info.inputType == 0 || FlightRecorder.passwordFocused(true)) return null;
      return "v" + InspectTree.id(view) + "." + generation;
    } catch (RuntimeException unavailable) {
      return null;  // A broken editor must neither accept input nor prevent inspection of the rest of the window.
    }
  }

  private InputConnection selecting;
  private long deadline;

  /** False holds the command at the head of the queue. Never send a selection or a commit twice. */
  boolean advance(Control.Pending cmd, boolean busy) {
    if (busy) {
      cmd.fail("error: input queued");
      return true;
    }
    String answer;
    try {
      answer = edit(cmd.args);
    } catch (RuntimeException rejected) {
      // A view's exception may contain its text.
      answer = "error: editor failed";
    }
    if (answer == null) return false;
    if (answer.equals("ok")) cmd.finish(answer);
    else cmd.fail(answer);
    return true;
  }

  private String edit(String[] args) {
    if (args.length != 4 || !(args[2].equals("replace") || args[2].equals("insert")))
      return "error: usage: edit64 EDITOR replace|insert BASE64";
    List<View> roots = Host.rootViews();
    View root = Host.keyTarget(roots);
    View view = root == null ? null : root.findFocus();
    if (selecting != null) {
      if (System.nanoTime() >= deadline) return "error: selection expired";
      if (pending(view)) return null;
    }
    InputConnection ic = view == null ? null : ShadowSimInputMethodManager.connectionTo(view);
    String id = args[1];
    if (ic == null || (selecting != null && ic != selecting) || !id.equals(current(roots))) return "error: editor changed";
    android.os.Handler handler = ic.getHandler();
    if (handler != null && !handler.getLooper().isCurrentThread()) return "error: editor runs on another thread";
    String text;
    try {
      text = new String(java.util.Base64.getDecoder().decode(args[3]), java.nio.charset.StandardCharsets.UTF_8);
    } catch (IllegalArgumentException invalid) {
      return "error: invalid text encoding";
    }
    if (text.isEmpty() || text.codePoints().anyMatch(Character::isISOControl)) return "error: expected one line of text";
    // An adapter can start batching before returning the base implementation's
    // false result. Always balance a begin, including on refused selection.
    ic.beginBatchEdit();
    try {
      if (selecting == null && args[2].equals("replace")) {
        if (!ic.finishComposingText() || !ic.performContextMenuAction(android.R.id.selectAll))
          return "error: editor refused selection";
        // A WebView reports the new selection (possibly even a new focused field)
        // back to Android after the page runs its handlers. Let the looper deliver it.
        if (pending(view)) {
          selecting = ic;
          deadline = System.nanoTime() + 2_000_000_000L;
          return null;
        }
      }
      if (ic != ShadowSimInputMethodManager.connectionTo(view) || !id.equals(current(Host.rootViews())))
        return "error: editor changed";
      return ic.commitText(text, 1) ? "ok" : "error: editor rejected input";
    } finally {
      ic.endBatchEdit();
    }
  }

  private static boolean pending(View view) {
    return view instanceof android.webkit.WebView && dev.apksim.webview.Mac.unanswered(view, Long.MAX_VALUE);
  }
}
