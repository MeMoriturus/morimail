#!/bin/bash
# MoriMail build: aapt2 + javac + d8, no Gradle.
# Works on Ubuntu/Debian (and other Linux) with JDK 17+ and an Android SDK
# that has one platform (android.jar) and one build-tools release.
#
#   ./build.sh              -> unsigned APK in dist/ (sign it yourself)
#   ./build.sh --release    -> signed APK; needs KEYSTORE_PASS in the
#                              environment and a keystore at
#                              ${KEYSTORE_PATH:-keystore.jks} (never committed)
set -e
cd "$(dirname "$0")"

# ---------- find the JDK ----------
if [ -z "$JAVA_HOME" ] || [ ! -x "$JAVA_HOME/bin/javac" ]; then
  for d in /usr/lib/jvm/java-17-openjdk-* /usr/lib/jvm/java-21-openjdk-* \
           /usr/lib/jvm/default-java "$HOME/workspace/tools/jdk17"; do
    if [ -x "$d/bin/javac" ]; then JAVA_HOME="$d"; break; fi
  done
fi
if { [ -z "$JAVA_HOME" ] || [ ! -x "$JAVA_HOME/bin/javac" ]; } && command -v javac >/dev/null; then
  JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
fi
if [ ! -x "$JAVA_HOME/bin/javac" ]; then
  echo "JDK 17+ not found. On Ubuntu/Debian:"
  echo "  sudo apt update && sudo apt install -y openjdk-17-jdk-headless"
  echo "  (or default-jdk-headless; JDK 21 works too)"
  exit 1
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

# ---------- find the Android SDK ----------
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-${ANDROID_SDK:-}}}"
if [ -z "$SDK" ]; then
  for d in "$HOME/Android/Sdk" /opt/android-sdk "$HOME/workspace/tools/android-sdk"; do
    if [ -d "$d/build-tools" ]; then SDK="$d"; break; fi
  done
fi
if [ -z "$SDK" ] || [ ! -d "$SDK/build-tools" ]; then
  echo "Android SDK not found. Install the command-line tools, e.g.:"
  echo "  mkdir -p ~/Android/Sdk/cmdline-tools"
  echo "  wget https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
  echo "  unzip commandlinetools-linux-11076708_latest.zip -d ~/Android/Sdk/cmdline-tools"
  echo "  mv ~/Android/Sdk/cmdline-tools/cmdline-tools ~/Android/Sdk/cmdline-tools/latest"
  echo "  yes | ~/Android/Sdk/cmdline-tools/latest/bin/sdkmanager --licenses"
  echo "  ~/Android/Sdk/cmdline-tools/latest/bin/sdkmanager \"platforms;android-34\" \"build-tools;35.0.0\""
  exit 1
fi
BT="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -1)"
BT="${BT%/}"
ANDROID_JAR="$(ls "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1)"
if [ -z "$ANDROID_JAR" ]; then
  echo "No Android platform found under $SDK/platforms. Install one:"
  echo "  $SDK/cmdline-tools/latest/bin/sdkmanager \"platforms;android-34\""
  exit 1
fi
BT_MAJOR="$(basename "$BT" | cut -d. -f1)"
JAVA_MAJOR="$(java -version 2>&1 | head -1 | sed -E 's/.*version "([0-9]+).*/\1/')"
if [ "${JAVA_MAJOR:-0}" -ge 21 ] && [ "${BT_MAJOR:-0}" -lt 35 ]; then
  echo "build-tools $BT_MAJOR is too old for JDK $JAVA_MAJOR (its d8 crashes)."
  echo "Install build-tools 35 or newer, or use JDK 17."
  exit 1
fi
echo "JDK: $JAVA_HOME"
echo "SDK: $SDK (build-tools: $BT)"

# ---------- fetch bundled libraries ----------
# The repository stays text-only: dependency jars are downloaded from
# Maven Central on first build and verified by SHA-256.
mkdir -p libs
fetch_jar() {
  file="$1"; url="$2"; want="$3"
  if [ -f "$file" ]; then
    got="$(sha256sum "$file" | awk '{print $1}')"
    if [ "$got" = "$want" ]; then return; fi
    echo "$file exists but its SHA-256 does not match the pinned value."
    echo "Remove it and re-run to download a clean copy."
    exit 1
  fi
  echo "Downloading $file"
  tmp="$(mktemp)"
  if command -v curl >/dev/null; then
    curl -fsSL -o "$tmp" "$url"
  elif command -v wget >/dev/null; then
    wget -q -O "$tmp" "$url"
  else
    echo "Need curl or wget to download $file"
    rm -f "$tmp"
    exit 1
  fi
  got="$(sha256sum "$tmp" | awk '{print $1}')"
  if [ "$got" != "$want" ]; then
    echo "SHA-256 mismatch for $file; refusing to use it."
    rm -f "$tmp"
    exit 1
  fi
  mv "$tmp" "$file"
}
fetch_jar libs/android-mail.jar \
  https://repo1.maven.org/maven2/com/sun/mail/android-mail/1.6.7/android-mail-1.6.7.jar \
  12c4240aa3a4ccda37c49b4e6b880a797a21e03a4f8c7421a1b51e0db552b79c
