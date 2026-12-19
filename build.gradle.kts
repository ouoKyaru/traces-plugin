// 편집기(IDE)에서 코드를 열 때 쓰는 설정. 올릴 파일은 build.sh로 만든다(기본 파일 + 모듈 두 부분).
plugins {
    java
}

group = "kr.traces"
version = "1.3.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.4.build.71-alpha")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

sourceSets["main"].java.srcDir("src/boot/java")

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
}
