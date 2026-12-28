package dev.apksim;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ProcessBuilder.Redirect;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.StringTokenizer;

/** Direct calls from translated code. The Linux host has no Android getprop executable. */
public final class AppProcesses {
  private static final boolean LINUX = "Linux".equals(System.getProperty("os.name"));

  private AppProcesses() {}

  private static boolean getprop(String name) {
    return "getprop".equals(name) || "/system/bin/getprop".equals(name);
  }

  public static Process exec(Runtime runtime, String command) throws IOException {
    return exec(runtime, command, null, null);
  }

  public static Process exec(Runtime runtime, String command, String[] env) throws IOException {
    return exec(runtime, command, env, null);
  }

  @SuppressWarnings("deprecation")
  public static Process exec(Runtime runtime, String command, String[] env, File dir) throws IOException {
    Objects.requireNonNull(runtime);
    if (LINUX && command != null) {
      // Runtime.exec splits on whitespace. Never pass an app's arguments through a shell.
      StringTokenizer tokens = new StringTokenizer(command);
      if (tokens.hasMoreTokens() && getprop(tokens.nextToken())) {
        String[] args = new String[tokens.countTokens()];
        for (int i = 0; i < args.length; i++) args[i] = tokens.nextToken();
        return new PropertyRead(List.of(args), Redirect.PIPE);
      }
    }
    return runtime.exec(command, env, dir);
  }

  public static Process exec(Runtime runtime, String[] command) throws IOException {
    return exec(runtime, command, null, null);
  }

  public static Process exec(Runtime runtime, String[] command, String[] env) throws IOException {
    return exec(runtime, command, env, null);
  }

  public static Process exec(Runtime runtime, String[] command, String[] env, File dir) throws IOException {
    Objects.requireNonNull(runtime);
    if (LINUX && command != null && command.length > 0 && getprop(command[0]))
      return new PropertyRead(Arrays.asList(command).subList(1, command.length), Redirect.PIPE);
    return runtime.exec(command, env, dir);
  }

  public static Process start(ProcessBuilder builder) throws IOException {
    List<String> cmd = builder.command();
    if (!LINUX || cmd.isEmpty() || !getprop(cmd.get(0))) return builder.start();
    return new PropertyRead(cmd.subList(1, cmd.size()), builder.redirectOutput());
  }

  // The answer is ready before the caller reads stdout, including on the Android main thread.
  private static final class PropertyRead extends Process {
    private final InputStream stdout;
    private final InputStream stderr = InputStream.nullInputStream();
    private final OutputStream stdin = OutputStream.nullOutputStream();

    PropertyRead(List<String> args, Redirect to) throws IOException {
      for (String arg : args) {
        if (arg.indexOf('\0') >= 0) throw new IOException("invalid null character in command");
      }
      if (to == Redirect.PIPE) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new AdbShell(out).getprop(args);
        stdout = new ByteArrayInputStream(out.toByteArray());
      } else {
        stdout = InputStream.nullInputStream();
        if (to == Redirect.INHERIT) {
          new AdbShell(System.out).getprop(args);
        } else {
          try (var file = new FileOutputStream(to.file(), to.type() == Redirect.Type.APPEND)) {
            new AdbShell(file).getprop(args);
          }
        }
      }
      stdin.close();
      if (Boolean.getBoolean("apksim.traceGetprop")) System.err.println("[apksim] getprop answered in process");
    }

    @Override public InputStream getInputStream() { return stdout; }
    @Override public InputStream getErrorStream() { return stderr; }
    @Override public OutputStream getOutputStream() { return stdin; }
    @Override public int waitFor() { return 0; }
    @Override public int exitValue() { return 0; }
    @Override public void destroy() {}
  }
}
