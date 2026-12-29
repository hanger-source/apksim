package dev.apksim.adapterfixture;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.widget.TextView;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Compare translated Java exec with real child processes in the same private filesystem. */
public final class PrivateRootActivity extends Activity {
  private final StringBuilder result = new StringBuilder();
  private interface Test { boolean run() throws Exception; }

  private void probe(String name, Test test) {
    try {
      if (!test.run()) throw new AssertionError("unexpected response");
      result.append(name).append("=OK ");
    } catch (Exception | AssertionError e) {
      System.err.println("adapter-root " + name + " " + e);
      result.append(name).append("=ERR ");
    }
  }

  private static String read(Process child) throws Exception {
    try (InputStream out = child.getInputStream(); InputStream err = child.getErrorStream();
         OutputStream in = child.getOutputStream()) {
      // All commands have bounded output (one property snapshot at most).
      if (!child.waitFor(3, TimeUnit.SECONDS)) throw new IOException("child timeout");
      if (child.exitValue() != 0) throw new IOException("exit " + child.exitValue() + " "
          + new BufferedReader(new InputStreamReader(err)).readLine());
      return new String(out.readAllBytes(), StandardCharsets.UTF_8);
    } finally { child.destroy(); }
  }

  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    TextView view = new TextView(this);
    setContentView(view);
    new Thread(() -> {
      String sdk = Build.VERSION.SDK_INT + "\n";
      Runtime vm = Runtime.getRuntime();
      probe("javaSdk", () -> sdk.equals(read(vm.exec("getprop ro.build.version.sdk"))));
      if ("1".equals(System.getenv("APKSIM_PRIVATE_ROOT"))) {
        probe("properties", () -> {
          String direct = read(vm.exec("getprop"));
          return direct.contains("[ro.build.version.sdk]: [" + Build.VERSION.SDK_INT + "]")
              && direct.equals(read(new ProcessBuilder("sh", "-c", "getprop").start()));
        });
        // A direct /system/bin/getprop exec is also intercepted. Force shell resolution.
        probe("shellSdk", () -> sdk.equals(read(new ProcessBuilder("sh", "-c",
            "/system/bin/getprop ro.build.version.sdk").start())));
        String token = UUID.randomUUID().toString();
        String name = "adapter-" + token;
        probe("write", () -> {
          File marker = new File(Environment.getExternalStorageDirectory(), name);
          try (FileOutputStream file = new FileOutputStream(marker)) {
            file.write(token.getBytes(StandardCharsets.UTF_8));
          }
          return true;
        });
        String[] roots = {"/storage/emulated/0", "/sdcard", "/storage/self/primary"};
        String[] ids = {"emulated", "sdcard", "primary"};
        for (int i = 0; i < roots.length; i++) {
          String path = roots[i] + "/" + name;
          probe(ids[i], () -> token.equals(read(new ProcessBuilder("cat", path).start())));
          probe(ids[i] + "Stat", () -> !read(new ProcessBuilder("stat", "-f", path).start()).isEmpty());
        }
      } else {
        result.append("NO_PRIVATE_ROOT ");
      }
      runOnUiThread(() -> view.setText(result.toString() + "DONE"));
    }, "adapter-root").start();
  }
}
