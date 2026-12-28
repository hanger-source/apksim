package com.sun.glass.ui.apksim;

import com.sun.glass.ui.Application;
import com.sun.glass.ui.headless.AndroidApplication;
import com.sun.glass.ui.headless.HeadlessPlatformFactory;

/** Glass entry point for the embedded device. Prism selects the renderer independently. */
public final class ApksimPlatformFactory extends HeadlessPlatformFactory {
  @Override public Application createApplication() { return new AndroidApplication(); }
}
