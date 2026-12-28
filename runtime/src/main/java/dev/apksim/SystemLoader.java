package dev.apksim;

/**
 * What {@code ClassLoader.getSystemClassLoader()} answers code of the APK's (the translator sends the call here): on a
 * device a loader of its own, with no path to speak of and the boot class loader above it, which finds the platform's
 * classes and none of the app's. The JVM's holds the app's classes, so an app that took it for a parent that knows
 * nothing of the app (a plugin kept apart from its host) got the opposite. {@link DexLoading} has the platform's classes
 * for a loader that does not lead to the app.
 */
public final class SystemLoader {
  private SystemLoader() {}

  // Android code calls Object.class.getClassLoader().loadClass(name) directly. The JVM uses
  // null for that loader and its platform loader alone cannot see the Android framework.
  static final ClassLoader BOOT = new ClassLoader(null) {
    @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
      Class<?> type = DexLoading.platformClass(name);
      if (type == null) throw new ClassNotFoundException(name);
      return type;
    }
  };

  // A boot class lookup does not need to construct a dex path. The device's system path
  // is ".", and an app's working folder is "/".
  private static final class SystemPath {
    static final ClassLoader LOADER = new dalvik.system.PathClassLoader("/", BOOT);
  }

  public static ClassLoader get() {
    return SystemPath.LOADER;
  }
}
