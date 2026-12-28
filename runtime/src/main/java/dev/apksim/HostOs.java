package dev.apksim;

import java.nio.file.Path;

/**
 * The machine apksim runs on. On a Mac it has a window, Metal and VideoToolbox; elsewhere (Linux containers,
 * CI) it runs headless, with shaders on the CPU and no hardware video decoding.
 */
public final class HostOs {
  public static final boolean MAC = System.getProperty("os.name", "").startsWith("Mac");
  public static final boolean LINUX_WEBKIT = "Linux".equals(System.getProperty("os.name")) && Boolean.getBoolean("apksim.linuxWebKit");
  static final boolean X86_64 = System.getProperty("os.arch", "").matches("amd64|x86_64");
  // One ABI per app process. Host calls (Libc, the JVM and the renderer) keep the host's ABI.
  static final boolean ARM64_BRIDGE = X86_64 && !MAC && System.getenv("APKSIM_ARM64_BRIDGE") != null
      && !System.getenv("APKSIM_ARM64_BRIDGE").isEmpty();

  private HostOs() {}

  /** Only framework artifacts use the SDK's immutable image. APKs always use their own cache root. */
  static Path frameworkDir() {
    String image = System.getProperty("apksim.frameworkImage");
    if (image != null) return Path.of(image);
    String root = System.getProperty("apksim.cacheRoot");
    return root == null || root.isEmpty() ? null : Path.of(root, "framework");
  }

  static boolean writableFramework() {
    return System.getProperty("apksim.frameworkImage") == null && !BeamSandbox.ON;
  }

  /** One of apksim's own native libraries, by base name ("libelfloader"). */
  public static Path runtimeLib(String baseName) {
    return Path.of(System.getProperty("apksim.runtime"), baseName + (MAC ? ".dylib" : ".so"));
  }

  /** The APK's native code directory for this process. */
  static String apkAbi() {
    return X86_64 && !ARM64_BRIDGE ? "x86_64" : "arm64-v8a";
  }
}
