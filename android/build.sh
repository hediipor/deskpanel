#!/bin/sh
# Builds deskpanel.apk. On Debian: sudo apt install default-jdk android-sdk-platform-23 aapt apksigner dalvik-exchange zipalign
set -eu
cd "$(dirname "$0")"
jar=/usr/lib/android-sdk/platforms/android-23/android.jar
rm -rf build && mkdir -p build/gen build/classes
aapt package -f -m -J build/gen -M AndroidManifest.xml -S res -I "$jar" -F build/raw.apk
javac -nowarn -source 8 -target 8 -bootclasspath "$jar" -d build/classes build/gen/local/deskpanel/R.java src/local/deskpanel/*.java
dalvik-exchange --dex --min-sdk-version=21 --output=build/classes.dex build/classes
(cd build && aapt add raw.apk classes.dex >/dev/null)
zipalign -f 4 build/raw.apk build/aligned.apk
# Android only updates an app signed with the same key, so keep signing.jks
[ -f signing.jks ] || keytool -genkeypair -keystore signing.jks -storepass deskpanel -alias deskpanel \
  -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=DeskPanel"
apksigner sign --ks signing.jks --ks-pass pass:deskpanel --min-sdk-version 21 --out deskpanel.apk build/aligned.apk
rm -rf build deskpanel.apk.idsig
echo "Built $(pwd)/deskpanel.apk"
