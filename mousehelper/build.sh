#!/bin/sh
# Delegates to the cross-platform Gradle task :app:buildShellHelpers.
set -e
cd "$(dirname "$0")/.."
if [ -x "./gradlew" ]; then
  ./gradlew :app:buildShellHelpers
else
  cmd //c "gradlew.bat :app:buildShellHelpers"
fi
