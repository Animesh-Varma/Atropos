pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Google's mirror of Maven Central. repo1.maven.org rate-limits CI IPs with
        // HTTP 429 (hit twice on 2026-12-01: kotlin-stdlib, then Robolectric's native
        // runtime jar). The mirror serves the same artefacts without that limit.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Google's mirror of Maven Central. repo1.maven.org rate-limits CI IPs with
        // HTTP 429 (hit twice on 2026-12-01: kotlin-stdlib, then Robolectric's native
        // runtime jar). The mirror serves the same artefacts without that limit.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "Atropos"
include(":app")
 