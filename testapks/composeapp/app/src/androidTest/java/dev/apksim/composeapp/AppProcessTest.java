package dev.apksim.composeapp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assume.assumeTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import org.junit.Test;

/** Call from the app's own DEX, outside the instrumentation shell. */
public final class AppProcessTest {
  @Test public void getpropFromTheApp() throws Exception {
    assumeTrue("Linux or Android", "Linux".equals(System.getProperty("os.name")));
    Runtime runtime = Runtime.getRuntime();
    String id = line(runtime.exec("getprop ro.build.display.id"));
    assertFalse(id.isEmpty());
    assertEquals(id, line(new ProcessBuilder("/system/bin/getprop", "ro.build.display.id").start()));
    assertEquals("", line(runtime.exec("getprop debug.apksim.missing")));
    assertEquals("two words", line(runtime.exec(new String[] {"getprop", "debug.apksim.missing", "two words"})));
  }

  private static String line(Process process) throws IOException, InterruptedException {
    try (BufferedReader stdout = new BufferedReader(new InputStreamReader(process.getInputStream(), "UTF-8"))) {
      String value = stdout.readLine();
      assertNull(stdout.readLine());
      assertEquals(0, process.waitFor());
      return value;
    } finally {
      process.destroy();
    }
  }
}
