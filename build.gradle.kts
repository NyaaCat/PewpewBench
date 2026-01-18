plugins {
    java
}

val pewpewApiVersion = providers.gradleProperty("pewpewApiVersion").orElse("1.21.8-R0.1-SNAPSHOT")
val benchApiCoordinates = providers.gradleProperty("benchApiCoordinates")
    .orElse("com.example.pewpew:pewpew-api:${pewpewApiVersion.get()}")

repositories {
    mavenLocal()
    maven("https://repo.papermc.io/repository/maven-public/")
    mavenCentral()
}

dependencies {
    compileOnly(benchApiCoordinates.get())
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

tasks.jar {
    archiveBaseName.set("pewpew-bench")
}
