#!/bin/bash
# Materialize Android resources that a translated library opens by absolute path.
# The same tree is mounted under /system by the server or the desktop launcher.
set -euo pipefail
system=${1:?bridge system directory}
runtime=${2:?engine runtime directory}
zones="$system/etc/tz/versioned/10/icu"
certs="$system/etc/security/cacerts"
mkdir -p "$system/etc/icu" "$zones" "$certs"
ln -sfn arm64/libicuuc.so "$system/lib64/libicuuc.so"
ln -sfn arm64/libicui18n.so "$system/lib64/libicui18n.so"
# /system is a mount root in the guest. A relative symlink traversing its
# parent resolves differently there. Both paths belong to the same release.
cp -alf "$runtime/icu/icudt.dat" "$system/etc/icu/icudt78l.dat"
cp -alf "$runtime/fonts" "$system/"
ln -sfn /system/fonts/fonts.xml "$system/etc/fonts.xml"
(
  cd "$zones"
  unzip -oqj "$runtime/android-all-flat.jar" \
    'android/icu/impl/data/icudata/metaZones.res' 'android/icu/impl/data/icudata/timezoneTypes.res' \
    'android/icu/impl/data/icudata/windowsZones.res' 'android/icu/impl/data/icudata/zoneinfo64.res'
  for zone in *.res; do icupkg -tl "$zone"; done
)
(
  cd "$certs"
  keytool -list -rfc -cacerts </dev/null | awk '
    /^-----BEGIN CERTIFICATE-----/ { path=sprintf("root-%04d.pem", ++n) }
    path { print > path }
    /^-----END CERTIFICATE-----/ { close(path); path="" }
    END { if (!n || path) exit 1 }'
  openssl rehash -old .
)
