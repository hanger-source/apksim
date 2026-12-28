#!/usr/bin/env python3
"""Package a Linux engine for one host CPU, optionally with an ARM64 translation backend."""

import argparse
import sys
import tarfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def require_host_arch(library, arch):
    """A prebuilt host library is either a file or a native member of a JAR."""
    with library.open("rb") as lib:
        header = lib.read(20)
    if header[:6] != b"\x7fELF\x02\x01":
        raise ValueError(f"Expected a little-endian ELF64 library at {library}")
    machine = int.from_bytes(header[18:20], "little")
    actual = {62: "x86_64", 183: "arm64"}.get(machine, f"ELF machine {machine}")
    if actual != arch:
        raise ValueError(f"{library.name} targets {actual}. Supply {arch} libraries for this target.")


def add_runtime(archive, components, jars, arch, *, arm64_bridge=None, openjfx=None, d3d12=None, file_filter=None):
    """Write the engine to a standalone or embedded distribution. No guest data is copied."""
    if arm64_bridge is not None:
        if arch != "x86_64":
            raise ValueError("The ARM64 translation backend requires an x86_64 host")
        for name in ("libberberis_arm64.so", "libdroiduin_arm64_bridge.so"):
            require_host_arch(arm64_bridge / "lib" / name, arch)
    if openjfx is not None:
        (web,) = openjfx.glob("javafx-web-*-linux*.jar")
        with zipfile.ZipFile(web) as module:
            require_host_arch(zipfile.Path(module, "libjfxwebkit.so"), arch)

    def add(path, name):
        archive.add(path, arcname=name, filter=file_filter)

    # The slim class path has no native members. Read the matching upstream
    # framework JAR and extract only the target CPU, regardless of build host.
    runtime = components / "build/work/runtime"
    (framework,) = (runtime / "lib").glob("android-all-instrumented-*.jar")
    machine = {"arm64": "aarch64", "x86_64": "x86_64"}[arch]
    skija = jars / "skija" / ("arm64" if arch == "arm64" else "x64") / "libskija.so"
    require_host_arch(skija, arch)
    add(skija, "engine/work/runtime/libskija.so")
    with zipfile.ZipFile(ROOT / "work/lib" / framework.name) as android:
        member = android.getinfo(f"native/linux/{machine}/libandroid_runtime.so")
        entry = tarfile.TarInfo("engine/work/runtime/libandroid_runtime.so")
        entry.mode = 0o700
        entry.size = member.file_size
        with android.open(member) as lib:
            archive.addfile(entry, lib)

    add(ROOT / "apksim", "engine/apksim")
    # JNI is built against the target system's headers.
    scripts = (ROOT / "docker/scripts.list").read_text().splitlines()
    for name in [*scripts, "jdk.sh", "build-linux-native.sh", "prepare-android.sh", "install-linux.sh"]:
        if name and not name.startswith("#"):
            add(ROOT / "scripts" / name, f"engine/scripts/{name}")
    for pattern in ("native/*.[ch]", "native/linux/*.[ch]"):
        for source in sorted(ROOT.glob(pattern)):
            add(source, f"engine/{source.relative_to(ROOT)}")
    add(jars / "apksim.jar", "engine/work/apksim.jar")
    # FrameworkFlattener generates reflectors and shadow calls from this apksim.jar.
    # A prebuilt component directory can belong to a different engine revision.
    add(jars / "runtime/android-all-flat.jar", "engine/work/runtime/android-all-flat.jar")
    for name in ("fonts", "icu", "hyphen-data"):
        add(runtime / name, f"engine/work/runtime/{name}")
    # The slim framework component can predate the host's Skija dependency.
    for path in sorted((runtime / "lib").iterdir()):
        if not path.name.startswith(("skija-shared-", "types-")):
            add(path, f"engine/work/runtime/lib/{path.name}")
    for prefix in ("skija-shared", "types"):
        (binding,) = (jars / "runtime/lib").glob(f"{prefix}-*.jar")
        add(binding, f"engine/work/runtime/lib/{binding.name}")
    if openjfx is not None:
        add(jars / "javafx-glass.jar", "engine/work/javafx-glass.jar")
        add(jars / "javafx-web.jar", "engine/work/javafx-web.jar")
        add(openjfx, "openjfx")
    if arm64_bridge is not None:
        add(components / "mesa", "mesa")
        add(arm64_bridge, "arm64")
        for name in ("libicui18n.so", "libicuuc.so"):
            add(components / "icu" / name, f"arm64/system/lib64/arm64/{name}")
    if d3d12 is not None:
        # The driver runs in the host process, independently of the APK ABI.
        (gallium,) = d3d12.glob("libgallium-*.so")
        for name in ("libEGL_mesa.so.0", "libGLX_mesa.so.0", "libgbm.so.1", gallium.name,
                     "dri/d3d12_dri.so", "gbm/dri_gbm.so"):
            require_host_arch(d3d12 / name, arch)
        add(d3d12, "engine/work/runtime/graphics/d3d12")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--arch", choices=("x86_64", "arm64"), required=True)
    parser.add_argument("--arm64-bridge", type=Path, metavar="DIR", help="complete bridge component for this Linux target")
    parser.add_argument("--openjfx", type=Path, help="include the matching Linux WebView modules")
    parser.add_argument("--d3d12", type=Path, metavar="DIR", help="Mesa D3D12 component for this Linux target")
    parser.add_argument("--components", type=Path, default=ROOT / "work/linux-guest")
    parser.add_argument("--jars", type=Path, default=ROOT / "work")
    args = parser.parse_args()
    if sys.stdout.isatty():
        parser.error("redirect the tar stream to a file or an extractor")
    try:
        with tarfile.open(fileobj=sys.stdout.buffer, mode="w|", dereference=True) as archive:
            add_runtime(archive, args.components, args.jars, args.arch,
                        arm64_bridge=args.arm64_bridge, openjfx=args.openjfx, d3d12=args.d3d12)
    except (FileNotFoundError, KeyError, ValueError) as exc:
        parser.error(str(exc))
