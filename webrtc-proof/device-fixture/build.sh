#!/bin/sh
set -eu
: "${ANDROID_HOME:=$HOME/Library/Android/sdk}"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK 17 or newer}"
fixture=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
work=$1
build_tools=${ANDROID_BUILD_TOOLS:-$ANDROID_HOME/build-tools/35.0.0}
android_jar=${ANDROID_JAR:-$ANDROID_HOME/platforms/android-36/android.jar}
mkdir -p "$work/classes" "$work/dex"
"$JAVA_HOME/bin/javac" --release 8 -classpath "$android_jar" -d "$work/classes" "$fixture/ClipboardReceiver.java" "$fixture/WindowProbe.java"
"$build_tools/d8" --lib "$android_jar" --min-api 33 --output "$work/dex" "$work/classes/org/tether/test/clipboard/ClipboardReceiver.class" "$work/classes/org/tether/test/clipboard/WindowProbe.class"
"$build_tools/aapt2" link -I "$android_jar" --manifest "$fixture/AndroidManifest.xml" -o "$work/unsigned.apk"
(cd "$work/dex" && zip -q "$work/unsigned.apk" classes.dex)
"$build_tools/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
"$JAVA_HOME/bin/keytool" -genkeypair -keystore "$work/test.p12" -storepass android -keypass android -alias isolated-test -keyalg RSA -validity 1 -dname 'CN=Ephemeral test' >/dev/null 2>&1
"$build_tools/apksigner" sign --ks "$work/test.p12" --ks-pass pass:android --out "$work/receiver.apk" "$work/aligned.apk"
