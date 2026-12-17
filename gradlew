#!/bin/sh
set -eu
APP_HOME=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
CLASSPATH="$APP_HOME/gradle/wrapper/gradle-wrapper.jar"

if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVACMD="$JAVA_HOME/bin/java"
elif [ -x "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java" ]; then
    JAVACMD="/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java"
elif [ -x "/Applications/Unity/Hub/Editor/6000.0.66f2/PlaybackEngines/AndroidPlayer/OpenJDK/bin/java" ]; then
    JAVACMD="/Applications/Unity/Hub/Editor/6000.0.66f2/PlaybackEngines/AndroidPlayer/OpenJDK/bin/java"
elif command -v java >/dev/null 2>&1; then
    JAVACMD=$(command -v java)
else
    echo "Java 17+ not found. Install Android Studio or set JAVA_HOME." >&2
    exit 1
fi

exec "$JAVACMD" -classpath "$CLASSPATH" org.gradle.wrapper.GradleWrapperMain "$@"
