#!/usr/bin/env bash
# 빠른 빌드(Gradle 없이): JDK 25와 컴파일용 jar 폴더를 받아 build/Traces-<버전>.jar 를 만든다.
#   JDK=<jdk25/bin> LIBS=<paper-api 등 jar 폴더> ./build.sh
set -euo pipefail
cd "$(dirname "$0")"
VERSION=$(grep '^version:' src/main/resources/plugin.yml | awk '{print $2}')
CP=$(ls "$LIBS"/*.jar | sed 's#^/c/#C:/#' | paste -sd';')
rm -rf build/classes && mkdir -p build/classes
"$JDK/javac" --release 25 -encoding UTF-8 -Xlint:all,-processing,-classfile -cp "$CP" -d build/classes $(find src/main/java -name '*.java')
cp src/main/resources/*.yml build/classes/
rm -f build/Traces-*.jar
"$JDK/jar" --create --file "build/Traces-$VERSION.jar" -C build/classes .
echo "build/Traces-$VERSION.jar"
