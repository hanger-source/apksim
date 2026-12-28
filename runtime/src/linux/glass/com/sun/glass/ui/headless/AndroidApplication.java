package com.sun.glass.ui.headless;

import com.sun.glass.ui.Screen;
import com.sun.glass.ui.Window;
import java.nio.ByteBuffer;
import javafx.application.Platform;

/** Glass has one display per Android process. The sizes of individual WebViews,
 * the desktop window and the Android screen are independent. */
public final class AndroidApplication extends HeadlessApplication {
  private record Display(int width, int height, float scale) {
    Screen screen() {
      int w = Math.round(width / scale), h = Math.round(height / scale);
      int dpi = Math.round(96 * scale);
      return new Screen(0L, 32, 0, 0, w, h, 0, 0, width, height, 0, 0, w, h,
          dpi, dpi, scale, scale, scale, scale);
    }
  }

  private static Display display;
  private static boolean initialized;

  // The first screen must be known before the toolkit starts. Android may
  // rotate it later, in which case notify Glass on the event thread.
  public static synchronized void configure(int width, int height, float scale) {
    Display next = new Display(width, height, scale);
    if (next.equals(display)) return;
    display = next;
    if (initialized) Platform.runLater(Screen::notifySettingsChanged);
  }

  @Override protected Screen[] staticScreen_getScreens() {
    synchronized (AndroidApplication.class) {
      initialized = true;
      return new Screen[] { display.screen() };
    }
  }

  // EmbeddedWindow uses its own peer. Only a separate Glass window (e.g. a
  // popup) needs the virtual desktop buffer normally allocated at startup.
  @Override public Window createWindow(Window owner, Screen screen, int style) {
    if (screen == null) screen = Screen.getMainScreen();
    int bytes = Math.multiplyExact(Math.multiplyExact(screen.getWidth(), screen.getHeight()), 4);
    if (frameBuffer == null || frameBuffer.capacity() != bytes) frameBuffer = ByteBuffer.allocate(bytes);
    return super.createWindow(owner, screen, style);
  }
}
