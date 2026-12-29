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
  `--jars DIR` selects the Java build output (default `work`). Keep `apksim.jar` and
  `runtime/android-all-flat.jar` together. The latter contains code generated from
  this build of the engine.
- `--openjfx DIR` includes the target CPU's JavaFX modules and the WebView adapter.
- `--d3d12 DIR` packages a Mesa vendor stack for Linux hosts with a DXG device.
  It is independent of the window backend and Android ABI.
- `--arm64-bridge DIR` includes a complete translation component for ARM64 APKs
  on x86_64 Linux. The component supplies the host libraries, matching proxies and
  guest `system/` tree. Package the JNI entry library and translator from one build.
  Build them against a glibc baseline supported by the target. The same CPU can run
  distributions with different glibc versions.

### Mesa D3D12 on WSL2

Mesa 26.2.4 can deadlock when a D3D12 allocation reclaims a buffer while holding
the slab manager mutex. [Mesa 26.2.6](https://docs.mesa3d.org/relnotes/26.2.6.html)
moved reclamation outside that lock. Build from the upstream `mesa-26.2.8` tag
(`36cc09f44f7b267b27c399e039265c21bc98e691`) for the target CPU on Ubuntu 26.04.
The input source directory must contain the release's `VERSION` and `meson.build`.

```sh
sudo apt-get install build-essential pkg-config meson ninja-build python3-mako python3-yaml \
  python3-packaging python3-ply directx-headers-dev bison flex libglvnd-dev \
  libx11-xcb-dev libxcb-dri2-0-dev libxcb-dri3-dev libxcb-present-dev libxcb-randr0-dev \
  libxcb-glx0-dev libxcb-xfixes0-dev libxcb-sync-dev libxcb-shm0-dev libxshmfence-dev \
  libxdamage-dev libxext-dev libxxf86vm-dev libxrandr-dev libdrm-dev libudev-dev \
  libwayland-dev libwayland-egl-backend-dev wayland-protocols \
  libzstd-dev libelf-dev libexpat1-dev zlib1g-dev mesa-libgallium
bash scripts/build-mesa-d3d12.sh "$MESA_SRC" "$BUILD_DIR" "$D3D12_DIR"
```

Use a new output directory, and pass it to `scripts/package-linux.py --d3d12`.
The builder needs no GPU. Set `GALLIUM_DRIVER=d3d12` for an installed engine
on a host with a working `/dev/dxg` and WSL GPU libraries. apksim then supplies
the packaged EGL, GLX, GBM and Gallium libraries to the JVM. Other processes
and drivers keep their own library paths. The system provides GLVND and the
Mesa vendor registration. The same component serves offscreen EGL and SDL.
Check the loaded `libgallium` in `/proc/PID/maps` and exercise a sustained
workload with repeated bitmap resampling. A first frame can precede the stall.

## Install and launch

Extract the archive into a private directory on the target. Put JDK 24 in `jdk/`
or set `JAVA_HOME`. Install a C compiler, pkg-config, Expat and the FFmpeg development
libraries (avcodec, avutil and swscale). Desktop builds use the development files for
SDL 3.2+ and wayland-client 1.21+. The core package has no window dependencies.
Translated apps use bubblewrap with user namespaces, unzip,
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