fetch_jar libs/android-activation.jar \
  https://repo1.maven.org/maven2/com/sun/mail/android-activation/1.6.7/android-activation-1.6.7.jar \
  285713b2b549f382f26a57919ecddc4c83d9755737969fb7c006c905322bb253
fetch_jar libs/jsoup-1.18.3.jar \
  https://repo1.maven.org/maven2/org/jsoup/jsoup/1.18.3/jsoup-1.18.3.jar \
  5be1ccd3228ae5fd6eed1bd6d827bac2bc65b91c20e9957d16ea65f739f15302

VERSION="$(grep -o 'android:versionName="[^"]*"' app/AndroidManifest.xml | head -1 | cut -d'"' -f2)"
OUT=build
rm -rf $OUT
mkdir -p $OUT/gen $OUT/classes $OUT/dex $OUT/stage dist

echo "== aapt2 compile/link =="
"$BT/aapt2" compile --dir app/res -o $OUT/compiled.zip
"$BT/aapt2" link -o $OUT/base.apk -I "$ANDROID_JAR" --java $OUT/gen \
    --manifest app/AndroidManifest.xml $OUT/compiled.zip

echo "== javac =="
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
    -cp "libs/android-mail.jar:libs/android-activation.jar:libs/jsoup-1.18.3.jar" \
    -d $OUT/classes $(find app/src $OUT/gen -name '*.java')

echo "== d8 =="
jar cf $OUT/classes.jar -C $OUT/classes .
"$BT/d8" --release --lib "$ANDROID_JAR" --output $OUT/dex \
    $OUT/classes.jar libs/android-mail.jar libs/android-activation.jar libs/jsoup-1.18.3.jar

echo "== package =="
cp $OUT/base.apk $OUT/app-unsigned.apk
cd $OUT/stage
for j in ../../libs/android-mail.jar ../../libs/android-activation.jar; do
  unzip -o -q "$j" 'META-INF/mailcap*' 'META-INF/javamail*' -x 'META-INF/*.SF' 'META-INF/*.RSA' 2>/dev/null || true
done
cd ../..
cp $OUT/dex/classes.dex $OUT/stage/classes.dex
cd $OUT/stage
zip -q ../app-unsigned.apk classes.dex META-INF/mailcap* META-INF/javamail* 2>/dev/null || zip -q ../app-unsigned.apk classes.dex
cd ../..
"$BT/zipalign" -f 4 $OUT/app-unsigned.apk $OUT/app-aligned.apk

if [ "$1" = "--release" ]; then
  echo "== sign (release) =="
  KS="${KEYSTORE_PATH:-keystore.jks}"
  if [ -z "$KEYSTORE_PASS" ]; then
    echo "KEYSTORE_PASS is not set. Refusing to sign a release build without it."
    exit 1
  fi
  if [ ! -f "$KS" ]; then
    echo "Keystore $KS not found. Create your own release key first, e.g.:"
    echo "  keytool -genkeypair -keystore keystore.jks -alias morimail -keyalg RSA -keysize 2048 -validity 10000"
    echo "Keep it out of git; losing it means you cannot ship upgrades."
    exit 1
  fi
  "$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KEYSTORE_PASS" --key-pass "pass:$KEYSTORE_PASS" \
      --out "dist/morimail-v$VERSION.apk" $OUT/app-aligned.apk
  "$BT/apksigner" verify --print-certs "dist/morimail-v$VERSION.apk" | head -3
  ls -lh "dist/morimail-v$VERSION.apk"
else
  cp $OUT/app-aligned.apk "dist/morimail-v$VERSION-unsigned.apk"
  echo "Unsigned APK: dist/morimail-v$VERSION-unsigned.apk"
  echo "Sign it with your own key, or run: KEYSTORE_PASS=... ./build.sh --release"
  ls -lh "dist/morimail-v$VERSION-unsigned.apk"
fi
echo "BUILD OK"
