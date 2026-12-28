#!/bin/bash
# Add one test activity and two LP64 payloads to the same fixture sources.
set -euo pipefail
cd "$(dirname "$0")"
out=${1:?new absolute output directory}
[[ "$out" = /* ]] || exit 2
mkdir "$out"
bt=${BUILD_TOOLS:-$ANDROID_HOME/build-tools/36.0.0}
jarfile=${ANDROID_JAR:-$ANDROID_HOME/platforms/android-36/android.jar}
javac --release 11 -encoding UTF-8 -cp "$jarfile" -d "$out/classes" ../src/*.java ProfileActivity.java
jar cf "$out/classes.jar" -C "$out/classes" .
java -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --min-api 26 --release --lib "$jarfile" --output "$out" "$out/classes.jar"
sed '/<application /a\
    <activity android:name=".ProfileActivity" android:exported="true"/>
' ../AndroidManifest.xml > "$out/AndroidManifest.xml"
"$bt/aapt2" link -o "$out/profile.apk" -I "$jarfile" --manifest "$out/AndroidManifest.xml"
for pair in arm64-v8a:aarch64 x86_64:x86_64; do
  abi=${pair%:*}
  flags=(--target="${pair#*:}-linux-android29" -fPIC -O2 -fno-builtin -fno-stack-protector)
  clang "${flags[@]}" -c bench.c -o "$out/$abi.o"
  clang "${flags[@]}" -x c -c /dev/null -o "$out/empty.o"
  mkdir -p "$out/lib/$abi"
  # Link-only SONAMEs. At runtime Android imports must resolve via the engine.
  deps=()
  for name in c m z dl EGL GLESv2; do
    ld.lld -shared -soname "lib$name.so" -o "$out/lib$name.so" "$out/empty.o"
    deps+=("$out/lib$name.so")
  done
  ld.lld -shared -z max-page-size=16384 -soname libadapterbench.so -o "$out/lib/$abi/libadapterbench.so" \
    "$out/$abi.o" --no-as-needed "${deps[@]}"
done
python3 - "$out" <<'PY'
from pathlib import Path
import sys, zipfile
root = Path(sys.argv[1])
with zipfile.ZipFile(root/'profile.apk','a') as out, zipfile.ZipFile('../dual.apk') as base:
    for name in base.namelist():
        if name.startswith('lib/'):
            out.writestr(name,base.read(name))
    for path in [root/'classes.dex', *root.glob('lib/*/*.so')]:
        out.write(path,path.relative_to(root))
PY
