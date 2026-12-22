// Google's mirror of Maven Central first: Central refuses a CI runner now and then with 429 Too Many Requests, failing
// the build, where the mirror doesn't. Maven Central after it, for what the mirror hasn't yet. A plugin's marker is the
// Plugin Portal's: Central's marker POM is other bytes than the Portal's, which gradle/verification-metadata.xml pins.
pluginManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            content { excludeModuleByRegex(".*", ".*\\.gradle\\.plugin") }
        }
        gradlePluginPortal()
        mavenCentral()
    }
}
plugins {
    // Provisions the pinned JVM (Temurin 21, see build.gradle.kts) where it isn't installed.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}
rootProject.name = "drivine-cypher-compiler"
