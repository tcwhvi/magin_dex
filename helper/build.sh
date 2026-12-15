#!/bin/sh
# Builds tf.Helper into app/src/main/assets/magicdex-helper.jar.
# Needs JDK (javac) and the Android SDK (android.jar + d8).
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_SDK_ROOT:-E:/devtools/android-sdk}"
AJAR="$SDK/platforms/android-34/android.jar"
D8="$SDK/build-tools/34.0.0/d8.bat"
rm -rf build/classes build/dex
mkdir -p build/classes build/dex
javac --release 11 -nowarn -cp "$AJAR" -d build/classes tf/Helper.java
cmd //c "$(cygpath -w "$D8") --release --lib $(cygpath -w "$AJAR") --output $(cygpath -w build/dex) $(cygpath -w build/classes)\\tf\\*.class" >/dev/null
cd build/dex
jar cf ../magicdex-helper.jar classes.dex
cp ../magicdex-helper.jar ../../../app/src/main/assets/magicdex-helper.jar
echo "built $(ls -la ../../../app/src/main/assets/magicdex-helper.jar | awk '{print $5}') bytes"
