#!/bin/bash
# Build with JDK 17 + Android SDK 34 (aapt2/javac/d8, no Gradle).
# Set JAVA_HOME and ANDROID_HOME, or drop a local toolchain/ directory
# with jdk-17* and android-sdk/ next to this script.
set -e
cd "$(dirname "$0")"
if [ -z "$JAVA_HOME" ]; then
  for d in toolchain/jdk-17*; do [ -d "$d" ] && JAVA_HOME=$PWD/$d; done
fi
export JAVA_HOME
export PATH=$JAVA_HOME/bin:$PATH
SDK=${ANDROID_HOME:-$PWD/toolchain/android-sdk}
BT=$(ls -d $SDK/build-tools/* | tail -1)
AJAR=$SDK/platforms/android-34/android.jar
PASS=${KEYSTORE_PASS:-change-me}
rm -rf build && mkdir -p build/gen build/classes build/dex
$BT/aapt2 compile --dir app/res -o build/res.zip
$BT/aapt2 link -o build/unsigned.apk -I $AJAR --manifest app/AndroidManifest.xml \
  --java build/gen --min-sdk-version 26 --target-sdk-version 34 build/res.zip
javac -encoding UTF-8 -source 17 -target 17 -cp $AJAR -d build/classes $(find app/src build/gen -name "*.java")
$BT/d8 --lib $AJAR --min-api 26 --output build/dex $(find build/classes -name "*.class")
cd build && cp dex/classes.dex . && zip -q unsigned.apk classes.dex && cd ..
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -alias laobing -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass "$PASS" -keypass "$PASS" -dname "CN=Laobing" 2>/dev/null
fi
$BT/zipalign -f 4 build/unsigned.apk build/aligned.apk
$BT/apksigner sign --ks debug.keystore --ks-pass pass:"$PASS" --key-pass pass:"$PASS" \
  --out laobing-phone.apk build/aligned.apk
$BT/apksigner verify laobing-phone.apk && echo "SIGN OK"
$BT/aapt2 dump badging laobing-phone.apk | head -3
ls -lh laobing-phone.apk
