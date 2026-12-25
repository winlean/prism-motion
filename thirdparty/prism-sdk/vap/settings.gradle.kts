pluginManagement {
    repositories {
        val useGoogleMirror = providers.gradleProperty("useGoogleMavenMirror").orNull == "true" ||
            providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        if (useGoogleMirror) {
            maven("https://maven-central.storage-download.googleapis.com/maven2")
        }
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
        val useGoogleMirror = providers.gradleProperty("useGoogleMavenMirror").orNull == "true" ||
            providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        if (useGoogleMirror) {
            maven("https://maven-central.storage-download.googleapis.com/maven2")
        }
        mavenCentral()
    }
}

rootProject.name = "prism-sdk-vap"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")
include(
    ":vap-log",
    ":vap-core",
    ":vap-decode-api",
    ":vap-decode-jvm",
    ":vap-vk-android",
    ":vap-decode-android",
    ":vap-compose",
)
