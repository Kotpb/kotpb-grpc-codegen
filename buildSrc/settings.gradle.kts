rootProject.name = "buildSrc"

pluginManagement {
    repositories {
        // GitHub-hosted runners (especially AWS egress IPs) intermittently hit HTTP 429
        // from repo.maven.apache.org; query the GCS Maven Central mirror first in CI
        // and fall back to gradlePluginPortal()/mavenCentral() on 404.
        if (providers.environmentVariable("CI").orNull.equals("true", ignoreCase = true)) {
            maven {
                name = "GoogleMavenCentralMirror"
                url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            }
        }
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention")
}

dependencyResolutionManagement {
    repositories {
        if (providers.environmentVariable("CI").orNull.equals("true", ignoreCase = true)) {
            maven {
                name = "GoogleMavenCentralMirror"
                url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            }
        }
        gradlePluginPortal()
        mavenCentral()
    }
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}
