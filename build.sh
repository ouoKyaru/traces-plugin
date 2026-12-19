#!/usr/bin/env bash
# 빌드: JDK 25와 컴파일용 jar 폴더(paper-api, adventure 등)를 주면 build/ 에 올릴 파일 세 개를 만든다.
#   JDK=<jdk25/bin> LIBS=<jar 폴더> ./build.sh
#   build/Traces.jar      — 서버에 까는 기본 파일(모듈이 함께 들어 있음)
#   build/traces.module   — 기능 모듈(서버가 켜진 채로 갈아 끼움)
#   build/manifest.json   — boot = 기본 파일 약속 판(TracesBoot.BOOT_API)
# 릴리스에는 Traces.jar를 맨 먼저 올린다(1.2.0 서버의 예전 업데이트 기능이 첫 .jar를 받음).
set -euo pipefail
cd "$(dirname "$0")"
VERSION=$(grep '^version:' src/boot/resources/plugin.yml | awk '{print $2}')
MODV=$(grep '^version:' src/main/resources/module.yml | awk '{print $2}')
[ "$VERSION" = "$MODV" ] || { echo "plugin.yml($VERSION)과 module.yml($MODV) 버전이 다릅니다"; exit 1; }
BOOT_API=$(grep -o 'BOOT_API = [0-9]*' src/boot/java/kr/traces/boot/TracesBoot.java | awk '{print $3}')
CP=$(ls "$LIBS"/*.jar | sed 's#^/c/#C:/#' | paste -sd';')
rm -rf build && mkdir -p build/boot build/module
LINT="-Xlint:all,-processing,-classfile,-serial"
"$JDK/javac" --release 25 -encoding UTF-8 $LINT -cp "$CP" -d build/boot $(find src/boot/java -name '*.java')
"$JDK/javac" --release 25 -encoding UTF-8 $LINT -cp "$CP;build/boot" -d build/module $(find src/main/java -name '*.java')
cp src/main/resources/module.yml build/module/
cp src/main/resources/config.yml build/module/module-config.yml
"$JDK/jar" --create --file build/traces.module -C build/module .
cp src/boot/resources/plugin.yml build/boot/
cp src/main/resources/config.yml build/boot/config.yml
cp build/traces.module build/boot/embedded.module
"$JDK/jar" --create --file build/Traces.jar -C build/boot .
printf '{"version": "%s", "boot": %s}\n' "$VERSION" "$BOOT_API" > build/manifest.json
rm -rf build/boot build/module
echo "버전 $VERSION (boot $BOOT_API)"; ls -la build
