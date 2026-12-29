package dev.apksim;

import java.nio.ByteBuffer;

/**
 * One desktop surface per process. An app without a surface can still render, record,
 * stream and take screenshots. A hidden surface stays alive and can be shown again.
 */
interface WindowBackend {
  /** Presentation does not imply integration with the host desktop. */
  enum Service { DEVICE_MENU, CLIPBOARD, EXTERNAL_LINKS, MOVIE_RECORDER, BAR_TEXTURES }
  boolean supports(Service service);

  long present(ByteBuffer pixels, long damage);
  /** Release unused staging buffers without losing the displayed or queued image. */
  void trimSurfaces();
  /** Time of input on the host's monotonic clock, before it waited in the window queue. */
  record Input(SimWindow.Event event, long atNanos) {}
  Input poll();
  int exposure();
  String state();
  String displayInfo();
  void setMode(int mode);
  void setTitle(String title);
  void setFloat(int on);
  boolean floating();
  void resize(int width, int height, boolean actualSize);
  void zoom(int how);
  default void overlay(StreamBars.Overlay bars) {}
  /** Add the system UI to a private device-resolution copy for Android screencap. */
  void composeDisplay(android.graphics.Bitmap image);
  void closeHides(boolean hide);
  void close();
  void snapshot(String path);
}
