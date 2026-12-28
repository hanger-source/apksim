package dev.apksim;

import java.nio.file.Path;

/**
 * The machine apksim runs on. On a Mac it has a window, Metal and VideoToolbox; elsewhere (Linux containers,
 * CI) it runs headless, with shaders on the CPU and no hardware video decoding.
 */
public final class HostOs {
  public static final boolean MAC = System.getProperty("os.name", "").startsWith("Mac");
  private static final boolean LINUX = "Linux".equals(System.getProperty("os.name"));
  public static final boolean LINUX_WEBKIT = LINUX && Boolean.getBoolean("apksim.linuxWebKit");

  /** Android, uname, ART and ELF name the same CPU differently. */
  enum Abi {
    ARM64("arm64-v8a", "aarch64", "arm64", 183),
    X86_64("x86_64", "x86_64", "x86_64", 62);

    final String android, machine, instructionSet;
    final int elfMachine;

    Abi(String android, String machine, String instructionSet, int elfMachine) {
      this.android = android;
      this.machine = machine;
      this.instructionSet = instructionSet;
      this.elfMachine = elfMachine;
    }
  }

  static final Abi HOST_ABI = switch (System.getProperty("os.arch", "")) {
    case "aarch64", "arm64" -> Abi.ARM64;
    case "amd64", "x86_64" -> Abi.X86_64;
    default -> throw new UnsupportedOperationException("Unsupported host CPU: " + System.getProperty("os.arch"));
  };
  static final boolean ARM64_BRIDGE = LINUX && HOST_ABI == Abi.X86_64
      && !System.getenv().getOrDefault("APKSIM_ARM64_BRIDGE", "").isEmpty();
  static final Abi APP_ABI = ARM64_BRIDGE ? Abi.ARM64 : HOST_ABI;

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
}
