"""Prepare the immutable framework in a fresh, installed embedded runtime.

Run at its final location before activating any clients. The reader fixture in
this repository exercises framework classes without launching a user's APK.
"""
import argparse
from functools import partial
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile


FIXTURE = Path(__file__).resolve().parents[1] / "testapks/reader-fixture/reader-fixture.apk"
NAME = re.compile(r"[a-zA-Z0-9_-]+")
ARTIFACT = re.compile(r"cp-[0-9a-f]+\.idx|fontmap-[0-9a-f]+\.bin|resources-[0-9a-f]+-[0-9]+\.arsc")


def launch(root, scratch, label, *options, group=None, openjfx=None):
    work = root / "work"
    env = {k: os.environ[k] for k in ("HOME", "PATH", "TMPDIR", "LANG") if k in os.environ}
    env.update(LC_ALL="C", APKSIM_HOME=str(scratch),
               APKSIM_NO_TRAIN="1", APKSIM_NO_PIN="1", APKSIM_NO_DEFAULTS="1", APKSIM_STANDBY="0")

    print(f"Framework {label}", flush=True)
    args = [root / "apksim", "--headless", "--no-autofill", "--camera", "off",
            "--mic", "off", "--exit-after-first-frame"]
    if openjfx is None:
        env["APKSIM_JAVA"] = str(work / "jre/bin/java")
        args.append("--no-network")
    else:
        env.update(APKSIM_JAVA=os.environ["APKSIM_JAVA"], APKSIM_OPENJFX=str(openjfx),
                   APKSIM_NO_CORE="1", EGL_PLATFORM="surfaceless")
    for opt in options:
        args.extend(("--jvm", opt))
    log = scratch / (label + ".log")
    variables = env if group is None else dict(env, APKSIM_SDK_LIBS=group)
    with log.open("xb") as out:
        subprocess.run([*args, FIXTURE], env=variables, cwd=root, check=True, stdout=out, stderr=out)
    return log.read_text(errors="replace")


def train(root, states, scratch, openjfx):
    work = root / "work"
    run = partial(launch, root, scratch, openjfx=openjfx)
    required = ["apksim", "work/apksim.jar", "work/runtime/android-all-flat.jar"]
    if states:
        required.extend(["work/release", "work/jre/bin/java"])
    for item in required:
        if not (root / item).is_file():
            raise ValueError(f"Missing embedded runtime file {item}")
    if any((work / f).exists() for f in ("cache", "tmp", "framework", "framework.jsa", "framework.aot",
                                        "javafx-modules", "sdk-states")):
        raise ValueError("Expected a fresh, data-free embedded runtime in its final directory")
    if any(p.is_symlink() or p.suffix == ".apk" for p in root.rglob("*")):
        raise ValueError("The shared runtime must contain only its own files and no APKs")
    groups = sorted(p.name for p in (work / "optional").glob("*"))
    if len(set(states)) != len(states) or not all(NAME.fullmatch(n) for n in [*states, *groups]):
        raise ValueError("Invalid SDK state or library group")
    for group in groups:
        if not any((work / "optional" / group).glob("*.jar")):
            raise ValueError(f"Missing platform jars in {group}")
    try:
        if openjfx is not None:
            assemble_modules(work, openjfx, scratch)
        train_archive(work, scratch, run)
        build_image(work, groups, scratch, run)
        verify_and_seal(root, groups, states, scratch, run)
    except BaseException:
        if openjfx is not None:
            for name in ("framework", "framework.aot", "javafx-modules"):
                if (work / name).exists():
                    (work / name).rename(scratch / ("failed-" + name))
        raise


def assemble_modules(work, openjfx, scratch):
    # OpenJFX's Linux loader looks next to the graphics module first. Install
    # the native libraries together there, so a WebView maps the same WebKit
    # file in every process without extracting or hashing it in each user home.
    jar = Path(os.environ["APKSIM_JAVA"]).with_name("jar")
    modules = scratch / "javafx-modules"
    modules.mkdir()
    for name, patch in (("graphics", "glass"), ("web", "web"), ("media", None)):
        (upstream,) = openjfx.glob(f"javafx-{name}-*-linux*.jar")
        classes = scratch / name
        classes.mkdir()
        subprocess.run([jar, "--extract", "--file", upstream, "--dir", classes], check=True)
        for lib in classes.glob("lib*.so"):
            lib.chmod(0o444)
            lib.rename(modules / lib.name)
        if patch:
            subprocess.run([jar, "--extract", "--file", work / f"javafx-{patch}.jar",
                            "--dir", classes, "com", "javafx"], check=True)
        # Rebuild ModulePackages with the added Glass platform classes.
        module = modules / upstream.name
        subprocess.run([jar, "--create", "--file", module, "--no-manifest", "-C", classes, "."], check=True)
        module.chmod(0o444)
    modules.rename(work / "javafx-modules")


