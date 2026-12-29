#!/bin/bash
# Like focus-fixture, unsigned. Use a fresh output directory, never the engine's work/.
set -euo pipefail
cd "$(dirname "$0")"
out=${1:?absolute path to a new output directory}
[[ "$out" == /* ]] || exit 2
sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
bt=${BUILD_TOOLS:-$sdk/build-tools/36.0.0}
android=${ANDROID_JAR:-$sdk/platforms/android-36/android.jar}
mkdir "$out"
mkdir "$out/classes"
src=src
if [[ "${2:-}" == --framework ]]; then src=framework; fi
javac --release 11 -encoding UTF-8 -cp "$android" -d "$out/classes" "$src"/*.java
jar cf "$out/app.jar" -C "$out/classes" .
java -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 26 --lib "$android" --output "$out" "$out/app.jar"
if [[ "$src" == framework ]]; then
    mkdir "$out/assets"
    cp ../composeapp/app/src/main/res/raw/clip.mp4 "$out/assets/"
    cp ../composeapp/app/src/main/assets/media/aac-lc.m4a "$out/assets/"
    "$bt/aapt2" compile --dir framework/res -o "$out/styles.zip"
    "$bt/aapt2" link -o "$out/framework.apk" -I "$android" --manifest framework/AndroidManifest.xml \
        -A "$out/assets" "$out/styles.zip"
    (cd "$out" && zip -q -X framework.apk classes.dex)
    exit
fi
"$bt/aapt2" link -o "$out/base.apk" -I "$android" --manifest AndroidManifest.xml
libs="$PWD/../composeapp/app/src/main/jniLibs"
cd "$out"
# Stable zip times. Include only the fixture libraries, never arbitrary files from jniLibs.
python3 - "$libs" <<'PY'
import sys
from pathlib import Path
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

with ZipFile("base.apk") as base:
    files = {name: base.read(name) for name in base.namelist()}
files["classes.dex"] = Path("classes.dex").read_bytes()
for abi, apk in [("arm64-v8a", "arm.apk"), ("x86_64", "dual.apk")]:
    libs = Path(sys.argv[1]) / abi
    for name in ("depjavaparent", "depjavachild", "depjavagrand", "depjavareg",
                 "depjavareguser", "pagefixture4k", "missingfixture"):
        files[f"lib/{abi}/lib{name}.so"] = (libs / f"lib{name}.so").read_bytes()
    # An ABI-specific name also catches a loader merging the directories.
    files[f"lib/{abi}/libmarker_{abi}.so"] = (libs / "libdepjavaother.so").read_bytes()
    with ZipFile(apk, "w") as out:
        for name, data in files.items():
            out.writestr(ZipInfo(name), data, compress_type=ZIP_DEFLATED)
PY
