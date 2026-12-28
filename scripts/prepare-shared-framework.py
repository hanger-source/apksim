"""Prepare the immutable framework in a fresh, installed embedded runtime on macOS.

Run at its final location before activating any clients. The reader fixture in
this repository exercises framework classes without launching a user's APK.
"""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile


FIXTURE = Path(__file__).resolve().parents[1] / "testapks/reader-fixture/reader-fixture.apk"
NAME = re.compile(r"[a-zA-Z0-9_-]+")
ARTIFACT = re.compile(r"cp-[0-9a-f]+\.idx|fontmap-[0-9a-f]+\.bin|resources-[0-9a-f]+-[0-9]+\.arsc")


def launch(root, scratch, label, *options, group=None):
    work = root / "work"
    env = {k: os.environ[k] for k in ("HOME", "PATH", "TMPDIR", "LANG") if k in os.environ}
    env.update(LC_ALL="C", APKSIM_HOME=str(scratch), APKSIM_JAVA=str(work / "jre/bin/java"),
               APKSIM_NO_TRAIN="1", APKSIM_NO_PIN="1", APKSIM_NO_DEFAULTS="1", APKSIM_STANDBY="0")

    print(f"Framework {label}", flush=True)
    args = [root / "apksim", "--headless", "--no-network", "--no-autofill", "--camera", "off",
            "--mic", "off", "--exit-after-first-frame"]
    for opt in options:
        args.extend(("--jvm", opt))
    log = scratch / (label + ".log")
    variables = env if group is None else dict(env, APKSIM_SDK_LIBS=group)
    with log.open("xb") as out:
        subprocess.run([*args, FIXTURE], env=variables, cwd=root, check=True, stdout=out, stderr=out)
    return log.read_text(errors="replace")


def train(root, states, scratch):
    work = root / "work"
    for item in ("apksim", "work/release", "work/apksim.jar", "work/runtime/android-all-flat.jar", "work/jre/bin/java"):
        if not (root / item).is_file():
            raise ValueError(f"Missing embedded runtime file {item}")
    if any((work / f).exists() for f in ("cache", "tmp", "framework", "framework.jsa", "framework.aot", "sdk-states")):
        raise ValueError("Expected a fresh, data-free embedded runtime in its final directory")
    if any(p.is_symlink() or p.suffix == ".apk" for p in root.rglob("*")):
        raise ValueError("The shared runtime must contain only its own files and no APKs")
    groups = sorted(p.name for p in (work / "optional").glob("*"))
    if not states or len(set(states)) != len(states) or not all(NAME.fullmatch(n) for n in [*states, *groups]):
        raise ValueError("Invalid SDK state or library group")
    for group in groups:
        if not any((work / "optional" / group).glob("*.jar")):
            raise ValueError(f"Missing platform jars in {group}")
    # Keep the class path identical to a cold SDK launch. Only platform jars
    # are present at record time. Optional jars are a suffix at run time.
    config = "-XX:AOTConfiguration=" + str(scratch / "framework.aotconf")
    archive = scratch / "framework.aot"
    plain = "-Dapksim.mappedClassPath=false"
    launch(root, scratch, "prewarm", plain, "-XX:TieredStopAtLevel=1")
    launch(root, scratch, "record", plain, "-XX:TieredStopAtLevel=1", "-XX:AOTMode=record", config)
    launch(root, scratch, "create", plain, "-XX:AOTMode=create", config, "-XX:AOTCache=" + str(archive),
           "-XX:SharedBaseAddress=0x100000000000")
    shutil.copy2(archive, work / "framework.aot")
    for i, group in enumerate([None, *groups]):
        launch(root, scratch, f"index-{i}", group=group)
    files = list((scratch / "cache/framework").iterdir())
    image = work / "framework"
    image.mkdir()
    for path in files:
        if path.is_symlink() or not path.is_file() or not ARTIFACT.fullmatch(path.name):
            raise ValueError(f"Unexpected framework artifact {path.name}")
        shutil.copy2(path, image / path.name)
    for pat in ("cp-*.idx", "fontmap-*.bin", "resources-*.arsc"):
        if not any(image.glob(pat)):
            raise RuntimeError(f"Missing {pat}")
    verify_and_seal(root, groups, states, scratch)


def verify_and_seal(root, groups, states, scratch):
    work = root / "work"
    image = work / "framework"
    for i, group in enumerate([None, *groups]):
        # JVM class logging can otherwise split a framework diagnostic mid-line.
        classes = scratch / f"classes-{i}.log"
        log = launch(root, scratch, f"verify-{i}", f"-Xlog:class+load=info:file={classes}",
                     "-Dapksim.timing=verbose", group=group)
        loaded = classes.read_text(errors="replace")
        for name in ("android.view.View", "android.app.Activity"):
            if f"] {name} source: shared objects file" not in loaded:
                raise RuntimeError(f"Missing archived class {name} in {group or 'default'}")
        if f"mapped from {image}/resources-" not in log or "[apksim] first-frame" not in log:
            raise RuntimeError(f"Missing shared Android resource mapping or frame in {group or 'default'}")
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
    parser.add_argument("--state", action="append", required=True, help="SDK folder name under ~/Library/Application Support")
    args = parser.parse_args()
    os.umask(0o077)
    root = args.runtime.resolve(strict=True)
    scratch = Path(tempfile.mkdtemp(prefix="apksim-framework-"))
    try:
        train(root, args.state, scratch)
    except BaseException:
        print(f"Framework build logs: {scratch}", flush=True)
        raise
    subprocess.run(["/usr/bin/trash", scratch], check=True)
    print(f"Prepared {root}")


if __name__ == "__main__":
    main()