def train_archive(work, scratch, run):
    # Keep the class path identical to a cold SDK launch. Only platform jars
    # are present at record time. Optional jars are a suffix at run time.
    config = "-XX:AOTConfiguration=" + str(scratch / "framework.aotconf")
    archive = scratch / "framework.aot"
    plain = "-Dapksim.mappedClassPath=false"
    run("prewarm", plain, "-XX:TieredStopAtLevel=1")
    run("record", plain, "-XX:TieredStopAtLevel=1", "-XX:AOTMode=record", config)
    run("create", plain, "-XX:AOTMode=create", config, "-XX:AOTCache=" + str(archive),
        "-XX:SharedBaseAddress=0x100000000000")
    shutil.move(archive, work / "framework.aot")


def build_image(work, groups, scratch, run):
    for i, group in enumerate([None, *groups]):
        run(f"index-{i}", group=group)
    image = scratch / "cache/framework"
    for path in image.iterdir():
        if path.is_symlink() or not path.is_file() or not ARTIFACT.fullmatch(path.name):
            raise ValueError(f"Unexpected framework artifact {path.name}")
    for pat in ("cp-*.idx", "fontmap-*.bin", "resources-*.arsc"):
        if not any(image.glob(pat)):
            raise RuntimeError(f"Missing {pat}")
    shutil.move(image, work / "framework")


def verify_and_seal(root, groups, states, scratch, run):
    work = root / "work"
    image = work / "framework"
    for i, group in enumerate([None, *groups]):
        # JVM class logging can otherwise split a framework diagnostic mid-line.
        classes = scratch / f"classes-{i}.log"
        log = run(f"verify-{i}", f"-Xlog:class+load=info:file={classes}",
                  "-Dapksim.timing=verbose", group=group)
        loaded = classes.read_text(errors="replace")
        for name in ("android.view.View", "android.app.Activity"):
            if f"] {name} source: shared objects file" not in loaded:
                raise RuntimeError(f"Missing archived class {name} in {group or 'default'}")
        if f"mapped from {image}/resources-" not in log or "[apksim] first-frame" not in log:
            raise RuntimeError(f"Missing shared Android resource mapping or frame in {group or 'default'}")
    if not states:
        (work / "framework.aot").chmod(0o444)
        for path in image.iterdir():
            path.chmod(0o444)
        image.chmod(0o555)
        return
    # Install the peer restrictions only after training. No instance may
    # generate shared artifacts or replace files in other SDKs' data roots.
    (work / "sdk-states").write_text("".join(name + "\n" for name in sorted(states)))
    for directory, _, files in os.walk(root, topdown=False):
        for name in files:
            p = Path(directory) / name
            p.chmod(0o500 if p.stat().st_mode & 0o111 else 0o400)
        Path(directory).chmod(0o500)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runtime", type=Path)
    layout = parser.add_mutually_exclusive_group(required=True)
    layout.add_argument("--state", action="append", default=[], help="SDK folder name under ~/Library/Application Support")
    layout.add_argument("--openjfx", type=Path, help="Upstream JavaFX module directory with an external APKSIM_JAVA")
    args = parser.parse_args()
    if (sys.platform == "darwin") != bool(args.state):
        parser.error("Use --state for the embedded Mac SDK and --openjfx for the Linux SDK")
    os.umask(0o077)
    root = args.runtime.resolve(strict=True)
    scratch = Path(tempfile.mkdtemp(prefix="apksim-framework-", dir=root.parent if sys.platform == "linux" else None))
    try:
        train(root, args.state, scratch, args.openjfx)
    except BaseException:
        print(f"Framework build logs: {scratch}", flush=True)
        raise
    subprocess.run((["/usr/bin/trash"] if sys.platform == "darwin" else ["gio", "trash"]) + [scratch], check=True)
    print(f"Prepared {root}")


if __name__ == "__main__":
    main()
