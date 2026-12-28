package dev.apksim.adapterfixture;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.system.Os;
import android.widget.TextView;
import dev.apksim.composeapp.DepJavaFixture;
import dev.apksim.composeapp.PageFixtures;

public class NativeActivity extends Activity {
  private final StringBuilder report = new StringBuilder();

  private void probe(String name, Runnable run) {
    report.append(name).append('=');
    try {
      run.run();
      report.append("ok");
    } catch (LinkageError | RuntimeException e) {
      report.append(e);
      e.printStackTrace();
    }
    report.append(' ');
  }

  private static boolean available(String name) {
    try {
      System.loadLibrary(name);
      return true;
    } catch (UnsatisfiedLinkError expected) {
      return false;
    }
  }

  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    String abi = Build.SUPPORTED_ABIS[0];
    report.append("build=").append(abi).append(' ');
    probe("uname", () -> report.append(Os.uname().machine).append('/'));
    probe("negative", () -> {
      if (available("adapter_absent")) throw new IllegalStateException("unexpected load");
    });
    probe("deps", () -> {
      System.loadLibrary("depjavaparent");
      report.append(DepJavaFixture.childOnLoadRan + "/" + DepJavaFixture.parentValue() + "/"
          + DepJavaFixture.childValue() + "/" + DepJavaFixture.grandValue() + "/"
          + DepJavaFixture.shadowedValue() + "/");
    });
    probe("register", () -> {
      System.loadLibrary("depjavareg");
      report.append(DepJavaFixture.registeredOverride() + "/");
      System.loadLibrary("depjavareguser");
      report.append(DepJavaFixture.regUserValue() + "/" + DepJavaFixture.registeredOverride() + "/");
    });
    probe("relro", () -> {
      System.loadLibrary("pagefixture4k");
      report.append(new PageFixtures().check4k()).append('/');
    });
    probe("marker", () -> {
      for (String cpu : new String[]{"arm64-v8a", "x86_64"}) {
        if (available("marker_" + cpu)) report.append(cpu).append('/');
      }
    });
    // Imports NDK media APIs. Loading must not require a host media implementation.
    probe("media", () -> System.loadLibrary("missingfixture"));
    TextView result = new TextView(this);
    result.setText(report.append("DONE").toString());
    setContentView(result);
  }
}
