// The JNI names and field are part of loader-fixture/depjavafixture.c's ABI.
package dev.apksim.composeapp;

public final class DepJavaFixture {
  public static boolean childOnLoadRan;
  public static native int parentValue();
  public static native int childValue();
  public static native int grandValue();
  public static native int shadowedValue();
  public static native int registeredOverride();
  public static native int regUserValue();
}
