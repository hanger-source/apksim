# Native Linux runtime

The Linux launcher runs one JVM per Android process. Use it without a display on a
server or open an SDL 3 window on Wayland or X11. A desktop client and a script can
use the same control connection protocol. The Linux desktop needs no browser.

## Assemble the runtime

Run in a prepared source checkout with the Java build and Linux component directory.
The component directory supplies the slim Android class path, ICU data and fonts.
The original framework JAR under `work/lib` supplies the requested CPU's native library.
Choose `x86_64` or `arm64` for the machine that runs the JVM, independent of the build
machine and of the APK.

```sh
gradle deps linuxSkija
scripts/build.sh
python3 -B scripts/package-linux.py --arch x86_64 > linux.tar
```

The Skija native libraries are extracted from the matching Maven artifacts into
`work/skija/{x64,arm64}`. Only the requested target is packaged. Provide
libGL.so.1, libEGL.so.1, libGLESv2.so.2, libfontconfig.so.1 and a hardware driver.
On a server with no X11 or Wayland session the launcher requests surfaceless EGL
unless EGL_PLATFORM was set. Check access to the GPU render device as the launch user.
Run `python3 -B scripts/shadow-check.py --gpu --engine /path/to/engine/apksim`
from a checkout. A software renderer cannot pass this test. See
[rendering](internals/rendering.md#gpu-fallbacks-and-shader-profiles).

Optional build inputs

- `--components DIR` selects the component directory (default `work/linux-guest`).
  `--jars DIR` selects the Java build output (default `work`).
- `--openjfx DIR` includes the target CPU's JavaFX modules and the WebView adapter.
- `--arm64-bridge DIR` includes a complete translation component for ARM64 APKs
  on x86_64 Linux. The component supplies the host libraries, matching proxies and
  guest `system/` tree. Package the JNI entry library and translator from one build.
  Build them against a glibc baseline supported by the target. The same CPU can run
  distributions with different glibc versions.

## Install and launch

Extract the archive into a private directory on the target. Put JDK 24 in `jdk/`
or set `JAVA_HOME`. Install a C compiler, pkg-config, Expat and the FFmpeg development
libraries (avcodec, avutil and swscale). A desktop also needs SDL 3.2 or newer, including
its development files. Translated apps use bubblewrap with user namespaces, unzip,
ICU tools and OpenSSL. Keep the package on a Linux filesystem that supports hard links.

```sh
bash engine/scripts/install-linux.sh all
export JAVA_HOME="$PWD/jdk" APKSIM_JAVA="$PWD/jdk/bin/java"
export APKSIM_HOME="$HOME/.local/state/apksim"
engine/apksim --window front --control auto /path/to/app.apk
```

On a server install `core` and launch with `--headless` (the Linux default).
Install `desktop` later to add the window backend. With the WebView module set
`APKSIM_OPENJFX="$PWD/openjfx"` before launching.

For a translated APK on an x86_64 host, also set the following in the package root.
The launcher mounts the packaged guest tree at `/system` for that process.

```sh
export APKSIM_ARM64_BRIDGE="$PWD/arm64" LD_LIBRARY_PATH="$PWD/mesa"
export ANDROID_ROOT=/system ANDROID_DATA=/data
export ANDROID_I18N_ROOT=/system ANDROID_TZDATA_ROOT=/system
engine/apksim --window background --control auto /path/to/arm64-app.apk
```

Use a fresh shell with the bridge unset for an APK with host-native libraries.
Each launch has one app ABI.

## Display and control

- `--window front|nofocus|background|minimized|hidden` selects visibility. The compositor
  controls focus and stacking. Use `window` to query the window and `display` to see
  the actual presentation driver, submissions and replacements.
- SDL uses the system driver by default. `SDL_RENDER_DRIVER=software` selects software
  presentation. Android HWUI rasterization, app GLES, WebView and SDL presentation have
  separate execution paths. An OpenGL window alone establishes GPU presentation.
- `APKSIM_WINDOW_LABEL`, `APKSIM_WINDOW_ICON` (PNG path) and `APKSIM_WINDOW_ID` select
  the desktop identity. Use the same ID as the desktop entry's filename stem and
  StartupWMClass. Put an instance number in the title. `APKSIM_INTEGRATED_TITLE=1`
  adds a draggable title strip with Back and window controls outside the Android viewport.
- `shot --display FILE.png` captures device pixels including Android bars.
  `wshot FILE.ppm` captures the scaled client area including its integrated title.
  Resizing the window leaves the Android dimensions and script coordinates unchanged.
- With `--jvm -Dapksim.connectionBoundWriter=true` a controlling client claims the
  connection before sending input. Other clients can read frames. The desktop waits
  for release or disconnect before accepting app input, including Back.

On Windows x64 the intended host is a Linux x86_64 distribution under WSL2 with WSLg.
Run the Linux commands in that distribution. Validate the graphics driver, desktop
identity, input and guest mounts there separately. The Linux x86_64 desktop checks
cover Wayland and X11 on native Linux.
