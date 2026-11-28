#!/bin/bash
set -e

export TZ=UTC
export LC_ALL=C
export JAVA_TOOL_OPTIONS="-Duser.timezone=UTC"

KEYSTORE="${KEYSTORE:-nullack.keystore}"

rm -rf build nullack.apk nullack.apk.idsig
mkdir -p build/classes build/dex build/repack

aapt2 compile --dir res -o build/res.zip
aapt2 link -I libs/android.jar \
    --manifest AndroidManifest.xml \
    -A assets \
    -o build/unsigned.apk \
    build/res.zip

javac -g:none -source 11 -target 11 \
    -cp libs/android.jar:libs/api-82.jar \
    -d build/classes \
    $(find src -name '*.java')

d8 --release --min-api 26 \
    --lib libs/android.jar \
    --classpath libs/api-82.jar \
    --output build/dex \
    $(find build/classes -name '*.class')

unzip -q build/unsigned.apk -d build/repack
cp build/dex/classes.dex build/repack/classes.dex
find build/repack -exec touch -t 200001010000 {} +
(cd build/repack && find . -type f | LC_ALL=C sort | zip -0 -X -q ../repacked.apk -@)

zipalign -f 4 build/repacked.apk build/aligned.apk
apksigner sign \
    --ks "$KEYSTORE" \
    --v1-signing-enabled false \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --v4-signing-enabled false \
    --out nullack.apk \
    build/aligned.apk
