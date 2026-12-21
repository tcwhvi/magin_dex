#!/bin/sh
# Builds com.magicdex.MouseReader into app/src/main/assets/magicdex-mouse.jar.
# Needs JDK (javac/jar) and the Android SDK (d8).
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_SDK_ROOT:-E:/devtools/android-sdk}"
D8="$SDK/build-tools/34.0.0/d8.bat"
rm -rf build/classes build/dex
mkdir -p build/classes build/dex
javac --release 8 -d build/classes com/magicdex/MouseReader.java
cmd //c "$(cygpath -w "$D8") --output $(cygpath -w build/dex) $(cygpath -w build/classes)\\com\\magicdex\\*.class" >/dev/null
cd build/dex
jar cf ../magicdex-mouse.jar classes.dex
cp ../magicdex-mouse.jar ../../../app/src/main/assets/magicdex-mouse.jar
echo "built $(ls -la ../../../app/src/main/assets/magicdex-mouse.jar | awk '{print $5}') bytes"
