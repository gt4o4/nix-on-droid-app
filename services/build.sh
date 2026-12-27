#!/usr/bin/env bash
# Builds the split by hand. It is a manifest, three classes, two XML files and one program, and
# Gradle's dynamic-feature plugin would copy its components into the app's own manifest as well.
#
# usage: build.sh OUT.apk
# with BUILD_TOOLS (the directory of aapt2), ANDROID_JAR, NDK (its directory), VERSION_CODE and
# VERSION_NAME (the app's), MIN_SDK and TARGET_SDK in the environment; PACKAGE renames the
# package, for tests.
set -euo pipefail

src=$(cd "$(dirname "$0")" && pwd)
out=$1

# On the phone aapt and aapt2 are Android's own binaries: they see the file system as the kernel
# does, without the store, so they get the directory we stand in and names inside it.
rm -rf services-build
mkdir services-build
cd services-build
cp -r "$src/res" "$src/java" "$src/native" "$src/AndroidManifest.xml" .
cp "$ANDROID_JAR" android.jar
chmod -R u+w .

"$BUILD_TOOLS/aapt2" compile --dir res -o res.zip
"$BUILD_TOOLS/aapt2" link -o split.apk --manifest AndroidManifest.xml -I android.jar \
  --package-id 0x7e --allow-reserved-package-id \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" \
  ${PACKAGE:+--rename-manifest-package "$PACKAGE"} \
  res.zip

mkdir classes
find java -name '*.java' > sources
javac -nowarn --release 8 -cp android.jar -d classes @sources
find classes -name '*.class' > compiled
java -cp "$BUILD_TOOLS/lib/d8.jar" com.android.tools.r8.D8 --release --min-api "$MIN_SDK" \
  --lib android.jar --output . @compiled
"$BUILD_TOOLS/aapt" add split.apk classes.dex > /dev/null

# The far end of dhz is a program, which the owner of an Android user runs (native/dhz-host.c).
# Android unpacks what is called lib*.so from every part of an app to where the app is installed,
# and from there another app may run it. The number is the protocol that it speaks with dhz,
# which looks for it by this name. The NDK calls its tools linux-x86_64 on a phone as well.
mkdir -p lib/arm64-v8a
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/clang" --target="aarch64-linux-android$MIN_SDK" \
  -O2 -s -Wall -Wextra -o lib/arm64-v8a/libdhz-host-1.so native/dhz-host.c
"$BUILD_TOOLS/aapt" add split.apk lib/arm64-v8a/libdhz-host-1.so > /dev/null

cd ..
cp services-build/split.apk "$out"
rm -rf services-build
