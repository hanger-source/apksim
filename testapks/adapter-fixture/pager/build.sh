#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
out=${1:?absolute path to a new output directory}
[[ "$out" == /* ]] || exit 2
sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
bt=${BUILD_TOOLS:-$sdk/build-tools/36.0.0}
android=${ANDROID_JAR:-$sdk/platforms/android-36/android.jar}
mkdir "$out"
mkdir "$out"/{classes,lib,src}
while read -r sha path; do
    file="$out/${path##*/}"
    curl -fsSL --max-time 45 "https://dl.google.com/dl/android/maven2/androidx/$path" -o "$file"
    echo "$sha  $file" | shasum -a 256 -c -
    name=$(basename "$file" .aar)
    if [[ "$file" == *.jar ]]; then
        cp "$file" "$out/lib/"
    else
        unzip -q "$file" -d "$out/$name"
        cp "$out/$name/classes.jar" "$out/lib/$name.jar"
        if [[ -d "$out/$name/res" ]]; then
            "$bt/aapt2" compile --dir "$out/$name/res" -o "$out/$name.zip"
        fi
    fi
done < dependencies.sha256
"$bt/aapt2" link -o "$out/pager.apk" -I "$android" --manifest AndroidManifest.xml \
    --java "$out/src" --extra-packages androidx.core:androidx.viewpager2:androidx.recyclerview:androidx.lifecycle "$out"/*.zip
javac --release 11 -cp "$android:$out/lib/*" -d "$out/classes" PagerActivity.java "$out"/src/{androidx/*,dev/apksim/pagerfixture}/R.java
jar cf "$out/app.jar" -C "$out/classes" .
java -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 31 --lib "$android" \
    --output "$out" "$out/app.jar" "$out"/lib/*.jar
(cd "$out" && zip -q -X pager.apk classes.dex)
