#!/bin/bash
# Build Bunq (balances and transactions via our own repunkt-bunq server) without Gradle:
# aapt2 -> javac -> d8 -> zipalign -> apksigner. Output: build/bunq.apk.
set -euo pipefail
K="$(cd "$(dirname "$0")" && pwd)"
. "$K/../tools/build-lib.sh"   # SDK, lambda stub, signing key
cd "$K"
rm -rf build && mkdir -p build/res build/classes build/dex build/gen
OUT=build/bunq.apk
$BT/aapt2 compile --dir res -o build/res/
$BT/aapt2 link -o build/base.apk -I "$JAR" --manifest AndroidManifest.xml --java build/gen build/res/*.flat
javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -bootclasspath "$LAMBDA:$JAR" \
  -d build/classes $(find src build/gen ../ui -name "*.java")
$BT/d8 --min-api 26 --output build/dex $(find build/classes -name '*.class') --lib "$JAR"
cp build/base.apk build/unaligned.apk
(cd build/dex && zip -q ../unaligned.apk classes.dex)
$BT/zipalign -f -p 4 build/unaligned.apk build/aligned.apk
$BT/apksigner sign --ks "$KS" --ks-key-alias "$KA" --ks-pass "pass:$KP" --key-pass "pass:$KP" --out "$OUT" build/aligned.apk
echo "OK $OUT"
