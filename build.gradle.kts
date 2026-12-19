// 다시 빌드할 때: JDK 25 + Gradle 9 이상에서 `gradle build` → build/libs/Traces-1.0.0.jar
plugins {
    java
}

group = "kr.traces"
version = "1.2.0"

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

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
}
